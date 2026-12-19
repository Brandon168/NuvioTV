package com.nuvio.tv.ui.screens.player

import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.anilbeesetti.nextlib.mediainfo.MediaInfo
import io.github.anilbeesetti.nextlib.mediainfo.MediaInfoBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/** Snapshot rendered by [SeekThumbnailPreview] above the seek bar while scrubbing. */
internal data class SeekThumbnailUiState(
    val positionMs: Long? = null,
    val bitmap: Bitmap? = null,
    val isLoading: Boolean = false,
    val aspectRatio: Float = DEFAULT_THUMBNAIL_ASPECT_RATIO
)

internal data class SeekThumbnailSource(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val durationMs: Long,
    val isLive: Boolean = false,
    val isTorrent: Boolean = false,
    val isEncrypted: Boolean = false,
    val mimeType: String? = null,
    val videoWidth: Int? = null,
    val videoHeight: Int? = null
)

/** Abstraction for frame decoding so unit tests can exercise caching, fallback and circuit breaking. */
internal interface SeekFrameBackend {
    val name: String

    /**
     * False when the open extractor holds no connection and does no background fetching, so it
     * can stay open for the whole stream. Reopening is not free: the platform MKV extractor
     * walks the first 20 keyframes of the file before the first frame of every new instance.
     */
    val releaseWhenIdle: Boolean get() = true
    fun open(url: String, headers: Map<String, String>): Boolean
    fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap?
    fun release()
}

internal const val DEFAULT_THUMBNAIL_ASPECT_RATIO = 16f / 9f
internal const val SEEK_THUMBNAIL_MAX_WIDTH = 320
internal const val SEEK_THUMBNAIL_MAX_HEIGHT = 180

internal object SeekThumbnailPolicy {
    private const val MIN_ELIGIBLE_DURATION_MS = 30_000L
    private const val SHORT_VIDEO_THRESHOLD_MS = 20L * 60L * 1000L
    private const val LONG_VIDEO_THRESHOLD_MS = 150L * 60L * 1000L
    private const val MAX_SOFTWARE_DECODE_PIXELS = 1920L * 1088L
    private const val MAX_SOFTWARE_DECODE_EDGE = 1920
    const val NEAREST_FALLBACK_WINDOW_MS = 120_000L

    fun isEligible(source: SeekThumbnailSource): Boolean {
        if (source.isLive || source.isTorrent || source.isEncrypted) return false
        if (source.durationMs < MIN_ELIGIBLE_DURATION_MS) return false
        val trimmed = source.url.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase(Locale.US)
        val supportedScheme = lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("file://") ||
            lower.startsWith("/")
        if (!supportedScheme) return false
        val pathWithoutQuery = lower.substringBefore('?').substringBefore('#')
        if (pathWithoutQuery.endsWith(".m3u8") || pathWithoutQuery.endsWith(".mpd")) return false
        val mime = source.mimeType?.lowercase(Locale.US).orEmpty()
        if (mime.contains("mpegurl") || mime.contains("dash+xml")) return false
        return true
    }

    fun bucketIntervalMs(durationMs: Long): Long = when {
        durationMs < SHORT_VIDEO_THRESHOLD_MS -> 5_000L
        durationMs <= LONG_VIDEO_THRESHOLD_MS -> 10_000L
        else -> 15_000L
    }

    fun bucketMsFor(positionMs: Long, durationMs: Long): Long {
        if (durationMs <= 0L) return 0L
        val maxPos = (durationMs - 1_000L).coerceAtLeast(0L)
        val clamped = positionMs.coerceIn(0L, maxPos)
        val step = bucketIntervalMs(durationMs)
        val rounded = ((clamped + step / 2L) / step) * step
        return rounded.coerceIn(0L, maxPos)
    }

    fun aspectRatioFor(width: Int?, height: Int?): Float {
        if (width == null || height == null || width <= 0 || height <= 0) {
            return DEFAULT_THUMBNAIL_ASPECT_RATIO
        }
        return (width.toFloat() / height.toFloat()).coerceIn(1.25f, 2.4f)
    }

    fun scaledDimensions(srcWidth: Int, srcHeight: Int, maxWidth: Int, maxHeight: Int): Pair<Int, Int> {
        if (srcWidth <= 0 || srcHeight <= 0) return maxWidth to maxHeight
        val scale = minOf(maxWidth.toFloat() / srcWidth, maxHeight.toFloat() / srcHeight, 1f)
        val dstW = (srcWidth * scale).roundToInt().coerceAtLeast(2)
        val dstH = (srcHeight * scale).roundToInt().coerceAtLeast(2)
        return dstW to dstH
    }

    fun hasCustomAuthHeaders(headers: Map<String, String>): Boolean =
        headers.keys.any { key ->
            val lower = key.trim().lowercase(Locale.US)
            lower == "authorization" || lower == "cookie" || lower == "referer" ||
                lower == "proxy-authorization" || lower.startsWith("x-")
        }

