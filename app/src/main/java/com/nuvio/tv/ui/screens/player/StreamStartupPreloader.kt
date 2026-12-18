package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.nuvio.tv.core.player.FrameRateUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val PRELOAD_TAG = "StreamPreload"
private const val STARTUP_TRACE_TAG = "StartupTrace"
// A prepare read this slow is worth a mark even when it was served: it says where the start's time went.
private const val SLOW_PREP_READ_MS = 300L
// How far ahead of the preload's open connection a read may land and still continue on it (a seek
// that skips a little block data) instead of opening the stream again.
private const val LIVE_FORWARD_SLACK_BYTES = 512L * 1024

/**
 * What a preload holds for one stream: the bytes ExoPlayer reads before its first frame (the
 * container head and, for Matroska, the Cues index and the cluster a resume starts at) and the
 * still-open connection positioned right after the last of them, so the player starts without
 * opening the stream itself.
 */
@UnstableApi
internal class StreamStartupPreload(val key: String, val owner: String, val url: String) {
    internal class Range(val start: Long, val bytes: ByteArray, val length: Int) {
        val end: Long get() = start + length
        fun contains(position: Long): Boolean = position >= start && position < end
    }

    private val ready = CountDownLatch(1)
    private val settled = CountDownLatch(1)
    /** The frame rate probed from the preloaded head, for a display switch at the press. */
    @Volatile var frameRate: FrameRateUtils.FrameRateDetection? = null
    /** Video keyframe times (ms, ascending) from the complete Cues, for a resume that starts on one. */
    @Volatile var videoKeyframesMs: LongArray? = null
    @Volatile var ranges: List<Range> = emptyList()
    @Volatile var totalLength: Long = C.LENGTH_UNSET.toLong()
    @Volatile var resolvedUri: Uri? = null
    @Volatile var responseHeaders: Map<String, List<String>> = emptyMap()
    @Volatile var released = false
        private set
    /** True once a player claimed this preload; its retirement is then owned by [StreamStartupPreloader.claim]. */
    @Volatile var claimed = false
    @Volatile var job: Job? = null
    /** True when this preload was warmed at a resume point (the only warm case with a dwell risk). */
    @Volatile var resumeStart = false
    /** Where the window the player reads into ends, or -1 while the preload holds no such window. */
    @Volatile var connectionAt = -1L
        private set
    /** How the same stream is opened again at [connectionAt] (see [StreamStartupPreloader.prewarm]). */
    @Volatile var opener: DataSource.Factory? = null
    @Volatile var uri: Uri? = null
    private var live: DataSource? = null
    private var livePosition = -1L
    private var prewarming = false

    fun markReady() = ready.countDown()

    /** Done with the start and the frame-rate probe, so a player can read without competing. */
    fun markSettled() = settled.countDown()

    /** Blocks up to [waitMs] for [markSettled]; true once settled and still usable. */
    fun awaitSettled(waitMs: Long): Boolean =
        settled.await(waitMs, TimeUnit.MILLISECONDS) && !released && ranges.isNotEmpty()

    /** The range holding [position], waiting up to [waitMs] for a preload still in flight. */
    fun rangeFor(position: Long, waitMs: Long): Range? {
        if (!ready.await(waitMs, TimeUnit.MILLISECONDS)) {
            Log.w(PRELOAD_TAG, "player open waited ${waitMs}ms for an unfinished preload; streaming directly")
            release()
            return null
        }
        if (released) return null
        return ranges.firstOrNull { it.contains(position) }
    }

    /** The held range containing [position] once the preload is ready, without waiting or releasing. */
    fun heldAt(position: Long): Range? {
        if (released) return null
        return ranges.firstOrNull { it.contains(position) }
    }

    fun setLive(source: DataSource, position: Long) {
        val replaced = synchronized(this) {
            if (released) {
                source
            } else {
                val previous = live
                live = source
                livePosition = position
                connectionAt = position
                previous
            }
        }
        replaced?.let(::closeQuietly)
    }

    /** Takes the connection [StreamStartupPreloader.prewarm] opened ahead of the player's read. */
    @Synchronized
    fun offerLive(source: DataSource, position: Long): Boolean {
        if (released || live != null) return false
        live = source
        livePosition = position
        return true
    }

    /** Reserves the preload for one prewarm; false when it already has a connection or is busy. */
    @Synchronized
    fun beginPrewarm(): Boolean {
        if (released || prewarming || live != null || connectionAt < 0L) return false
        prewarming = true
        return true
    }

    @Synchronized
    fun endPrewarm() {
        prewarming = false
    }

    /**
     * Hands over the open connection, once, to a reader that continues at [position]: either exactly
     * where it stands or a little ahead of it (the bytes in between are dropped, no round trip).
     * Null when it stands behind [position], too far ahead, or is gone.
     */
    fun takeLive(position: Long): DataSource? {
        val taken: Pair<DataSource, Long> = synchronized(this) {
            val source = live ?: return null
            if (position < livePosition || position - livePosition > LIVE_FORWARD_SLACK_BYTES) return null
            val skipped = position - livePosition
            live = null
            source to skipped
        }
        val source = taken.first
        var skipped = taken.second
        if (skipped > 0L) {
            val skipBuffer = ByteArray(minOf(skipped, 64L * 1024).toInt())
            while (skipped > 0L) {
                val read = try {
                    source.read(skipBuffer, 0, minOf(skipped, skipBuffer.size.toLong()).toInt())
                } catch (_: IOException) {
                    C.RESULT_END_OF_INPUT
                }
                if (read <= 0) {
                    closeQuietly(source)
                    return null
                }
                skipped -= read
            }
        }
        return source
    }

    fun dropLive() {
        val source = synchronized(this) { live.also { live = null } }
        source?.let(::closeQuietly)
    }

    /** Frees the held bytes once playback is well past the start; readers mid-range keep theirs. */
    fun retire() {
        dropLive()
        ranges = emptyList()
    }

    fun release() {
        released = true
        job?.cancel()
        retire()
        ready.countDown()
        settled.countDown()
    }
}

/**
 * One stream preload at a time, started by the Continue Watching focus prefetch and claimed by the
 * player's media source for the same url and headers.
 */
