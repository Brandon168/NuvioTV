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
    @Volatile var ranges: List<Range> = emptyList()
    @Volatile var totalLength: Long = C.LENGTH_UNSET.toLong()
    @Volatile var resolvedUri: Uri? = null
    @Volatile var responseHeaders: Map<String, List<String>> = emptyMap()
    @Volatile var released = false
        private set
    @Volatile var job: Job? = null
    private var live: DataSource? = null
    private var livePosition = -1L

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

    @Synchronized
    fun setLive(source: DataSource, position: Long) {
        if (released) {
            closeQuietly(source)
            return
        }
        live = source
        livePosition = position
    }

    /** Hands over the open connection, once, to a reader that continues exactly where it stands. */
    @Synchronized
    fun takeLive(position: Long): DataSource? {
        val source = live ?: return null
        if (position != livePosition) return null
        live = null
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
    private const val RESUME_CLUSTER_BYTES = 2 * 1024 * 1024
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
            candidate
        }
        Log.i(PRELOAD_TAG, "player claimed preload for ${preload.owner}")
        scope.launch {
            delay(CLAIMED_RETIRE_MS)
            preload.retire()
        }
        return preload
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
                head = readBounded(preload, factory, uri, 0L, RESUME_HEAD_BYTES, rememberTotal = true)
            }
            ranges += head
            val layout = MatroskaStartLayout.parse(head.bytes, head.length)
            var cues: StreamStartupPreload.Range? = null
            val cuesPosition = layout?.cuesPosition
            if (cuesPosition != null && !head.contains(cuesPosition)) {
                cues = runCatching { readCues(preload, factory, uri, cuesPosition) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
                cues?.let { ranges += it }
            }
            if (resumePositionMs > 0L && layout != null) {
                val cueSource = if (cues != null) cues else head.takeIf { layout.cuesInHead }
                val clusterPosition = cueSource?.let { range ->
                    val offset = (layout.cuesPosition!! - range.start).toInt()
                    MatroskaStartLayout.clusterBefore(
                        range.bytes, offset, range.length, layout.timestampScale, resumePositionMs
                    )
                }?.let { layout.segmentDataStart + it }
                if (clusterPosition != null && ranges.none { it.contains(clusterPosition) }) {
                    val source = factory.createDataSource()
                    live = source
                    val opened = source.open(DataSpec.Builder().setUri(uri).setPosition(clusterPosition).build())
                    rememberResponse(preload, source, opened, position = clusterPosition)
                    val cluster = readRange(preload, source, clusterPosition, RESUME_CLUSTER_BYTES)
                    ranges += cluster
                    if (cluster.length == RESUME_CLUSTER_BYTES) {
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
                release(preload.owner)
                return
            }
        }
        delay(LIVE_MAX_IDLE_MS)
        preload.dropLive()
        delay(UNCLAIMED_MAX_MS)
        release(preload.owner)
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
            if (read == C.RESULT_END_OF_INPUT) break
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
    private var direct = false

    class Factory(
        private val upstream: DataSource.Factory,
        private val preload: StreamStartupPreload
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            PreloadedStartDataSource(upstream.createDataSource(), preload)
    }

    override fun open(dataSpec: DataSpec): Long {
        val hit = if (dataSpec.uri.toString() == preload.url) {
            preload.rangeFor(dataSpec.position, StreamStartupPreloader.PLAYER_WAIT_MS)
        } else {
            null
        }
        if (hit == null) {
            direct = true
            return upstream.open(dataSpec)
        }
        direct = false
        range = hit
        spec = dataSpec
        position = dataSpec.position
        bytesRemaining = dataSpec.length
        return when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            preload.totalLength != C.LENGTH_UNSET.toLong() -> preload.totalLength - dataSpec.position
            else -> C.LENGTH_UNSET.toLong()
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (direct) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val wanted = if (bytesRemaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), bytesRemaining).toInt()
        val held = range
        val read = if (held != null && position < held.end) {
            val count = minOf(wanted.toLong(), held.end - position).toInt()
            System.arraycopy(held.bytes, (position - held.start).toInt(), buffer, offset, count)
            count
        } else {
            readContinuation(buffer, offset, wanted)
        }
        if (read == C.RESULT_END_OF_INPUT) return read
        position += read
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= read
        return read
    }

    private fun readContinuation(buffer: ByteArray, offset: Int, length: Int): Int {
        val source = continuation ?: openContinuation()
        return try {
            source.read(buffer, offset, length)
        } catch (e: IOException) {
            if (continuationIsUpstream) throw e
            // The idle preload connection was dropped by the server; reopen where it stood.
            Log.w(PRELOAD_TAG, "preloaded connection failed at $position (${e.message}); reopening")
            closeQuietly(source)
            continuation = null
            openUpstreamAt(position).read(buffer, offset, length)
        }
    }

    private fun openContinuation(): DataSource {
        preload.takeLive(position)?.let { source ->
            continuation = source
            continuationIsUpstream = false
            return source
        }
        return openUpstreamAt(position)
    }

    private fun openUpstreamAt(at: Long): DataSource {
        val base = checkNotNull(spec)
        val length = if (bytesRemaining == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else bytesRemaining
        upstream.open(base.buildUpon().setPosition(at).setLength(length).build())
        continuation = upstream
        continuationIsUpstream = true
        return upstream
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
        val source = continuation
        continuation = null
        range = null
        spec = null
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

/** Reads just enough Matroska structure to find the Cues index and the cluster a resume starts at. */
internal object MatroskaStartLayout {
    private const val ID_EBML = 0x1A45DFA3L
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

    class Layout(
        val segmentDataStart: Long,
        val cuesPosition: Long?,
        val cuesInHead: Boolean,
        val timestampScale: Long
    )

    private class Header(val id: Long, val size: Long, val dataStart: Int)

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
        return Header(id, if (allOnes) -1L else size, sizePos + sizeWidth)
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
                ID_CUES -> {
                    cuesPosition = pos.toLong()
                    cuesInHead = complete
                }
            }
            if (dataEnd > Int.MAX_VALUE) break
            pos = dataEnd.toInt()
        }
        return Layout(segmentDataStart.toLong(), cuesPosition, cuesInHead, timestampScale)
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
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun closeQuietly(source: DataSource) {
    try {
        source.close()
    } catch (_: Exception) {
    }
}