    fun exceedsSoftwareDecodeResolution(width: Int?, height: Int?): Boolean {
        if (width == null || height == null || width <= 0 || height <= 0) return false
        val pixels = width.toLong() * height.toLong()
        return pixels > MAX_SOFTWARE_DECODE_PIXELS || maxOf(width, height) > MAX_SOFTWARE_DECODE_EDGE
    }

    fun defaultCacheCapacity(maxHeapBytes: Long = Runtime.getRuntime().maxMemory()): Int =
        if (maxHeapBytes <= 280L * 1024L * 1024L) 24 else 48
}

/**
 * On-device seek preview thumbnail loader.
 *
 * - Uses a single conflated decode loop (0ms debounce when idle, one active decode at a time)
 *   so rapid D-pad repeats never starve decodes or pile up stale timeout tasks.
 * - Always tries hardware-accelerated [MediaMetadataRetriever] first (with pooled HTTP Range
 *   reads and native HDR-to-SDR tone-mapping) for all containers, keeping software FFmpeg
 *   [NextLibMediaInfoBackend] strictly as a <=1080p fallback.
 * - Prewarms in the background once playback is stable: opens the extractor and decodes one
 *   frame at the playback position, so the extractor's one-time keyframe walk (15 s on a real
 *   4K MKV) is paid before the first scrub, not during it.
 * - Caches every completed frame in a bounded LRU, and releases the extractor when idle unless
 *   it is connection-less ([SeekFrameBackend.releaseWhenIdle]).
 */