@UnstableApi
internal object StreamStartupPreloader {
    // The head only has to reach the first cluster; everything after it arrives on the open connection.
    private const val NEXT_UP_HEAD_BYTES = 2 * 1024 * 1024
    private const val RESUME_HEAD_BYTES = 512 * 1024
    // After the Cues the extractor seeks back to the first cluster, right past the Tracks, and reads
    // block data there before the player's own seek; holding that too keeps prepare off the network.
    private const val RESUME_HEAD_TAIL_BYTES = 1024 * 1024
    private const val RESUME_CLUSTER_BYTES = 2 * 1024 * 1024
    // When the keyframe snap and the saved position land on different clusters, the merged window
    // (from the earlier cluster past the later one) stops growing here.
    private const val RESUME_CLUSTER_MAX_BYTES = 8 * 1024 * 1024
    private const val CUES_FIRST_READ_BYTES = 256 * 1024
    private const val CUES_MAX_BYTES = 4 * 1024 * 1024
    // Matroska writers put small elements (tags) after the Cues; reading them must not reopen.
    private const val CUES_TAIL_SLACK_BYTES = 64 * 1024
    private const val LIVE_MAX_IDLE_MS = 60_000L
    private const val UNCLAIMED_MAX_MS = 240_000L
    private const val CLAIMED_RETIRE_MS = 120_000L
    const val PLAYER_WAIT_MS = 3_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var current: StreamStartupPreload? = null

    private fun keyFor(url: String, headers: Map<String, String>): String = buildString {
        append(url)
        headers.toSortedMap(String.CASE_INSENSITIVE_ORDER).forEach { (key, value) ->
            append('|').append(key.lowercase()).append('=').append(value)
        }
    }

    fun preload(
        context: Context,
        owner: String,
        url: String,
        headers: Map<String, String>?,
        resumePositionMs: Long,
        filename: String? = null,
        probeFrameRate: Boolean = false
    ) {
        val request = PlayerMediaSourceFactory.normalizePlaybackRequest(url, headers)
        val scheme = Uri.parse(request.url).scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return
        if (PlayerMediaSourceFactory.isLoopbackUrl(request.url)) return
        val key = keyFor(request.url, request.headers)
        val preload = synchronized(this) {
            val existing = current
            if (existing != null && existing.key == key && !existing.released) return
            existing?.release()
            StreamStartupPreload(key, owner, request.url).also { current = it }
        }
        val appContext = context.applicationContext
        val job = scope.launch(start = CoroutineStart.LAZY) {
            run(
                appContext, preload, request.url, request.headers, resumePositionMs.coerceAtLeast(0L),
                filename, probeFrameRate
            )
        }
        preload.job = job
        job.start()
    }

    fun release(owner: String) {
        val released = synchronized(this) {
            val preload = current
            if (preload != null && preload.owner == owner) {
                current = null
                preload
            } else {
                null
            }
        } ?: return
        Log.d(PRELOAD_TAG, "released unused preload for $owner")
        released.release()
    }

    private fun releaseIfCurrent(preload: StreamStartupPreload) {
        val removed = synchronized(this) {
            if (current === preload) {
                current = null
                true
            } else {
                false
            }
        }
        if (removed) {
            Log.d(PRELOAD_TAG, "released unused preload for ${preload.owner}")
            preload.release()
        }
    }

    /** The preload [owner]'s focus started, if it is still held. */
    fun preloadFor(owner: String): StreamStartupPreload? = synchronized(this) {
        current?.takeIf { it.owner == owner && !it.released }
    }

    /** Reads the preload for this stream without taking it out of the focus lifecycle. */
    fun share(url: String, headers: Map<String, String>): StreamStartupPreload? {
        val key = keyFor(url, headers)
        return synchronized(this) { current?.takeIf { it.key == key && !it.released } }
    }

    /** Takes the preload for this playback if there is one; it then leaves the focus lifecycle. */
    fun claim(url: String, headers: Map<String, String>): StreamStartupPreload? {
        val key = keyFor(url, headers)
        val preload = synchronized(this) {
            val candidate = current ?: return null
            if (candidate.key != key || candidate.released) {
                Log.d(PRELOAD_TAG, "no preload for this stream (holding one for ${candidate.owner})")
                return null
            }
            current = null
            candidate.claimed = true
            candidate
        }
        Log.i(PRELOAD_TAG, "player claimed preload for ${preload.owner}")
        prewarm(preload)
        scope.launch {
            delay(CLAIMED_RETIRE_MS)
            preload.retire()
        }
        return preload
    }

    /**
     * Opens the stream where the first read past the held window will continue, now, so that read
     * finds a connection waiting instead of paying a round trip on the extractor's thread (which is
     * the network fallback prepare cannot wait out). The preload's own connection is dropped after
     * [LIVE_MAX_IDLE_MS] and the server may close it sooner, so a press after a longer look at the
     * title page is exactly the case that needs this. Only for a resume warm (the window the read
     * crosses is its own) and off with `debug.nuvio.prep=0`, like the rest of prepare's serving.
     */
    fun prewarm(preload: StreamStartupPreload) {
        if (!StartupExperimentToggles.prep || !preload.resumeStart) return
        val at = preload.connectionAt
        val factory = preload.opener ?: return
        val uri = preload.uri ?: return
        if (!preload.beginPrewarm()) return
        scope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            try {
                val source = factory.createDataSource()
                source.open(DataSpec.Builder().setUri(uri).setPosition(at).build())
                if (preload.offerLive(source, at)) {
                    Log.i(
                        PRELOAD_TAG,
                        "continuation opened at $at in ${SystemClock.elapsedRealtime() - startedAt}ms"
                    )
                } else {
                    closeQuietly(source)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(PRELOAD_TAG, "continuation open failed at $at: ${e.javaClass.simpleName} ${e.message}")
            } finally {
                preload.endPrewarm()
            }
        }
    }

