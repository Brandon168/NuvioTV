package com.nuvio.tv.ui.screens.player

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.anilbeesetti.nextlib.mediainfo.MediaInfo
import io.github.anilbeesetti.nextlib.mediainfo.MediaInfoBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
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
    const val NEAREST_FALLBACK_WINDOW_MS = 30_000L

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

    fun prefersFfmpegFirst(source: SeekThumbnailSource): Boolean {
        if (hasCustomAuthHeaders(source.headers)) return false
        val lower = source.url.lowercase(Locale.US).substringBefore('?').substringBefore('#')
        val mime = source.mimeType?.lowercase(Locale.US).orEmpty()
        return lower.endsWith(".mkv") || lower.endsWith(".webm") || lower.endsWith(".avi") ||
            mime.contains("matroska") || mime.contains("webm")
    }

    fun defaultCacheCapacity(maxHeapBytes: Long = Runtime.getRuntime().maxMemory()): Int =
        if (maxHeapBytes <= 280L * 1024L * 1024L) 24 else 48
}

/**
 * On-device seek preview thumbnail loader.
 *
 * - Opens nothing until the user actually scrubs (zero impact on startup latency and zero idle network load).
 * - Uses hardware-accelerated [MediaMetadataRetriever] first (supports custom headers + HDR color pipeline),
 *   falling back to the bundled FFmpeg [MediaInfo] extractor if Stagefright rejects a container/codec.
 * - Serializes native work on a single background thread with timeouts, debounces rapid D-pad repeats,
 *   caches small 320x180 bitmaps in a bounded LRU, and releases the extractor automatically when idle.
 */