internal class SeekThumbnailController(
    private val scope: CoroutineScope,
    private val primaryBackendFactory: () -> SeekFrameBackend = { MediaMetadataRetrieverBackend() },
    private val fallbackBackendFactory: () -> SeekFrameBackend = { NextLibMediaInfoBackend() },
    private val idleReleaseMs: Long = 25_000L,
    private val openTimeoutMs: Long = 10_000L,
    private val frameTimeoutMs: Long = 8_000L,
    // First frame of a newly opened backend (the prewarm's, or a scrub that beat it): it also
    // pays the extractor's one-time keyframe walk, which grows with the file's bitrate.
    private val coldDecodeTimeoutMs: Long = 60_000L,
    cacheCapacity: Int = SeekThumbnailPolicy.defaultCacheCapacity()
) {
    companion object {
        private const val TAG = "SeekThumbnails"
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val PRIMARY_FAILURES_BEFORE_FALLBACK = 1
    }

    private data class PendingDecode(
        val gen: Long,
        val source: SeekThumbnailSource,
        val bucketMs: Long
    )

    private data class PendingPrewarm(
        val gen: Long,
        val source: SeekThumbnailSource,
        val bucketMs: Long
    )

    private val _uiState = MutableStateFlow(SeekThumbnailUiState())
    val uiState: StateFlow<SeekThumbnailUiState> = _uiState.asStateFlow()

    private val cacheLock = Any()
    private val maxCacheEntries = cacheCapacity.coerceAtLeast(8)
    private val bitmapCache = object : LinkedHashMap<Long, Bitmap>(maxCacheEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Bitmap>?): Boolean =
            size > maxCacheEntries
    }

    private val sessionGeneration = AtomicLong(0L)
    private val inFlightBucketMs = AtomicLong(Long.MIN_VALUE)
    private val pendingDecode = AtomicReference<PendingDecode?>(null)
    private val pendingPrewarm = AtomicReference<PendingPrewarm?>(null)
    private val decodeSignal = Channel<Unit>(Channel.CONFLATED)

    private var activeSourceKey: String? = null
    private var activeSource: SeekThumbnailSource? = null
    @Volatile
    private var streamUnsupported: Boolean = false

    private var decodeLoopJob: Job? = null
    private var idleReleaseJob: Job? = null

    private val executorLock = Any()
    private var executor: ExecutorService? = null

    // The thread of the current executor. A worker that timed out is replaced and keeps running
    // until its blocking call returns; it must then drop its own backend, not touch the new one.
    @Volatile
    private var currentWorker: Thread? = null

    // Owned exclusively by the single-thread executor (and reset on stream switch).
    @Volatile
    private var activeBackend: SeekFrameBackend? = null
    @Volatile
    private var activeBackendUrl: String? = null
    // False until the open backend has produced a frame: the first one also pays the extractor's
    // one-time keyframe walk, so it gets the open allowance plus coldDecodeTimeoutMs.
    @Volatile
    private var backendHasDecoded: Boolean = false
    // Stream key whose prewarm frame failed or timed out: not tried again for this stream, and
    // never counted as a decode failure.
    @Volatile
    private var prewarmGaveUpKey: String? = null
    private var backendSessionUrl: String? = null
    private var usingFallbackBackend: Boolean = false
    private var primaryFailureCount: Int = 0
    private var consecutiveFailures: Int = 0

    fun prewarm(source: SeekThumbnailSource, positionMs: Long, enabled: Boolean) {
        if (!enabled || !SeekThumbnailPolicy.isEligible(source)) return
        val sourceKey = "${source.url}|${source.durationMs}"
        if (activeSourceKey != sourceKey) {
            resetForNewStream(sourceKey, source)
        } else {
            activeSource = source
        }
        if (streamUnsupported || prewarmGaveUpKey == sourceKey) return
        if (activeBackendUrl == source.url && backendHasDecoded) return
        val bucketMs = SeekThumbnailPolicy.bucketMsFor(
            positionMs.coerceIn(0L, source.durationMs),
            source.durationMs
        )
        pendingPrewarm.set(PendingPrewarm(sessionGeneration.get(), source, bucketMs))
        ensureDecodeLoop()
        decodeSignal.trySend(Unit)
    }

    fun requestPreview(source: SeekThumbnailSource, positionMs: Long, enabled: Boolean) {
        if (!enabled || !SeekThumbnailPolicy.isEligible(source)) {
            clearPreview()
            return
        }

        val sourceKey = "${source.url}|${source.durationMs}"
        if (activeSourceKey != sourceKey) {
            resetForNewStream(sourceKey, source)
        } else {
            activeSource = source
        }

        val clampedPos = positionMs.coerceIn(0L, source.durationMs)
        val bucketMs = SeekThumbnailPolicy.bucketMsFor(clampedPos, source.durationMs)
        val exactBitmap = getCachedBitmap(bucketMs)

        if (exactBitmap != null) {
            pendingDecode.set(null)
            _uiState.value = SeekThumbnailUiState(
                positionMs = clampedPos,
                bitmap = exactBitmap,
                isLoading = false,
                aspectRatio = aspectFromStateOrSource(exactBitmap, source)
            )
            scheduleIdleRelease()
            return
        }

        val fallbackBitmap = findNearestCachedBitmap(bucketMs)
            ?: _uiState.value.bitmap?.takeIf { !it.isRecycled }
        _uiState.value = SeekThumbnailUiState(
            positionMs = clampedPos,
            bitmap = fallbackBitmap,
            isLoading = !streamUnsupported,
            aspectRatio = aspectFromStateOrSource(fallbackBitmap, source)
        )

        if (streamUnsupported) return
        if (inFlightBucketMs.get() == bucketMs) {
            pendingDecode.set(null)
            return
        }

        pendingDecode.set(PendingDecode(sessionGeneration.get(), source, bucketMs))
        ensureDecodeLoop()
        decodeSignal.trySend(Unit)
    }

    fun clearPreview() {
        pendingDecode.set(null)
        if (_uiState.value.positionMs != null || _uiState.value.isLoading) {
            _uiState.update {
                it.copy(positionMs = null, bitmap = null, isLoading = false)
            }
        }
        scheduleIdleRelease()
    }

    fun releaseExtractorOnly() {
        idleReleaseJob?.cancel()
        idleReleaseJob = null
        pendingDecode.set(null)
        pendingPrewarm.set(null)
        submitCleanupOnExecutor()
    }

    fun release() {
        sessionGeneration.incrementAndGet()
        pendingDecode.set(null)
        pendingPrewarm.set(null)
        inFlightBucketMs.set(Long.MIN_VALUE)
        idleReleaseJob?.cancel()
        idleReleaseJob = null
        decodeLoopJob?.cancel()
        decodeLoopJob = null
        activeSourceKey = null
        activeSource = null
        streamUnsupported = false
        clearCache()
        _uiState.value = SeekThumbnailUiState()
        shutdownExecutor()
    }

    private fun resetForNewStream(sourceKey: String, source: SeekThumbnailSource) {
        sessionGeneration.incrementAndGet()
        pendingDecode.set(null)
        pendingPrewarm.set(null)
        inFlightBucketMs.set(Long.MIN_VALUE)
        idleReleaseJob?.cancel()
        idleReleaseJob = null
        activeSourceKey = sourceKey
        activeSource = source
        streamUnsupported = false
        prewarmGaveUpKey = null
        clearCache()
        submitCleanupOnExecutor()
    }

    private fun ensureDecodeLoop() {
        if (decodeLoopJob?.isActive == true) return
        decodeLoopJob = scope.launch(Dispatchers.IO) {
            for (signal in decodeSignal) {
                while (true) {
                    val req = pendingDecode.getAndSet(null)
                    if (req != null) {
                        processDecodeRequest(req)
                        continue
                    }
                    val prewarm = pendingPrewarm.getAndSet(null)
                    if (prewarm != null) {
                        processPrewarmRequest(prewarm)
                        continue
                    }
                    break
                }
            }
        }
    }

    private fun processDecodeRequest(req: PendingDecode) {
        if (sessionGeneration.get() != req.gen || streamUnsupported) return

        val cached = getCachedBitmap(req.bucketMs)
        if (cached != null) {
            val updatedAspect = SeekThumbnailPolicy.aspectRatioFor(cached.width, cached.height)
            val hasMore = pendingDecode.get() != null
            _uiState.update { current ->
                if (current.positionMs == null) current
                else current.copy(
                    bitmap = cached,
                    isLoading = hasMore && !streamUnsupported,
                    aspectRatio = updatedAspect
                )
            }
            return
        }

        inFlightBucketMs.set(req.bucketMs)
        val bitmap = try {
            decodeBucketBlocking(req.gen, req.source, req.bucketMs)
        } finally {
            inFlightBucketMs.compareAndSet(req.bucketMs, Long.MIN_VALUE)
        }

        if (sessionGeneration.get() != req.gen) return

        if (bitmap != null) {
            putCachedBitmap(req.bucketMs, bitmap)
            val updatedAspect = SeekThumbnailPolicy.aspectRatioFor(bitmap.width, bitmap.height)
            val hasMore = pendingDecode.get() != null
            _uiState.update { current ->
                if (current.positionMs == null) current
                else current.copy(
                    bitmap = bitmap,
                    isLoading = hasMore && !streamUnsupported,
                    aspectRatio = updatedAspect
                )
            }
        } else {
            val hasMore = pendingDecode.get() != null
            _uiState.update { current ->
                if (current.positionMs == null) current
                else current.copy(isLoading = hasMore && !streamUnsupported)
            }
        }
        scheduleIdleRelease()
    }

    private fun processPrewarmRequest(req: PendingPrewarm) {
        if (sessionGeneration.get() != req.gen || streamUnsupported) return
        if (activeBackendUrl == req.source.url && backendHasDecoded) return

        // The decode loop waits here, so a scrub that arrives during the warm-up is served by
        // the same extractor right after it (latest position only), never by a second walk.
        val exec = getOrCreateExecutor()
        val future = exec.submit(Callable<Bitmap?> {
            if (sessionGeneration.get() != req.gen || streamUnsupported) return@Callable null
            prewarmOnWorkerThread(req.source, req.bucketMs)
        })
        val frame = try {
            future.get(openTimeoutMs + coldDecodeTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            if (sessionGeneration.get() == req.gen) {
                Log.w(TAG, "Thumbnail prewarm timed out; resetting worker")
                replaceHungExecutor()
            }
            null
        } catch (_: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            return
        } catch (t: Throwable) {
            Log.w(TAG, "Thumbnail prewarm failed: ${t.message}")
            null
        }
        if (sessionGeneration.get() != req.gen) return
        if (frame != null) {
            putCachedBitmap(req.bucketMs, frame)
        } else if (!backendHasDecoded) {
            prewarmGaveUpKey = "${req.source.url}|${req.source.durationMs}"
        }
    }

    private fun scheduleIdleRelease() {
        if (idleReleaseMs <= 0L) return
        idleReleaseJob?.cancel()
        idleReleaseJob = scope.launch {
            delay(idleReleaseMs)
            if (_uiState.value.positionMs == null && pendingDecode.get() == null) {
                if (activeBackend?.releaseWhenIdle == false) return@launch
                submitCleanupOnExecutor()
            }
        }
    }

    private fun decodeBucketBlocking(
        gen: Long,
        source: SeekThumbnailSource,
        bucketMs: Long
    ): Bitmap? {
        val exec = getOrCreateExecutor()
        val warm = activeBackendUrl == source.url && backendHasDecoded
        val timeout = if (warm) frameTimeoutMs else openTimeoutMs + coldDecodeTimeoutMs
        val future = exec.submit(Callable<Bitmap?> {
            if (sessionGeneration.get() != gen) return@Callable null
            decodeOnWorkerThread(source, bucketMs)
        })
        return try {
            future.get(timeout, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            if (sessionGeneration.get() == gen) {
                Log.w(TAG, "Thumbnail decode timed out at ${bucketMs}ms; resetting worker")
                replaceHungExecutor()
                noteDecodeFailure(source)
            }
            null
        } catch (_: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            null
        } catch (t: Throwable) {
            if (sessionGeneration.get() == gen) {
                Log.w(TAG, "Thumbnail decode failed at ${bucketMs}ms: ${t.message}")
                noteDecodeFailure(source)
            }
            null
        }
    }

    /** Opens the backend and decodes one frame. A failure here is not a decode failure. */
    private fun prewarmOnWorkerThread(source: SeekThumbnailSource, bucketMs: Long): Bitmap? {
        if (streamUnsupported) return null
        if (backendSessionUrl != source.url) {
            releaseBackendOnWorkerThread()
            backendSessionUrl = source.url
            usingFallbackBackend = false
            primaryFailureCount = 0
            consecutiveFailures = 0
        }
        if (activeBackend == null || activeBackendUrl != source.url) {
            val startedAt = System.nanoTime()
            if (!openBackendOnWorkerThread(source)) return null
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            Log.i(TAG, "Prewarmed backend=${activeBackend?.name} in ${elapsedMs}ms")
        }
        if (backendHasDecoded) return null
        val backend = activeBackend ?: return null
        val decodeStartedAt = System.nanoTime()
        val frame = runCatching {
            backend.extractFrame(bucketMs, SEEK_THUMBNAIL_MAX_WIDTH, SEEK_THUMBNAIL_MAX_HEIGHT)
        }.getOrNull()
        if (isAbandonedWorker()) {
            runCatching { backend.release() }
            return null
        }
        val decodeMs = (System.nanoTime() - decodeStartedAt) / 1_000_000L
        if (frame == null) {
            Log.w(TAG, "Prewarm decode returned no frame after ${decodeMs}ms (backend=${backend.name})")
            return null
        }
        Log.i(
            TAG,
            "Prewarm decoded in ${decodeMs}ms (${frame.width}x${frame.height} at ${bucketMs}ms, " +
                "backend=${backend.name})"
        )
        backendHasDecoded = true
        return frame
    }

    private fun decodeOnWorkerThread(source: SeekThumbnailSource, bucketMs: Long): Bitmap? {
        if (streamUnsupported) return null

        if (backendSessionUrl != source.url) {
            releaseBackendOnWorkerThread()
            backendSessionUrl = source.url
            usingFallbackBackend = false
            primaryFailureCount = 0
            consecutiveFailures = 0
        }

        if (activeBackend == null) {
            val opened = openBackendOnWorkerThread(source)
            if (!opened) {
                if (!isAbandonedWorker()) streamUnsupported = true
                return null
            }
        }

        val backend = activeBackend ?: return null
        val startedAt = System.nanoTime()
        val frame = runCatching {
            backend.extractFrame(bucketMs, SEEK_THUMBNAIL_MAX_WIDTH, SEEK_THUMBNAIL_MAX_HEIGHT)
        }.getOrNull()

        if (isAbandonedWorker()) {
            // Timed out and replaced while decoding: free this worker's extractor and discard.
            runCatching { backend.release() }
            return null
        }

        if (frame != null) {
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            Log.i(
                TAG,
                "Decoded ${frame.width}x${frame.height} at ${bucketMs}ms in ${elapsedMs}ms " +
                    "(backend=${backend.name})"
            )
            consecutiveFailures = 0
            backendHasDecoded = true
            return frame
        }

        consecutiveFailures++
        if (!usingFallbackBackend) {
            primaryFailureCount++
            if (primaryFailureCount >= PRIMARY_FAILURES_BEFORE_FALLBACK && canTrySecondary(source)) {
                Log.i(TAG, "Primary thumbnail decoder returned null; switching to secondary backend")
                releaseBackendOnWorkerThread()
                usingFallbackBackend = true
                if (openSecondaryOnWorkerThread(source)) {
                    val secondary = activeBackend
                    val retryStart = System.nanoTime()
                    val retry = runCatching {
                        secondary?.extractFrame(bucketMs, SEEK_THUMBNAIL_MAX_WIDTH, SEEK_THUMBNAIL_MAX_HEIGHT)
                    }.getOrNull()
                    if (retry != null) {
                        val elapsedMs = (System.nanoTime() - retryStart) / 1_000_000L
                        Log.i(
                            TAG,
                            "Decoded ${retry.width}x${retry.height} at ${bucketMs}ms in ${elapsedMs}ms " +
                                "(backend=${secondary?.name})"
                        )
                        consecutiveFailures = 0
                        backendHasDecoded = true
                        return retry
                    }
                }
            }
        }

        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            Log.w(TAG, "Disabling seek thumbnails for stream after $consecutiveFailures failures")
            streamUnsupported = true
            releaseBackendOnWorkerThread()
        }
        return null
    }

    private fun canTrySecondary(source: SeekThumbnailSource): Boolean =
        !SeekThumbnailPolicy.hasCustomAuthHeaders(source.headers) &&
            !SeekThumbnailPolicy.exceedsSoftwareDecodeResolution(source.videoWidth, source.videoHeight)

    private fun openBackendOnWorkerThread(source: SeekThumbnailSource): Boolean {
        if (!usingFallbackBackend) {
            val first = primaryBackendFactory()
            val ok = runCatching { first.open(source.url, source.headers) }.getOrDefault(false)
            if (isAbandonedWorker()) {
                runCatching { first.release() }
                return false
            }
            if (ok) {
                activeBackend = first
                activeBackendUrl = source.url
                Log.i(TAG, "Opened primary backend=${first.name}")
                return true
            }
            runCatching { first.release() }
            if (!canTrySecondary(source)) return false
            usingFallbackBackend = true
        }
        return openSecondaryOnWorkerThread(source)
    }

    private fun openSecondaryOnWorkerThread(source: SeekThumbnailSource): Boolean {
        val second = fallbackBackendFactory()
        val ok = runCatching { second.open(source.url, source.headers) }.getOrDefault(false)
        if (isAbandonedWorker()) {
            runCatching { second.release() }
            return false
        }
        if (ok) {
            activeBackend = second
            activeBackendUrl = source.url
            Log.i(TAG, "Opened secondary backend=${second.name}")
            return true
        }
        runCatching { second.release() }
        return false
    }

    private fun noteDecodeFailure(source: SeekThumbnailSource) {
        consecutiveFailures++
        if (!usingFallbackBackend && canTrySecondary(source)) {
            primaryFailureCount++
            if (primaryFailureCount >= PRIMARY_FAILURES_BEFORE_FALLBACK) {
                usingFallbackBackend = true
            }
        }
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            streamUnsupported = true
        }
    }

    private fun isAbandonedWorker(): Boolean = Thread.currentThread() !== currentWorker

    private fun releaseBackendOnWorkerThread() {
        if (isAbandonedWorker()) return
        val b = activeBackend
        activeBackend = null
        activeBackendUrl = null
        backendHasDecoded = false
        if (b != null) runCatching { b.release() }
    }

    private fun getOrCreateExecutor(): ExecutorService = synchronized(executorLock) {
        val current = executor
        if (current != null && !current.isShutdown) return current
        val created = Executors.newSingleThreadExecutor { runnable ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                runnable.run()
            }, "nuvio-seek-thumbs").apply { isDaemon = true }.also { currentWorker = it }
        }
        executor = created
        created
    }

    private fun submitCleanupOnExecutor() {
        val exec = synchronized(executorLock) { executor } ?: return
        if (exec.isShutdown) return
        runCatching {
            exec.execute { releaseBackendOnWorkerThread() }
        }
    }

    private fun replaceHungExecutor() {
        val stale = synchronized(executorLock) {
            val old = executor
            executor = null
            currentWorker = null
            old
        }
        activeBackend = null
        activeBackendUrl = null
        backendHasDecoded = false
        stale?.shutdownNow()
    }

    private fun shutdownExecutor() {
        val old = synchronized(executorLock) {
            val current = executor
            executor = null
            currentWorker = null
            current
        } ?: return
        // The worker is abandoned from here: a task still running frees its own backend.
        val backend = activeBackend
        activeBackend = null
        activeBackendUrl = null
        backendHasDecoded = false
        runCatching {
            if (backend != null) old.execute { runCatching { backend.release() } }
            old.shutdown()
        }
    }

    private fun getCachedBitmap(bucketMs: Long): Bitmap? = synchronized(cacheLock) {
        bitmapCache[bucketMs]?.takeIf { !it.isRecycled }
    }

    private fun putCachedBitmap(bucketMs: Long, bitmap: Bitmap) = synchronized(cacheLock) {
        bitmapCache[bucketMs] = bitmap
    }

    private fun findNearestCachedBitmap(bucketMs: Long): Bitmap? = synchronized(cacheLock) {
        var best: Bitmap? = null
        var bestDist = SeekThumbnailPolicy.NEAREST_FALLBACK_WINDOW_MS + 1L
        for ((key, bmp) in bitmapCache) {
            if (bmp.isRecycled) continue
            val dist = abs(key - bucketMs)
            if (dist < bestDist) {
                bestDist = dist
                best = bmp
            }
        }
        best
    }

    private fun clearCache() = synchronized(cacheLock) {
        bitmapCache.clear()
    }

    private fun aspectFromStateOrSource(bitmap: Bitmap?, source: SeekThumbnailSource): Float {
        if (bitmap != null && !bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0) {
            return SeekThumbnailPolicy.aspectRatioFor(bitmap.width, bitmap.height)
        }
        return SeekThumbnailPolicy.aspectRatioFor(source.videoWidth, source.videoHeight)
    }
}