    private suspend fun run(
        context: Context,
        preload: StreamStartupPreload,
        url: String,
        headers: Map<String, String>,
        resumePositionMs: Long,
        filename: String?,
        probeFrameRate: Boolean
    ) {
        val startedAt = SystemClock.elapsedRealtime()
        val factory = PlayerPlaybackNetworking.createDataSourceFactory(context, headers)
        val uri = Uri.parse(url)
        preload.opener = factory
        preload.uri = uri
        preload.resumeStart = resumePositionMs > 0L
        val ranges = ArrayList<StreamStartupPreload.Range>(3)
        var live: DataSource? = null
        try {
            val head: StreamStartupPreload.Range
            if (resumePositionMs <= 0L) {
                val source = factory.createDataSource()
                live = source
                val opened = source.open(DataSpec.Builder().setUri(uri).build())
                rememberResponse(preload, source, opened, position = 0L)
                head = readRange(preload, source, 0L, NEXT_UP_HEAD_BYTES)
                if (head.length == NEXT_UP_HEAD_BYTES) {
                    preload.setLive(source, head.end)
                } else {
                    closeQuietly(source)
                }
                live = null
            } else {
                head = readBounded(
                    preload, factory, uri, 0L,
                    if (StartupExperimentToggles.prep) RESUME_HEAD_BYTES + RESUME_HEAD_TAIL_BYTES
                    else RESUME_HEAD_BYTES,
                    rememberTotal = true
                )
            }
            ranges += head
            val layout = MatroskaStartLayout.parse(head.bytes, head.length)
            var cues: StreamStartupPreload.Range? = null
            val cuesPosition = layout?.cuesPosition
            if (cuesPosition != null && !head.contains(cuesPosition)) {
                cues = runCatching { readCues(preload, factory, uri, cuesPosition) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
            }
            var cueSource = cues ?: head.takeIf { layout?.cuesInHead == true }
            if (layout != null && cueSource != null) {
                // The extractor and the resume-cluster lookup below both read the rewritten Cues.
                val filtered = videoOnlyCues(preload, layout, cueSource)
                if (filtered !== cueSource) {
                    val index = ranges.indexOf(cueSource)
                    if (index >= 0) ranges[index] = filtered
                    if (cues === cueSource) cues = filtered
                    cueSource = filtered
                }
            }
            cues?.let { ranges += it }
            if (resumePositionMs > 0L && layout != null) {
                // The player starts on the keyframe a resume lands on (debug.nuvio.ksync) or, with
                // that off, on the saved position itself, and each of the two starts at its own cue
                // cluster. Hold a window from the earlier cluster past the later one, so whichever
                // position the press uses, its first read is here: prepare reading past the end of a
                // window that was anchored on the other position is the network fallback prep_miss
                // marks.
                fun clusterOf(startMs: Long): Long? = cueSource?.let { range ->
                    val offset = (layout.cuesPosition!! - range.start).toInt()
                    MatroskaStartLayout.clusterBefore(
                        range.bytes, offset, range.length, layout.timestampScale, startMs
                    )
                }?.let { layout.segmentDataStart + it }
                val snappedMs = resumeStartPosition(preload.videoKeyframesMs, resumePositionMs)
                val snappedCluster = clusterOf(snappedMs)
                val rawCluster = if (snappedMs != resumePositionMs) clusterOf(resumePositionMs) else null
                val window = resumeWarmWindow(
                    snappedCluster = snappedCluster,
                    rawCluster = rawCluster,
                    mergeStarts = StartupExperimentToggles.prep,
                    clusterBytes = RESUME_CLUSTER_BYTES,
                    maxBytes = RESUME_CLUSTER_MAX_BYTES
                )
                val windowStart = window.start
                val windowLength = window.length
                if (windowStart != null) {
                    Log.i(
                        PRELOAD_TAG,
                        "resume window start=$windowStart len=$windowLength snapped=${snappedMs}ms " +
                            "raw=${resumePositionMs}ms clusters=$snappedCluster/$rawCluster"
                    )
                }
                if (windowStart != null && ranges.none { it.contains(windowStart) }) {
                    val source = factory.createDataSource()
                    live = source
                    val opened = source.open(DataSpec.Builder().setUri(uri).setPosition(windowStart).build())
                    rememberResponse(preload, source, opened, position = windowStart)
                    val cluster = readRange(preload, source, windowStart, windowLength)
                    ranges += cluster
                    if (cluster.length == windowLength) {
                        preload.setLive(source, cluster.end)
                    } else {
                        closeQuietly(source)
                    }
                    live = null
                }
            }
            preload.ranges = ranges.sortedBy { it.start }
            preload.markReady()
            Log.i(
                PRELOAD_TAG,
                "ready for ${preload.owner} in ${SystemClock.elapsedRealtime() - startedAt}ms " +
                    "resumeMs=$resumePositionMs matroska=${layout != null} " +
                    "ranges=${preload.ranges.joinToString { "${it.start}+${it.length}" }} total=${preload.totalLength}"
            )
            // The player's AFR preflight would fetch this same head again (warmup + 4 MB probe) before
            // it starts; probing the bytes already here fills its frame-rate cache before the press.
            if (probeFrameRate && layout != null) {
                probeFrameRateFromHead(context, preload, url, headers, head, filename)
            }
            preload.markSettled()
        } catch (e: CancellationException) {
            live?.let(::closeQuietly)
            throw e
        } catch (e: Exception) {
            live?.let(::closeQuietly)
            Log.w(PRELOAD_TAG, "preload failed for ${preload.owner}: ${e.javaClass.simpleName} ${e.message}")
            if (ranges.isNotEmpty()) {
                preload.ranges = ranges.sortedBy { it.start }
                preload.markReady()
                preload.markSettled()
            } else {
                preload.release()
                releaseIfCurrent(preload)
                return
            }
        }
        delay(LIVE_MAX_IDLE_MS)
        if (preload.claimed) return
        preload.dropLive()
        delay(UNCLAIMED_MAX_MS)
        if (preload.claimed) return
        releaseIfCurrent(preload)
    }

    /**
     * The Cues in [range] cut down to the video track's cue points (a new range, same position and
     * length) when `debug.nuvio.cues` allows and there is something to drop, else [range] itself.
     * Either way the video keyframe times go on [preload] for a keyframe resume.
     */
    private fun videoOnlyCues(
        preload: StreamStartupPreload,
        layout: MatroskaStartLayout.Layout,
        range: StreamStartupPreload.Range
    ): StreamStartupPreload.Range {
        val videoTracks = layout.videoTracks
        if (videoTracks.isNullOrEmpty()) {
            Log.i(STARTUP_TRACE_TAG, "cues_unfiltered reason=${if (videoTracks == null) "no_tracks" else "no_video_track"}")
            return range
        }
        val filter = StartupExperimentToggles.cues
        val startedAt = SystemClock.elapsedRealtime()
        val offset = (layout.cuesPosition!! - range.start).toInt()
        // Rewrite a copy: the original stays intact if anything goes wrong halfway.
        val bytes = if (filter) range.bytes.copyOf(range.length) else range.bytes
        val scan = try {
            MatroskaStartLayout.videoCues(bytes, offset, range.length, layout.timestampScale, videoTracks, rewrite = filter)
        } catch (e: Exception) {
            Log.w(STARTUP_TRACE_TAG, "cues_unfiltered reason=error ${e.javaClass.simpleName} ${e.message}")
            null
        } ?: return range
        if (scan.complete) preload.videoKeyframesMs = scan.keyframesMs.takeIf { it.isNotEmpty() }
        val ms = SystemClock.elapsedRealtime() - startedAt
        if (scan.rewritten) {
            Log.i(
                STARTUP_TRACE_TAG,
                "cues_filtered points=${scan.pointsBefore}->${scan.pointsAfter} " +
                    "bytes=${scan.bytesBefore}->${scan.bytesAfter} ms=$ms keyframes=${scan.keyframesMs.size}"
            )
            return StreamStartupPreload.Range(range.start, bytes, range.length)
        }
        val reason = when {
            !filter -> "toggle_off"
            !scan.complete -> "incomplete"
            scan.keyframesMs.isEmpty() -> "no_video_cues"
            else -> "nothing_to_drop"
        }
        Log.i(
            STARTUP_TRACE_TAG,
            "cues_unfiltered reason=$reason points=${scan.pointsBefore} bytes=${scan.bytesBefore} " +
                "ms=$ms keyframes=${scan.keyframesMs.size}"
        )
        return range
    }

    /** This stream's video keyframe times from its preloaded Cues, if a preload holds them. */
    fun videoKeyframes(url: String, headers: Map<String, String>?): LongArray? {
        val request = PlayerMediaSourceFactory.normalizePlaybackRequest(url, headers)
        return share(request.url, request.headers)?.videoKeyframesMs
    }

    /**
     * Where a resume at [resumePositionMs] starts: on the video keyframe at or before it (what
     * SeekParameters.PREVIOUS_SYNC picks) when `debug.nuvio.ksync` allows and [keyframesMs] knows
     * one, else at the position itself. The initial position goes in before prepare, where seek
     * parameters don't apply, so the keyframe comes from the preloaded Cues instead.
     */
    fun resumeStartPosition(keyframesMs: LongArray?, resumePositionMs: Long): Long {
        if (resumePositionMs <= 0L || keyframesMs == null || !StartupExperimentToggles.ksync) return resumePositionMs
        return MatroskaStartLayout.keyframeAtOrBefore(keyframesMs, resumePositionMs) ?: resumePositionMs
    }

    private fun probeFrameRateFromHead(
        context: Context,
        preload: StreamStartupPreload,
        url: String,
        headers: Map<String, String>,
        head: StreamStartupPreload.Range,
        filename: String?
    ) {
        FrameRateUtils.getCachedFrameRate(url, headers, filename)?.let { cached ->
            preload.frameRate = cached
            return
        }
        val startedAt = SystemClock.elapsedRealtime()
        val file = try {
            java.io.File.createTempFile("afr_preload_", ".tmp", context.cacheDir)
        } catch (e: Exception) {
            return
        }
        try {
            file.outputStream().use { it.write(head.bytes, 0, head.length) }
            val detection = FrameRateUtils.probeMkvFromHeadAndSparseTracks(
                context = context,
                targetUrl = url,
                headers = FrameRateUtils.streamHeadersForAfrProbe(headers),
                tempFile = file,
                rangeSatisfied = true,
                isCancelled = { preload.released }
            )
            if (detection != null) {
                FrameRateUtils.cacheFrameRate(url, headers, detection, filename)
                preload.frameRate = detection
            }
            Log.i(
                PRELOAD_TAG,
                "AFR frame rate from preloaded head for ${preload.owner}: ${detection?.snapped ?: "none"} " +
                    "in ${SystemClock.elapsedRealtime() - startedAt}ms"
            )
        } catch (e: Exception) {
            Log.w(PRELOAD_TAG, "AFR probe on preloaded head failed: ${e.message}")
        } finally {
            runCatching { file.delete() }
        }
    }

    private fun rememberResponse(preload: StreamStartupPreload, source: DataSource, opened: Long, position: Long) {
        preload.resolvedUri = source.uri
        preload.responseHeaders = source.responseHeaders
        val total = totalFromContentRange(source.responseHeaders)
            ?: if (opened != C.LENGTH_UNSET.toLong()) position + opened else null
        total?.let { preload.totalLength = it }
    }

    private fun contentLength(headers: Map<String, List<String>>): Long? =
        headers.entries.firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
            ?.value?.firstOrNull()?.trim()?.toLongOrNull()

    private fun totalFromContentRange(headers: Map<String, List<String>>): Long? {
        val value = headers.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull() ?: return null
        return value.substringAfterLast('/', "").trim().toLongOrNull()
    }

    private fun readBounded(
        preload: StreamStartupPreload,
        factory: DataSource.Factory,
        uri: Uri,
        position: Long,
        length: Int,
        rememberTotal: Boolean = false
    ): StreamStartupPreload.Range {
        val source = factory.createDataSource()
        try {
            val spec = DataSpec.Builder().setUri(uri).setPosition(position).setLength(length.toLong()).build()
            source.open(spec)
            if (rememberTotal) {
                preload.resolvedUri = source.uri
                preload.responseHeaders = source.responseHeaders
                // A server that ignores Range answers 200 with the whole file's Content-Length.
                (totalFromContentRange(source.responseHeaders) ?: contentLength(source.responseHeaders))
                    ?.let { preload.totalLength = it }
            }
            return readRange(preload, source, position, length)
        } finally {
            closeQuietly(source)
        }
    }

    private fun readCues(
        preload: StreamStartupPreload,
        factory: DataSource.Factory,
        uri: Uri,
        position: Long
    ): StreamStartupPreload.Range? {
        val first = readBounded(preload, factory, uri, position, CUES_FIRST_READ_BYTES)
        val elementSize = MatroskaStartLayout.cuesElementSize(first.bytes, first.length) ?: return null
        val wanted = (elementSize + CUES_TAIL_SLACK_BYTES).coerceAtMost(CUES_MAX_BYTES.toLong()).toInt()
        if (wanted <= first.length || first.length < CUES_FIRST_READ_BYTES) return first
        val rest = readBounded(preload, factory, uri, first.end, wanted - first.length)
        val merged = first.bytes.copyOf(first.length + rest.length)
        System.arraycopy(rest.bytes, 0, merged, first.length, rest.length)
        return StreamStartupPreload.Range(position, merged, merged.size)
    }

    private fun readRange(
        preload: StreamStartupPreload,
        source: DataSource,
        position: Long,
        length: Int
    ): StreamStartupPreload.Range {
        val buffer = ByteArray(length)
        var filled = 0
        while (filled < length) {
            if (preload.released) throw CancellationException("preload released")
            val read = source.read(buffer, filled, length - filled)
            if (read <= 0) break
            filled += read
        }
        val bytes = if (filled == length) buffer else buffer.copyOf(filled)
        return StreamStartupPreload.Range(position, bytes, filled)
    }
}

/**
 * Serves the player's reads from a claimed preload: reads inside a preloaded range come from memory,
 * and the first read past the range the preload's connection stopped at continues on that connection.
 * Anything else opens [upstream] as usual.
 */
@UnstableApi
internal class PreloadedStartDataSource(
    private val upstream: DataSource,
    private val preload: StreamStartupPreload
) : DataSource {
    private var range: StreamStartupPreload.Range? = null
    private var spec: DataSpec? = null
    private var position = 0L
    private var bytesRemaining = C.LENGTH_UNSET.toLong()
    private var continuation: DataSource? = null
    private var continuationIsUpstream = false
    /** Where [continuation] stands; a read anywhere else must reopen it, never reuse it. */
    private var continuationPosition = -1L
    private var direct = false
    /** Read once per open (a getprop lookup per read would be far more expensive). */
    private var serveHeld = false
    /** Bytes served from the preloaded memory in this open, for the close mark. */
    private var servedFromMemory = 0L
    /**
     * Set by the first read the preloaded ranges cannot serve: the rest of this open reads the
     * upstream instead of feeling for a range again. The preload is an optimisation and must never
     * leave prepare worse than a plain network read — the family.15 runs stalled this way.
     */
    private var fellBack = false

    class Factory(
        private val upstream: DataSource.Factory,
        private val preload: StreamStartupPreload
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            PreloadedStartDataSource(upstream.createDataSource(), preload)
    }

    override fun open(dataSpec: DataSpec): Long {
        serveHeld = StartupExperimentToggles.prep
        val askedAt = SystemClock.elapsedRealtime()
        // Once a read has fallen back, the rest of this open is upstream-only: no wait, no ranges.
        val hit = if (fellBack || dataSpec.uri.toString() != preload.url) {
            null
        } else {
            preload.rangeFor(dataSpec.position, StreamStartupPreloader.PLAYER_WAIT_MS)
        }
        val waitedMs = SystemClock.elapsedRealtime() - askedAt
        if (waitedMs >= 40L) {
            StartupTraceMarks.mark(
                "src_open_wait",
                "pos=${dataSpec.position} ms=$waitedMs held=${hit != null}"
            )
        }
        if (hit == null) {
            closeContinuation()
            direct = true
            StartupTraceMarks.mark(
                "src_net_open",
                "pos=${dataSpec.position} len=${dataSpec.length} fallback=$fellBack served=${servedFromMemory}B"
            )
            val openedAt = SystemClock.elapsedRealtime()
            val opened = upstream.open(dataSpec)
            StartupTraceMarks.mark(
                "src_net_opened",
                "pos=${dataSpec.position} ms=${SystemClock.elapsedRealtime() - openedAt}"
            )
            return opened
        }
        direct = false
        range = hit
        spec = dataSpec
        position = dataSpec.position
        bytesRemaining = dataSpec.length
        StartupTraceMarks.mark(
            "src_hit",
            "pos=${dataSpec.position} held=${hit.start}+${hit.length} len=${dataSpec.length}"
        )
        return when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            preload.totalLength != C.LENGTH_UNSET.toLong() -> (preload.totalLength - dataSpec.position).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (direct) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val wanted = if (bytesRemaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), bytesRemaining).toInt()
        // The extractor reads across the preloaded head into the next range and seeks between them
        // (head, Cues, resume cluster), so serve whichever range holds this position before opening
        // the stream again — but only until the first read no range can serve (see [fallBack]).
        val held = when {
            fellBack -> null
            serveHeld -> preload.heldAt(position)
            else -> range?.takeIf { position < it.end }
        }
        held?.let { range = it }
        val servedFrom = position
        val readStartedAt = SystemClock.elapsedRealtime()
        val read = if (held != null) {
            val count = minOf(wanted.toLong(), held.end - position).toInt()
            System.arraycopy(held.bytes, (position - held.start).toInt(), buffer, offset, count)
            servedFromMemory += count
            count
        } else {
            readContinuation(buffer, offset, wanted)
        }
        val readMs = SystemClock.elapsedRealtime() - readStartedAt
        if (readMs >= SLOW_PREP_READ_MS) {
            StartupTraceMarks.mark(
                "prep_slow",
                "pos=$servedFrom len=$read ms=$readMs from=${if (held != null) "held" else "upstream"} " +
                    "fallback=$fellBack"
            )
        }
        if (read == C.RESULT_END_OF_INPUT) return read
        position += read
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= read
        return read
    }

