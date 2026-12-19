package com.nuvio.tv.ui.screens.player

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Family fork: a resolver that gives up answers HTTP 200 with a short "stream unavailable" video
 * instead of an error, so the player would play it as if it were the title. These rules tell such
 * a clip from the title at start, without a list of file names.
 */

/** Where the redirects of a playback URL ended and how large the body it answered with is. */
internal data class StreamStartResponse(
    val finalUrl: String,
    val redirected: Boolean,
    /** Whole body in bytes, or -1 when the server did not say. */
    val totalBytes: Long
)

/** The last answer per playback URL, written by [PlaybackConnectionEventListener]. */
internal object StreamStartResponses {
    private const val MAX_ENTRIES = 32

    /** Stands in for an HTTP status when nobody answered at the address. */
    const val STATUS_UNREACHABLE = 599

    private val entries = object : LinkedHashMap<String, StreamStartResponse>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StreamStartResponse>): Boolean =
            size > MAX_ENTRIES
    }

    /** Playback URLs whose last answer was an HTTP error, with its status. */
    private val refused = object : LinkedHashMap<String, Int>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>): Boolean = size > MAX_ENTRIES
    }

    /** An HTTP error answer for [requestUrl]; 416 is about the range asked for, not the source. */
    @Synchronized
    fun recordRefused(requestUrl: String, statusCode: Int) {
        if (statusCode >= 400 && statusCode != 416) refused[requestUrl] = statusCode
    }

    /** The HTTP error status [url] last answered with, or null when it last answered with a body. */
    @Synchronized
    fun refusedStatus(url: String): Int? =
        refused[url] ?: url.toHttpUrlOrNull()?.toString()?.let { refused[it] }

    @Synchronized
    fun record(requestUrl: String, finalUrl: String, statusCode: Int, contentRange: String?, contentLength: String?) {
        refused.remove(requestUrl)
        entries[requestUrl] = StreamStartResponse(
            finalUrl = finalUrl,
            redirected = finalUrl != requestUrl,
            totalBytes = totalBytes(statusCode, contentRange, contentLength)
        )
    }

    /** The answer for [url] as the player holds it; OkHttp keys by its own normalized form. */
    @Synchronized
    fun forUrl(url: String): StreamStartResponse? =
        entries[url] ?: url.toHttpUrlOrNull()?.toString()?.let { entries[it] }

    @Synchronized
    fun clear() {
        entries.clear()
        refused.clear()
    }

    internal fun totalBytes(statusCode: Int, contentRange: String?, contentLength: String?): Long {
        contentRange?.substringAfterLast('/', "")?.trim()?.toLongOrNull()?.let { return it }
        // A partial answer's Content-Length is the length of the part, not of the file.
        if (statusCode == 206) return -1L
        return contentLength?.trim()?.toLongOrNull() ?: -1L
    }
}

internal data class ErrorClipInput(
    val requestUrl: String,
    val response: StreamStartResponse?,
    /** What the player reports for the media, or 0 when unknown. */
    val durationMs: Long,
    /** The title's runtime (provider metadata or an earlier playback), or 0 when unknown. */
    val expectedRuntimeMs: Long,
    /** The file size the add-on announced for the stream, or 0 when unknown. */
    val expectedBytes: Long
)

internal object ErrorClipRules {
    const val TINY_FILE_BYTES = 5L * 1024 * 1024
    const val SHORT_CLIP_MS = 60_000L
    const val LONG_TITLE_MS = 10 * 60_000L
    const val SIZE_HINT_CLIP_MS = 5 * 60_000L
    const val LARGE_FILE_HINT_BYTES = 100L * 1024 * 1024

    const val REASON_ADDON_REDIRECT = "addon_static_redirect"
    const val REASON_SHORT_FOR_TITLE = "short_for_title"
    const val REASON_TINY_FOR_SIZE_HINT = "tiny_for_size_hint"
}

/**
 * Why the media that answered is an error clip and not the title, or null when it is the title.
 *
 * 1. The playback URL redirected to an .mp4 on the add-on's own origin that is tiny, or sits in a
 *    static folder when the size is unknown. A real file comes from a CDN on another host or is
 *    far larger.
 * 2. The media runs under a minute while the title is known to run ten minutes or more.
 * 3. The file is tiny and short while the add-on announced a file of 100 MB or more.
 *
 * Short content of its own (a trailer, a short) has no long runtime or large size on record and is
 * not redirected to a tiny file on the add-on's origin, so none of the rules match it.
 */
internal fun detectErrorClip(input: ErrorClipInput): String? {
    val response = input.response
    if (response != null && response.redirected) {
        val request = input.requestUrl.toHttpUrlOrNull()
        val target = response.finalUrl.toHttpUrlOrNull()
        if (request != null && target != null && request.host.equals(target.host, ignoreCase = true) &&
            target.encodedPath.endsWith(".mp4", ignoreCase = true)
        ) {
            val tiny = response.totalBytes in 1 until ErrorClipRules.TINY_FILE_BYTES
            val staticFolder = response.totalBytes <= 0L &&
                target.pathSegments.dropLast(1).any { it.equals("static", ignoreCase = true) }
            if (tiny || staticFolder) return ErrorClipRules.REASON_ADDON_REDIRECT
        }
    }
    val duration = input.durationMs
    if (duration in 1 until ErrorClipRules.SHORT_CLIP_MS && input.expectedRuntimeMs >= ErrorClipRules.LONG_TITLE_MS) {
        return ErrorClipRules.REASON_SHORT_FOR_TITLE
    }
    if (response != null && response.totalBytes in 1 until ErrorClipRules.TINY_FILE_BYTES &&
        input.expectedBytes >= ErrorClipRules.LARGE_FILE_HINT_BYTES &&
        duration in 1 until ErrorClipRules.SIZE_HINT_CLIP_MS
    ) {
        return ErrorClipRules.REASON_TINY_FOR_SIZE_HINT
    }
    return null
}

/** Minutes from a provider runtime such as "136 min", "2h 16min" or "45", as milliseconds; 0 when unreadable. */
internal fun parseRuntimeMs(runtime: String?): Long {
    val text = runtime?.trim()?.lowercase().orEmpty()
    if (text.isEmpty()) return 0L
    val hours = Regex("(\\d+)\\s*h").find(text)?.groupValues?.get(1)?.toLongOrNull()
    val minutes = Regex("(\\d+)\\s*m").find(text)?.groupValues?.get(1)?.toLongOrNull()
    val total = when {
        hours != null || minutes != null -> (hours ?: 0L) * 60L + (minutes ?: 0L)
        else -> text.toLongOrNull() ?: 0L
    }
    return total.coerceIn(0L, 24L * 60L) * 60_000L
}

/** The clip's name for the error text and the log: the last path part without its extension. */
internal fun errorClipName(response: StreamStartResponse?): String? =
    response?.finalUrl?.toHttpUrlOrNull()?.pathSegments?.lastOrNull()
        ?.substringBeforeLast('.')?.takeIf { it.isNotBlank() && it.length <= 48 }