/**
 * Pooled HTTP Range [MediaDataSource] for [MediaMetadataRetriever].
 *
 * Avoids Stagefright `NuCachedSource2`'s multi-MB prefetch per seek by fetching aligned 128 KB
 * Range blocks over a shared OkHttp connection pool and keeping a small LRU in RAM (8 MB, 4 MB
 * on low-heap devices) so container headers and MKV Cues / MP4 moov atoms stay cached across
 * seeks. Sequential reads double the request up to half the cache: a 4K keyframe is a few
 * round trips, and the extractor's one-time walk over the first 20 keyframes (tens of MB on a
 * 4K file) downloads at link speed instead of one round trip per 128 KB.
 */
internal class RangeHttpMediaDataSource(
    private val initialUrl: String,
    headers: Map<String, String> = emptyMap(),
    private val client: OkHttpClient = sharedHttpClient,
    private val blockSize: Int = DEFAULT_BLOCK_SIZE,
    maxCacheBytes: Int = defaultMaxCacheBytes()
) : MediaDataSource() {

    companion object {
        private const val PROBE_END_BYTE = 65_535L
        const val DEFAULT_BLOCK_SIZE = 128 * 1024
        const val DEFAULT_MAX_CACHE_BYTES = 8 * 1024 * 1024
        private const val LOW_HEAP_MAX_CACHE_BYTES = 4 * 1024 * 1024
        private const val LOW_HEAP_BYTES = 280L * 1024L * 1024L

        fun defaultMaxCacheBytes(maxHeapBytes: Long = Runtime.getRuntime().maxMemory()): Int =
            if (maxHeapBytes <= LOW_HEAP_BYTES) LOW_HEAP_MAX_CACHE_BYTES else DEFAULT_MAX_CACHE_BYTES

        internal val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        internal fun parseTotalSizeFromContentRange(header: String?): Long? {
            if (header.isNullOrBlank()) return null
            val trimmed = header.trim()
            if (!trimmed.startsWith("bytes ", ignoreCase = true)) return null
            val slashIdx = trimmed.lastIndexOf('/')
            if (slashIdx <= 0 || slashIdx == trimmed.lastIndex) return null
            val totalPart = trimmed.substring(slashIdx + 1).trim()
            if (totalPart == "*") return null
            return totalPart.toLongOrNull()?.takeIf { it > 0L }
        }
    }

    private val safeHeaders: Map<String, String> = headers.filter { (k, v) ->
        if (k.isBlank() || v.isBlank()) return@filter false
        val lower = k.trim().lowercase(Locale.US)
        lower != "range" && lower != "accept-encoding"
    }

    private val maxBlocks = (maxCacheBytes / blockSize).coerceAtLeast(4)
    private val maxReadAheadBlocks = (maxBlocks / 2).coerceAtLeast(1)
    private val cacheLock = Any()
    // Guarded by cacheLock: where the last fetched run ended and how many blocks it held.
    private var nextSequentialBlock: Long = -1L
    private var lastRunBlocks: Int = 1
    private val blockCache = object : LinkedHashMap<Long, ByteArray>(maxBlocks, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
            size > maxBlocks
    }

    @Volatile
    private var totalSize: Long = -1L
    @Volatile
    private var pinnedUrl: String = initialUrl
    @Volatile
    private var initialChunk: ByteArray = ByteArray(0)
    @Volatile
    private var closed: Boolean = false

    fun probe(): Boolean {
        if (closed) return false
        val request = buildRangeRequest(initialUrl, 0L, PROBE_END_BYTE)
        return try {
            client.newCall(request).execute().use { response ->
                if (response.code != 206) return false
                val total = parseTotalSizeFromContentRange(response.header("Content-Range")) ?: return false
                val bytes = response.body?.bytes() ?: return false
                if (bytes.isEmpty()) return false
                pinnedUrl = response.request.url.toString()
                totalSize = total
                initialChunk = bytes
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    override fun getSize(): Long = totalSize

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || position < 0L || totalSize <= 0L) return -1
        if (position >= totalSize) return -1
        if (size <= 0) return 0

        val toRead = minOf(size.toLong(), totalSize - position).toInt()
        val head = initialChunk
        if (position + toRead <= head.size) {
            System.arraycopy(head, position.toInt(), buffer, offset, toRead)
            return toRead
        }

        var copied = 0
        while (copied < toRead) {
            if (closed) return -1
            val currentPos = position + copied
            val blockIndex = currentPos / blockSize
            val block = getOrFetchBlock(blockIndex) ?: return if (copied > 0) copied else -1
            val offsetInBlock = (currentPos - blockIndex * blockSize).toInt()
            if (offsetInBlock >= block.size) break
            val chunkLen = minOf(toRead - copied, block.size - offsetInBlock)
            System.arraycopy(block, offsetInBlock, buffer, offset + copied, chunkLen)
            copied += chunkLen
        }
        return if (copied > 0) copied else -1
    }

    override fun close() {
        closed = true
        initialChunk = ByteArray(0)
        synchronized(cacheLock) {
            blockCache.clear()
        }
    }

    private fun getOrFetchBlock(blockIndex: Long): ByteArray? {
        val runBlocks = synchronized(cacheLock) {
            blockCache[blockIndex]?.let { return it }
            if (blockIndex == nextSequentialBlock) {
                minOf(lastRunBlocks * 2, maxReadAheadBlocks)
            } else {
                1
            }
        }
        val blockStart = blockIndex * blockSize.toLong()
        if (blockStart >= totalSize) return null
        val runEnd = minOf(blockStart + runBlocks.toLong() * blockSize - 1L, totalSize - 1L)
        val request = buildRangeRequest(pinnedUrl, blockStart, runEnd)
        val bytes = try {
            client.newCall(request).execute().use { response ->
                val ok = response.code == 206 || (response.code == 200 && blockStart == 0L && totalSize <= blockSize)
                if (!ok) throw IOException("Unexpected HTTP ${response.code} for range $blockStart-$runEnd")
                response.body?.bytes() ?: throw IOException("Empty body for range $blockStart-$runEnd")
            }
        } catch (_: Throwable) {
            return null
        }
        if (bytes.isEmpty()) return null
        synchronized(cacheLock) {
            if (closed) return null
            var first: ByteArray? = null
            var offset = 0
            var index = blockIndex
            while (offset < bytes.size) {
                val len = minOf(blockSize, bytes.size - offset)
                val block = if (offset == 0 && len == bytes.size) bytes else bytes.copyOfRange(offset, offset + len)
                if (first == null) first = block
                blockCache[index] = block
                offset += len
                index++
            }
            nextSequentialBlock = index
            lastRunBlocks = runBlocks
            return first
        }
    }

    private fun buildRangeRequest(url: String, start: Long, end: Long): Request {
        val builder = Request.Builder()
            .url(url)
            .header("Range", "bytes=$start-$end")
            .header("Accept-Encoding", "identity")
        for ((k, v) in safeHeaders) {
            builder.header(k, v)
        }
        return builder.build()
    }
}

/** Hardware-accelerated platform extractor: supports HTTP Range reads, custom headers and native HDR-to-SDR scaling. */
private class MediaMetadataRetrieverBackend : SeekFrameBackend {
    override val name: String = "MediaMetadataRetriever"

    private var retriever: MediaMetadataRetriever? = null
    @Volatile
    private var dataSource: RangeHttpMediaDataSource? = null

    // Plain setDataSource(url) keeps a Stagefright connection that prefetches; the Range source does not.
    override val releaseWhenIdle: Boolean get() = dataSource == null

    override fun open(url: String, headers: Map<String, String>): Boolean {
        release()
        val lower = url.lowercase(Locale.US)
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            val safeHeaders = headers.filterKeys { it.isNotBlank() }.filterValues { it.isNotBlank() }
            val rangeDs = RangeHttpMediaDataSource(url, safeHeaders)
            if (rangeDs.probe()) {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(rangeDs)
                    dataSource = rangeDs
                    retriever = r
                    return true
                } catch (_: Throwable) {
                    runCatching { r.release() }
                    runCatching { rangeDs.close() }
                }
            } else {
                runCatching { rangeDs.close() }
            }

            val fallback = MediaMetadataRetriever()
            return try {
                fallback.setDataSource(url, safeHeaders)
                retriever = fallback
                true
            } catch (_: Throwable) {
                runCatching { fallback.release() }
                false
            }
        }

        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(url.removePrefix("file://"))
            retriever = r
            true
        } catch (_: Throwable) {
            runCatching { r.release() }
            false
        }
    }

    override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? {
        val r = retriever ?: return null
        val timeUs = timeMs.coerceAtLeast(0L) * 1_000L
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                r.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxWidth,
                    maxHeight
                )
            } else {
                val raw = r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
                downscaleAndRecycle(raw, maxWidth, maxHeight)
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun release() {
        val r = retriever
        retriever = null
        val ds = dataSource
        dataSource = null
        if (r != null) runCatching { r.release() }
        if (ds != null) runCatching { ds.close() }
    }
}