internal class SeekThumbnailController(
    private val scope: CoroutineScope,
    private val primaryBackendFactory: () -> SeekFrameBackend = { MediaMetadataRetrieverBackend() },
    private val fallbackBackendFactory: () -> SeekFrameBackend = { NextLibMediaInfoBackend() },
    private val debounceMs: Long = 110L,
    private val idleReleaseMs: Long = 25_000L,
    private val openTimeoutMs: Long = 6_000L,
    private val frameTimeoutMs: Long = 4_500L,
    cacheCapacity: Int = SeekThumbnailPolicy.defaultCacheCapacity()
) {
    companion object {
        private const val TAG = "SeekThumbnails"
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val PRIMARY_FAILURES_BEFORE_FALLBACK = 1
    }

    private val _uiState = MutableStateFlow(SeekThumbnailUiState())
    val uiState: StateFlow<SeekThumbnailUiState> = _uiState.asStateFlow()

    private val cacheLock = Any()
    private val maxCacheEntries = cacheCapacity.coerceAtLeast(8)
    private val bitmapCache = object : LinkedHashMap<Long, Bitmap>(maxCacheEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Bitmap>?): Boolean =
            size > maxCacheEntries
    }

    private val sessionGeneration = AtomicLong(0L)
    private val latestRequestedBucketMs = AtomicLong(Long.MIN_VALUE)
    private var activeSourceKey: String? = null
    private var activeSource: SeekThumbnailSource? = null
    private var streamUnsupported: Boolean = false

    private var fetchJob: Job? = null
    private var inFlightBucketMs: Long? = null
    private var idleReleaseJob: Job? = null

    private val executorLock = Any()
    private var executor: ExecutorService? = null

    // Owned exclusively by the single-thread executor (and reset on stream switch).
    private var activeBackend: SeekFrameBackend? = null
    private var activeBackendUrl: String? = null
    private var backendSessionUrl: String? = null
    private var usingFallbackBackend: Boolean = false
    private var primaryFailureCount: Int = 0
    private var consecutiveFailures: Int = 0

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
        val aspect = aspectFromStateOrSource(exactBitmap, source)

        if (exactBitmap != null) {
            latestRequestedBucketMs.set(Long.MIN_VALUE)
            inFlightBucketMs = null
            fetchJob?.cancel()
            _uiState.value = SeekThumbnailUiState(
                positionMs = clampedPos,
                bitmap = exactBitmap,
                isLoading = false,
                aspectRatio = aspect
            )
            scheduleIdleRelease()
            return
        }

        val nearby = findNearestCachedBitmap(bucketMs)
        _uiState.value = SeekThumbnailUiState(
            positionMs = clampedPos,
            bitmap = nearby,
            isLoading = !streamUnsupported,
            aspectRatio = aspectFromStateOrSource(nearby, source)
        )

        if (streamUnsupported) return
        if (fetchJob?.isActive == true && inFlightBucketMs == bucketMs) return

        val gen = sessionGeneration.get()
        latestRequestedBucketMs.set(bucketMs)
        inFlightBucketMs = bucketMs
        fetchJob?.cancel()
        fetchJob = scope.launch(Dispatchers.IO) {
            try {
                if (debounceMs > 0L) delay(debounceMs)
                if (sessionGeneration.get() != gen) return@launch

                val bitmap = decodeBucket(gen, source, bucketMs)
                if (sessionGeneration.get() != gen) return@launch

                if (bitmap != null) {
                    putCachedBitmap(bucketMs, bitmap)
                    val updatedAspect = SeekThumbnailPolicy.aspectRatioFor(bitmap.width, bitmap.height)
                    _uiState.update { current ->
                        if (current.positionMs == null) current
                        else current.copy(
                            bitmap = bitmap,
                            isLoading = false,
                            aspectRatio = updatedAspect
                        )
                    }
                } else {
                    _uiState.update { current ->
                        if (current.positionMs == null) current
                        else current.copy(isLoading = false)
                    }
                }
                scheduleIdleRelease()
            } finally {
                if (inFlightBucketMs == bucketMs) inFlightBucketMs = null
            }
        }
    }

    fun clearPreview() {
        latestRequestedBucketMs.set(Long.MIN_VALUE)
        inFlightBucketMs = null
        fetchJob?.cancel()
        fetchJob = null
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
        inFlightBucketMs = null
        fetchJob?.cancel()
        fetchJob = null
        submitCleanupOnExecutor()
    }

    fun release() {
        sessionGeneration.incrementAndGet()
        latestRequestedBucketMs.set(Long.MIN_VALUE)
        inFlightBucketMs = null
        idleReleaseJob?.cancel()
        idleReleaseJob = null
        fetchJob?.cancel()
        fetchJob = null
        activeSourceKey = null
        activeSource = null
        streamUnsupported = false
        clearCache()
        _uiState.value = SeekThumbnailUiState()
        shutdownExecutor()
    }

    private fun resetForNewStream(sourceKey: String, source: SeekThumbnailSource) {
        sessionGeneration.incrementAndGet()
        latestRequestedBucketMs.set(Long.MIN_VALUE)
        inFlightBucketMs = null
        fetchJob?.cancel()
        fetchJob = null
        idleReleaseJob?.cancel()
        idleReleaseJob = null
        activeSourceKey = sourceKey
        activeSource = source
        streamUnsupported = false
        clearCache()
        submitCleanupOnExecutor()
    }

    private fun scheduleIdleRelease() {
        if (idleReleaseMs <= 0L) return
        idleReleaseJob?.cancel()
        idleReleaseJob = scope.launch {
            delay(idleReleaseMs)
            if (_uiState.value.positionMs == null) {
                submitCleanupOnExecutor()
            }
        }
    }

    private suspend fun decodeBucket(
        gen: Long,
        source: SeekThumbnailSource,
        bucketMs: Long
    ): Bitmap? = withContext(Dispatchers.IO) {
        val exec = getOrCreateExecutor()
        val timeout = if (activeBackendUrl == source.url) frameTimeoutMs else openTimeoutMs + frameTimeoutMs
        val future = exec.submit(Callable<Bitmap?> {
            if (sessionGeneration.get() != gen) return@Callable null
            if (latestRequestedBucketMs.get() != bucketMs) return@Callable null
            decodeOnWorkerThread(source, bucketMs)
        })
        try {
            future.get(timeout, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            Log.w(TAG, "Thumbnail decode timed out at ${bucketMs}ms; resetting worker")
            replaceHungExecutor()
            noteDecodeFailure(source)
            null
        } catch (_: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            null
        } catch (t: Throwable) {
            Log.w(TAG, "Thumbnail decode failed at ${bucketMs}ms: ${t.message}")
            noteDecodeFailure(source)
            null
        }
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
                streamUnsupported = true
                return null
            }
        }

        val startedAt = System.nanoTime()
        val frame = runCatching {
            activeBackend?.extractFrame(bucketMs, SEEK_THUMBNAIL_MAX_WIDTH, SEEK_THUMBNAIL_MAX_HEIGHT)
        }.getOrNull()

        if (frame != null) {
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
            Log.i(
                TAG,
                "Decoded ${frame.width}x${frame.height} at ${bucketMs}ms in ${elapsedMs}ms " +
                    "(backend=${activeBackend?.javaClass?.simpleName})"
            )
            consecutiveFailures = 0
            return frame
        }

        consecutiveFailures++
        if (!usingFallbackBackend) {
            primaryFailureCount++
            if (primaryFailureCount >= PRIMARY_FAILURES_BEFORE_FALLBACK && canTrySecondary(source)) {
                Log.i(TAG, "First thumbnail decoder returned null; switching to secondary backend")
                releaseBackendOnWorkerThread()
                usingFallbackBackend = true
                if (openSecondaryOnWorkerThread(source)) {
                    val retry = runCatching {
                        activeBackend?.extractFrame(bucketMs, SEEK_THUMBNAIL_MAX_WIDTH, SEEK_THUMBNAIL_MAX_HEIGHT)
                    }.getOrNull()
                    if (retry != null) {
                        consecutiveFailures = 0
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

    private fun firstBackendFor(source: SeekThumbnailSource): SeekFrameBackend =
        if (SeekThumbnailPolicy.prefersFfmpegFirst(source)) fallbackBackendFactory()
        else primaryBackendFactory()

    private fun secondBackendFor(source: SeekThumbnailSource): SeekFrameBackend =
        if (SeekThumbnailPolicy.prefersFfmpegFirst(source)) primaryBackendFactory()
        else fallbackBackendFactory()

    private fun canTrySecondary(source: SeekThumbnailSource): Boolean =
        if (SeekThumbnailPolicy.prefersFfmpegFirst(source)) true
        else !SeekThumbnailPolicy.hasCustomAuthHeaders(source.headers)

    private fun openBackendOnWorkerThread(source: SeekThumbnailSource): Boolean {
        if (!usingFallbackBackend) {
            val first = firstBackendFor(source)
            val ok = runCatching { first.open(source.url, source.headers) }.getOrDefault(false)
            if (ok) {
                activeBackend = first
                activeBackendUrl = source.url
                Log.i(TAG, "Opened primary backend=${first.javaClass.simpleName}")
                return true
            }
            runCatching { first.release() }
            if (!canTrySecondary(source)) return false
            usingFallbackBackend = true
        }
        return openSecondaryOnWorkerThread(source)
    }

    private fun openSecondaryOnWorkerThread(source: SeekThumbnailSource): Boolean {
        val second = secondBackendFor(source)
        val ok = runCatching { second.open(source.url, source.headers) }.getOrDefault(false)
        if (ok) {
            activeBackend = second
            activeBackendUrl = source.url
            Log.i(TAG, "Opened secondary backend=${second.javaClass.simpleName}")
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

    private fun releaseBackendOnWorkerThread() {
        val b = activeBackend
        activeBackend = null
        activeBackendUrl = null
        if (b != null) runCatching { b.release() }
    }

    private fun getOrCreateExecutor(): ExecutorService = synchronized(executorLock) {
        val current = executor
        if (current != null && !current.isShutdown) return current
        val created = Executors.newSingleThreadExecutor { runnable ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                runnable.run()
            }, "nuvio-seek-thumbs").apply { isDaemon = true }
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
            old
        }
        activeBackend = null
        activeBackendUrl = null
        stale?.shutdownNow()
    }

    private fun shutdownExecutor() {
        val old = synchronized(executorLock) {
            val current = executor
            executor = null
            current
        } ?: return
        runCatching {
            old.execute { releaseBackendOnWorkerThread() }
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

/** Hardware-accelerated platform extractor: supports HTTP headers and native HDR-to-SDR scaling. */
private class MediaMetadataRetrieverBackend : SeekFrameBackend {
    private var retriever: MediaMetadataRetriever? = null

    override fun open(url: String, headers: Map<String, String>): Boolean {
        release()
        val r = MediaMetadataRetriever()
        return try {
            val lower = url.lowercase(Locale.US)
            if (lower.startsWith("http://") || lower.startsWith("https://")) {
                val safeHeaders = headers.filterKeys { it.isNotBlank() }.filterValues { it.isNotBlank() }
                r.setDataSource(url, safeHeaders)
            } else {
                r.setDataSource(url.removePrefix("file://"))
            }
            retriever = r
            true
        } catch (t: Throwable) {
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
        if (r != null) runCatching { r.release() }
    }
}

/**
 * Software FFmpeg fallback via the already-bundled nextlib-mediainfo library.
 * Guards against OOM on 2 GB TV boxes by skipping 4K full-frame software decode when heap headroom is tight.
 */
private class NextLibMediaInfoBackend : SeekFrameBackend {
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