    /**
     * The rest of this open reads the upstream, from [at] on: the preloaded ranges could not serve a
     * read, and feeling for a range again would only repeat the same miss a little later. Marked once,
     * so a slow start says on which byte the preload stopped helping (and how much it did serve).
     */
    private fun fallBack(at: Long) {
        if (fellBack) return
        fellBack = true
        StartupTraceMarks.mark(
            "prep_miss",
            "pos=$at served=${servedFromMemory}B " +
                "range=${range?.let { "${it.start}+${it.length}" } ?: "none"} " +
                "held=${preload.ranges.joinToString(",") { "${it.start}+${it.length}" }}"
        )
    }

    private fun readContinuation(buffer: ByteArray, offset: Int, length: Int): Int {
        // An extractor seek can land back in a held range and leave it again; a connection opened for
        // another position answers with the wrong bytes, so reopen at this one.
        if (continuation != null && continuationPosition != position) closeContinuation()
        val source = continuation ?: openContinuation()
        return try {
            val read = source.read(buffer, offset, length)
            if (read > 0) continuationPosition = position + read
            read
        } catch (e: IOException) {
            if (continuationIsUpstream) throw e
            // The idle preload connection was dropped by the server; reopen where it stood.
            Log.w(PRELOAD_TAG, "preloaded connection failed at $position (${e.message}); reopening")
            closeContinuation()
            fallBack(position)
            val reopened = openUpstreamAt(position)
            reopened.read(buffer, offset, length).also { if (it > 0) continuationPosition = position + it }
        }
    }