/**
 * Software FFmpeg fallback via the already-bundled nextlib-mediainfo library.
 * Strictly capped at <=1080p so CPU FFmpeg never chokes or OOMs on 4K streams.
 */
private class NextLibMediaInfoBackend : SeekFrameBackend {
    override val name: String = "NextLibFFmpeg"

    private var mediaInfo: MediaInfo? = null

    override fun open(url: String, headers: Map<String, String>): Boolean {
        release()
        return try {
            val info = MediaInfoBuilder().from(url).build()
            if (info == null || !info.supportsFrameLoading) {
                info?.release()
                return false
            }
            val video = info.videoStream
            if (video != null && video.frameWidth > 0 && video.frameHeight > 0) {
                if (SeekThumbnailPolicy.exceedsSoftwareDecodeResolution(video.frameWidth, video.frameHeight)) {
                    info.release()
                    return false
                }
                val estimatedRawBytes = video.frameWidth.toLong() * video.frameHeight.toLong() * 4L
                val maxHeap = Runtime.getRuntime().maxMemory().coerceAtLeast(0L)
                // Keep comfortable headroom so software decode never OOMs 2 GB Chromecasts.
                if (maxHeap > 0L && estimatedRawBytes > maxHeap / 8L) {
                    info.release()
                    return false
                }
            }
            mediaInfo = info
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? {
        val info = mediaInfo ?: return null
        // nextlib's frame_extractor_get_frame rescales its argument with AV_TIME_BASE_Q (microseconds).
        val timeUs = timeMs.coerceAtLeast(0L) * 1_000L
        return try {
            val raw = info.getFrameAt(timeUs) ?: return null
            downscaleAndRecycle(raw, maxWidth, maxHeight)
        } catch (_: Throwable) {
            null
        }
    }

    override fun release() {
        val info = mediaInfo
        mediaInfo = null
        if (info != null) runCatching { info.release() }
    }
}

private fun downscaleAndRecycle(raw: Bitmap, maxWidth: Int, maxHeight: Int): Bitmap {
    val (dstW, dstH) = SeekThumbnailPolicy.scaledDimensions(raw.width, raw.height, maxWidth, maxHeight)
    if (dstW >= raw.width && dstH >= raw.height) return raw
    val scaled = Bitmap.createScaledBitmap(raw, dstW, dstH, true)
    if (scaled !== raw) raw.recycle()
    return scaled
}