    /**
     * The connection to read past the preloaded bytes on: the preload's own if it still stands at
     * this position, which costs no round trip and so is still the preload serving prepare (marked
     * `src_live`), else the network — the one case it cannot serve, marked once by [fallBack].
     */
    private fun openContinuation(): DataSource {
        // With debug.nuvio.prep=0 this open serves only the range it was opened at, as it did before
        // the window work: the first read past it is the miss, whatever it continues on.
        if (!serveHeld) fallBack(position)
        preload.takeLive(position)?.let { source ->
            continuation = source
            continuationIsUpstream = false
            continuationPosition = position
            StartupTraceMarks.mark("src_live", "pos=$position served=${servedFromMemory}B")
            return source
        }
        fallBack(position)
        return openUpstreamAt(position)
    }

    private fun openUpstreamAt(at: Long): DataSource {
        val base = checkNotNull(spec)
        val length = if (bytesRemaining == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else bytesRemaining
        StartupTraceMarks.mark("src_net_cont", "pos=$at")
        val openedAt = SystemClock.elapsedRealtime()
        upstream.open(base.buildUpon().setPosition(at).setLength(length).build())
        StartupTraceMarks.mark("src_net_cont_opened", "pos=$at ms=${SystemClock.elapsedRealtime() - openedAt}")
        continuation = upstream
        continuationIsUpstream = true
        continuationPosition = at
        return upstream
    }

    /** Drops the open connection (the preload's live one or the upstream) and forgets where it stood. */
    private fun closeContinuation() {
        val source = continuation ?: return
        continuation = null
        continuationIsUpstream = false
        continuationPosition = -1L
        closeQuietly(source)
    }

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun getUri(): Uri? = when {
        direct -> upstream.uri
        continuationIsUpstream && continuation != null -> upstream.uri
        else -> preload.resolvedUri ?: spec?.uri
    }

    override fun getResponseHeaders(): Map<String, List<String>> = when {
        direct -> upstream.responseHeaders
        continuationIsUpstream && continuation != null -> upstream.responseHeaders
        else -> preload.responseHeaders
    }

    override fun close() {
        if (!direct && (servedFromMemory > 0L || fellBack)) {
            StartupTraceMarks.mark(
                "src_close",
                "served=${servedFromMemory}B fallback=$fellBack pos=$position"
            )
        }
        val source = continuation
        continuation = null
        continuationPosition = -1L
        range = null
        spec = null
        servedFromMemory = 0L
        fellBack = false
        try {
            if (direct) {
                upstream.close()
            } else {
                source?.close()
            }
        } finally {
            direct = false
            continuationIsUpstream = false
        }
    }
}

/** The bytes a resume warm holds, and where they start: [start] is null when there is no start cluster. */
internal class ResumeWarmWindow(val start: Long?, val length: Int)

/**
 * Where the window a resume warm holds begins and how long it is.
 *
 * A resume can start at one of two positions: [snappedCluster], the cue cluster of the keyframe the
 * resume snaps to (`debug.nuvio.ksync`), or [rawCluster], the cue cluster of the saved position
 * itself (the toggle off). With [mergeStarts] the window runs from the earlier of the two past the
 * later one, so a press on either position reads from the preload: a window anchored on one of them
 * leaves the other's first read to the network. One cluster ([clusterBytes]) past the later start,
 * capped at [maxBytes].
 */
internal fun resumeWarmWindow(
    snappedCluster: Long?,
    rawCluster: Long?,
    mergeStarts: Boolean,
    clusterBytes: Int,
    maxBytes: Int
): ResumeWarmWindow {
    if (snappedCluster == null || rawCluster == null || !mergeStarts) {
        return ResumeWarmWindow(snappedCluster, clusterBytes)
    }
    val start = minOf(snappedCluster, rawCluster)
    val length = (maxOf(snappedCluster, rawCluster) - start + clusterBytes)
        .coerceAtMost(maxBytes.toLong())
        .toInt()
    return ResumeWarmWindow(start, length)
}

/** Reads just enough Matroska structure to find the Cues index and the cluster a resume starts at. */
internal object MatroskaStartLayout {    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_SEEK_HEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEK_ID = 0x53ABL
    private const val ID_SEEK_POSITION = 0x53ACL
    private const val ID_INFO = 0x1549A966L
    private const val ID_TIMESTAMP_SCALE = 0x2AD7B1L
    private const val ID_CLUSTER = 0x1F43B675L
    private const val ID_CUES = 0x1C53BB6BL
    private const val ID_CUE_POINT = 0xBBL
    private const val ID_CUE_TIME = 0xB3L
    private const val ID_CUE_TRACK_POSITIONS = 0xB7L
    private const val ID_CUE_CLUSTER_POSITION = 0xF1L
    private const val ID_CUE_TRACK = 0xF7L
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_TRACK_ENTRY = 0xAEL
    private const val ID_TRACK_NUMBER = 0xD7L
    private const val ID_TRACK_TYPE = 0x83L
    private const val ID_CRC32 = 0xBFL
    private const val ID_VOID = 0xECL
    private const val TRACK_TYPE_VIDEO = 1L

    class Layout(
        val segmentDataStart: Long,
        val cuesPosition: Long?,
        val cuesInHead: Boolean,
        val timestampScale: Long,
        /** Track numbers of the video tracks, or null when the head holds no complete Tracks. */
        val videoTracks: Set<Long>? = null
    )

    /** [start] is where the element's ID begins, [dataStart] where its content does. */
    private class Header(val id: Long, val size: Long, val dataStart: Int, val start: Int)

    private fun width(first: Int): Int {
        for (i in 0 until 8) if (first and (0x80 shr i) != 0) return i + 1
        return 0
    }

    private fun header(b: ByteArray, len: Int, pos: Int): Header? {
        if (pos < 0 || pos >= len) return null
        val idWidth = width(b[pos].toInt() and 0xFF)
        if (idWidth == 0 || idWidth > 4 || pos + idWidth >= len) return null
        var id = 0L
        for (i in 0 until idWidth) id = (id shl 8) or (b[pos + i].toLong() and 0xFF)
        val sizePos = pos + idWidth
        val first = b[sizePos].toInt() and 0xFF
        val sizeWidth = width(first)
        if (sizeWidth == 0 || sizePos + sizeWidth > len) return null
        val mask = 0xFF shr sizeWidth
        var size = (first and mask).toLong()
        var allOnes = (first and mask) == mask
        for (i in 1 until sizeWidth) {
            val x = b[sizePos + i].toLong() and 0xFF
            size = (size shl 8) or x
            if (x != 0xFFL) allOnes = false
        }
        return Header(id, if (allOnes) -1L else size, sizePos + sizeWidth, pos)
    }

    private fun uint(b: ByteArray, pos: Int, size: Long): Long {
        var v = 0L
        for (i in 0 until size.toInt().coerceAtMost(8)) v = (v shl 8) or (b[pos + i].toLong() and 0xFF)
        return v
    }

    /** Children of the element whose data spans [start, end), as headers, stopping at the first unreadable one. */
    private inline fun forEachChild(b: ByteArray, start: Int, end: Int, action: (Header) -> Unit) {
        var pos = start
        while (pos < end) {
            val h = header(b, end, pos) ?: return
            if (h.size < 0 || h.dataStart + h.size > end) return
            action(h)
            pos = (h.dataStart + h.size).toInt()
        }
    }

    fun parse(b: ByteArray, len: Int): Layout? {
        val ebml = header(b, len, 0) ?: return null
        if (ebml.id != ID_EBML || ebml.size < 0 || ebml.dataStart + ebml.size >= len) return null
        val segmentPos = (ebml.dataStart + ebml.size).toInt()
        val segment = header(b, len, segmentPos) ?: return null
        if (segment.id != ID_SEGMENT) return null
        val segmentDataStart = segment.dataStart
        var cuesPosition: Long? = null
        var cuesInHead = false
        var timestampScale = 1_000_000L
        var videoTracks: Set<Long>? = null
        var pos = segmentDataStart
        while (pos < len) {
            val h = header(b, len, pos) ?: break
            if (h.id == ID_CLUSTER || h.size < 0) break
            val dataEnd = h.dataStart + h.size
            val complete = dataEnd <= len
            when (h.id) {
                ID_SEEK_HEAD -> if (complete && cuesPosition == null) {
                    forEachChild(b, h.dataStart, dataEnd.toInt()) { seek ->
                        if (seek.id != ID_SEEK) return@forEachChild
                        var seekId = -1L
                        var seekPosition = -1L
                        forEachChild(b, seek.dataStart, (seek.dataStart + seek.size).toInt()) { field ->
                            when (field.id) {
                                ID_SEEK_ID -> seekId = uint(b, field.dataStart, field.size)
                                ID_SEEK_POSITION -> seekPosition = uint(b, field.dataStart, field.size)
                            }
                        }
                        if (seekId == ID_CUES && seekPosition >= 0 && cuesPosition == null) {
                            cuesPosition = segmentDataStart + seekPosition
                        }
                    }
                }
                ID_INFO -> if (complete) {
                    forEachChild(b, h.dataStart, dataEnd.toInt()) { field ->
                        if (field.id == ID_TIMESTAMP_SCALE) {
                            uint(b, field.dataStart, field.size).takeIf { it > 0 }?.let { timestampScale = it }
                        }
                    }
                }
                ID_TRACKS -> if (complete && videoTracks == null) {
                    val found = HashSet<Long>()
                    forEachChild(b, h.dataStart, dataEnd.toInt()) { entry ->
                        if (entry.id != ID_TRACK_ENTRY) return@forEachChild
                        var number = -1L
                        var type = -1L
                        forEachChild(b, entry.dataStart, (entry.dataStart + entry.size).toInt()) { field ->
                            when (field.id) {
                                ID_TRACK_NUMBER -> number = uint(b, field.dataStart, field.size)
                                ID_TRACK_TYPE -> type = uint(b, field.dataStart, field.size)
                            }
                        }
                        if (type == TRACK_TYPE_VIDEO && number > 0) found += number
                    }
                    videoTracks = found
                }
                ID_CUES -> {
                    cuesPosition = pos.toLong()
                    cuesInHead = complete
                }
            }
            if (dataEnd > Int.MAX_VALUE) break
            pos = dataEnd.toInt()
        }
        return Layout(segmentDataStart.toLong(), cuesPosition, cuesInHead, timestampScale, videoTracks)
    }

    /** Full size of the Cues element starting at offset 0, header included. */
    fun cuesElementSize(b: ByteArray, len: Int): Long? {
        val h = header(b, len, 0) ?: return null
        if (h.id != ID_CUES || h.size < 0) return null
        return h.dataStart + h.size
    }

    /**
     * Segment-relative position of the last cluster a cue puts at or before [targetMs], from the Cues
     * element at [offset]. That is the cluster ExoPlayer's seek to the same position opens.
     */
    fun clusterBefore(b: ByteArray, offset: Int, len: Int, timestampScale: Long, targetMs: Long): Long? {
        val cues = header(b, len, offset) ?: return null
        if (cues.id != ID_CUES || cues.size < 0) return null
        val end = minOf(len.toLong(), cues.dataStart + cues.size).toInt()
        val targetTicks = targetMs * 1_000_000L / timestampScale
        var best: Long? = null
        forEachChild(b, cues.dataStart, end) { point ->
            if (point.id != ID_CUE_POINT) return@forEachChild
            var time = -1L
            var cluster = -1L
            forEachChild(b, point.dataStart, (point.dataStart + point.size).toInt()) { field ->
                when (field.id) {
                    ID_CUE_TIME -> time = uint(b, field.dataStart, field.size)
                    ID_CUE_TRACK_POSITIONS -> if (cluster < 0) {
                        forEachChild(b, field.dataStart, (field.dataStart + field.size).toInt()) { position ->
                            if (position.id == ID_CUE_CLUSTER_POSITION) cluster = uint(b, position.dataStart, position.size)
                        }
                    }
                }
            }
            if (time in 0..targetTicks && cluster >= 0) best = cluster
        }
        return best
    }

    /** What [videoCues] found, and whether it rewrote the Cues. */
    class VideoCues(
        val pointsBefore: Int,
        val pointsAfter: Int,
        val bytesBefore: Long,
        val bytesAfter: Long,
        val rewritten: Boolean,
        /** The whole element was in the bytes, so [keyframesMs] covers the file. */
        val complete: Boolean,
        /** Cue times of the video track (its keyframes), ascending, rounded up to whole ms. */
        val keyframesMs: LongArray
    )

    /** One CuePoint: whether it stays, the children that do and its new full length (header included). */
    private class PointPlan(val keep: Boolean, val whole: Boolean, val parts: List<Header>, val newSize: Long)

    /**
     * Scans the Cues element at [offset] for the cue points of [videoTracks]. With [rewrite], and when
     * the whole element is in [b] and something would go, compacts it in place to just those points:
     * same position, same ID and size-field width, only the video CueTrackPositions in each point,
     * CRC-32 and Void children dropped, and a Void filling the freed bytes up to the old end, so the
     * bytes after the Cues stay where they were. ffmpeg cues every subtitle packet, and the extractor
     * builds a seek index entry for every cue point, which on a many-subtitle file costs a second.
     */
    fun videoCues(
        b: ByteArray,
        offset: Int,
        len: Int,
        timestampScale: Long,
        videoTracks: Set<Long>,
        rewrite: Boolean
    ): VideoCues? {
        if (videoTracks.isEmpty()) return null
        val cues = header(b, len, offset) ?: return null
        if (cues.id != ID_CUES || cues.size < 0) return null
        val elementEnd = cues.dataStart + cues.size
        val end = minOf(len.toLong(), elementEnd).toInt()
        val keyframes = ArrayList<Long>()
        var points = 0
        var kept = 0
        var newContent = 0L
        var changes = false
        forEachChild(b, cues.dataStart, end) { child ->
            when (child.id) {
                // Dropped by a rewrite (a CRC would no longer match), but no reason for one.
                ID_CRC32, ID_VOID -> Unit
                ID_CUE_POINT -> {
                    points++
                    val plan = planPoint(b, child, videoTracks)
                    if (plan.keep) {
                        kept++
                        newContent += plan.newSize
                        if (!plan.whole) changes = true
                        cueTime(b, child)?.let { ticks ->
                            keyframes += (ticks * timestampScale + 999_999L) / 1_000_000L
                        }
                    } else {
                        changes = true
                    }
                }
                else -> newContent += child.dataStart + child.size - child.start
            }
        }
        val bytesBefore = elementEnd - offset
        val headerBytes = cues.dataStart - offset
        val gap = cues.size - newContent
        // A one-byte gap can't hold a Void; leave such a file as it is.
        val canRewrite = rewrite && changes && kept > 0 && elementEnd <= len && gap >= 2
        if (canRewrite) {
            var dst = cues.dataStart
            forEachChild(b, cues.dataStart, end) { child ->
                when (child.id) {
                    ID_CRC32, ID_VOID -> Unit
                    ID_CUE_POINT -> {
                        val plan = planPoint(b, child, videoTracks)
                        if (!plan.keep) return@forEachChild
                        val childEnd = (child.dataStart + child.size).toInt()
                        if (plan.whole) {
                            System.arraycopy(b, child.start, b, dst, childEnd - child.start)
                            dst += childEnd - child.start
                        } else {
                            // Same ID and size width as before; the parts only ever move down.
                            val idWidth = width(b[child.start].toInt() and 0xFF)
                            val sizeWidth = child.dataStart - child.start - idWidth
                            System.arraycopy(b, child.start, b, dst, idWidth)
                            writeVint(b, dst + idWidth, sizeWidth, plan.newSize - idWidth - sizeWidth)
                            dst += idWidth + sizeWidth
                            for (part in plan.parts) {
                                val partLength = (part.dataStart + part.size - part.start).toInt()
                                System.arraycopy(b, part.start, b, dst, partLength)
                                dst += partLength
                            }
                        }
                    }
                    else -> {
                        val length = (child.dataStart + child.size - child.start).toInt()
                        System.arraycopy(b, child.start, b, dst, length)
                        dst += length
                    }
                }
            }
            check(dst.toLong() == cues.dataStart + newContent) { "cues rewrite size mismatch" }
            val sizeWidth = cues.dataStart - offset - width(b[offset].toInt() and 0xFF)
            writeVint(b, cues.dataStart - sizeWidth, sizeWidth, newContent)
            writeVoid(b, dst, gap)
        }
        return VideoCues(
            pointsBefore = points,
            pointsAfter = if (canRewrite) kept else points,
            bytesBefore = bytesBefore,
            bytesAfter = if (canRewrite) headerBytes + newContent else bytesBefore,
            rewritten = canRewrite,
            complete = elementEnd <= len,
            keyframesMs = keyframes.sorted().toLongArray()
        )
    }

    private fun planPoint(b: ByteArray, point: Header, videoTracks: Set<Long>): PointPlan {
        val parts = ArrayList<Header>()
        var video = 0
        var other = 0
        var dropped = false
        forEachChild(b, point.dataStart, (point.dataStart + point.size).toInt()) { field ->
            when (field.id) {
                ID_CUE_TRACK_POSITIONS -> {
                    var track = -1L
                    forEachChild(b, field.dataStart, (field.dataStart + field.size).toInt()) { position ->
                        if (position.id == ID_CUE_TRACK) track = uint(b, position.dataStart, position.size)
                    }
                    if (track in videoTracks) {
                        video++
                        parts += field
                    } else {
                        other++
                    }
                }
                ID_CRC32, ID_VOID -> dropped = true
                else -> parts += field
            }
        }
        if (video == 0) return PointPlan(keep = false, whole = false, parts = emptyList(), newSize = 0L)
        val whole = other == 0 && !dropped
        val headerLength = point.dataStart - point.start
        if (whole) return PointPlan(true, true, parts, point.dataStart + point.size - point.start)
        val content = parts.sumOf { it.dataStart + it.size - it.start }
        return PointPlan(true, false, parts, headerLength + content)
    }

    private fun cueTime(b: ByteArray, point: Header): Long? {
        var time: Long? = null
        forEachChild(b, point.dataStart, (point.dataStart + point.size).toInt()) { field ->
            if (field.id == ID_CUE_TIME) time = uint(b, field.dataStart, field.size)
        }
        return time
    }

    /** Writes [value] as an EBML size of exactly [width] bytes. */
    private fun writeVint(b: ByteArray, pos: Int, width: Int, value: Long) {
        require(width in 1..8 && value >= 0 && value < (1L shl (7 * width)) - 1) { "size $value does not fit $width bytes" }
        for (i in 0 until width) b[pos + i] = (value ushr (8 * (width - 1 - i))).toByte()
        b[pos] = (b[pos].toInt() or (0x80 ushr (width - 1))).toByte()
    }

    /** A Void element exactly [length] (at least 2) bytes long at [pos]; its content is left as is. */
    private fun writeVoid(b: ByteArray, pos: Int, length: Long) {
        b[pos] = ID_VOID.toByte()
        if (length <= 9) {
            writeVint(b, pos + 1, (length - 1).toInt(), 0L)
        } else {
            writeVint(b, pos + 1, 8, length - 9)
        }
    }

    /** Last video keyframe at or before [positionMs], from [keyframesMs] (ascending). */
    fun keyframeAtOrBefore(keyframesMs: LongArray, positionMs: Long): Long? {
        var low = 0
        var high = keyframesMs.size - 1
        var best: Long? = null
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (keyframesMs[mid] <= positionMs) {
                best = keyframesMs[mid]
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return best
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun closeQuietly(source: DataSource) {
    try {
        source.close()
    } catch (_: Exception) {
    }
}
