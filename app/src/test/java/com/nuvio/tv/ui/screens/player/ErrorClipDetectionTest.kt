package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ErrorClipDetectionTest {
    private val playback = "https://aio.example.org/api/v1/debrid/playback/abc/def/Movie.2020.mkv"
    private val twoHours = 2 * 60 * 60_000L
    private val gb = 1024L * 1024 * 1024

    private fun input(
        response: StreamStartResponse? = null,
        durationMs: Long = 0L,
        expectedRuntimeMs: Long = 0L,
        expectedBytes: Long = 0L
    ) = ErrorClipInput(playback, response, durationMs, expectedRuntimeMs, expectedBytes)

    private fun redirectedTo(url: String, bytes: Long) = StreamStartResponse(url, redirected = true, totalBytes = bytes)

    @Test
    fun redirectToATinyMp4OnTheAddonOriginIsAClip() {
        // AIOStreams: 307 to /static/<code>.mp4, about 20 KB and 120 s long.
        val clip = input(redirectedTo("https://aio.example.org/static/download_failed.mp4", 19_856), durationMs = 120_000)
        assertEquals(ErrorClipRules.REASON_ADDON_REDIRECT, detectErrorClip(clip))
        // Torrentio shape: another folder, no list of names involved.
        val other = input(redirectedTo("https://aio.example.org/videos/downloading_v3.mp4", 118_743))
        assertEquals(ErrorClipRules.REASON_ADDON_REDIRECT, detectErrorClip(other))
    }

    @Test
    fun anHttpErrorAnswerIsRememberedUntilTheUrlAnswersWithABody() {
        StreamStartResponses.clear()
        StreamStartResponses.recordRefused(playback, 502)
        assertEquals(502, StreamStartResponses.refusedStatus(playback))
        StreamStartResponses.recordRefused("https://aio.example.org/other.mkv", 416)
        assertNull(StreamStartResponses.refusedStatus("https://aio.example.org/other.mkv"))
        StreamStartResponses.record(playback, playback, 206, "bytes 0-1/4000000000", "2")
        assertNull(StreamStartResponses.refusedStatus(playback))
        StreamStartResponses.clear()
    }

    @Test
    fun everyClipTheFamilyServerAnswersWithIsAClip() {
        val names = listOf(
            "downloading", "429", "download_failed", "500", "401", "403", "no_matching_file", "payment_required",
            "store_limit_exceeded", "unavailable_for_legal_reasons", "content_proxy_limit_reached", "200"
        )
        val requests = listOf(playback, "https://aio.example.org/api/v1/debrid/playback-ext/abc/def/Movie.2020.mkv")
        for (request in requests) for (name in names) for (bytes in listOf(19_856L, -1L)) {
            val clip = ErrorClipInput(request, redirectedTo("https://aio.example.org/static/$name.mp4", bytes), 120_000, 0, 0)
            assertEquals("$request $name $bytes", ErrorClipRules.REASON_ADDON_REDIRECT, detectErrorClip(clip))
        }
    }

    @Test
    fun redirectToAStaticMp4OfUnknownSizeIsAClip() {
        val clip = input(redirectedTo("https://aio.example.org/static/500.mp4", -1))
        assertEquals(ErrorClipRules.REASON_ADDON_REDIRECT, detectErrorClip(clip))
        assertNull(detectErrorClip(input(redirectedTo("https://aio.example.org/files/movie.mp4", -1))))
    }

    @Test
    fun redirectToACdnOrALargeFileIsTheTitle() {
        assertNull(detectErrorClip(input(redirectedTo("https://cdn.example.net/dl/Movie.2020.mp4", 4 * gb), twoHours, twoHours, 4 * gb)))
        // Same origin but a real file: a self-hosted add-on that redirects to its own files.
        assertNull(detectErrorClip(input(redirectedTo("https://aio.example.org/static/Movie.2020.mp4", 4 * gb), twoHours)))
        // A tiny mp4 on another host is not the add-on's own clip; only the other rules may match it.
        assertNull(detectErrorClip(input(redirectedTo("https://cdn.example.net/static/500.mp4", 20_000))))
    }

    @Test
    fun aDirectAnswerIsNotARedirectClip() {
        val direct = StreamStartResponse(playback, redirected = false, totalBytes = 20_000)
        assertNull(detectErrorClip(input(direct)))
    }

    @Test
    fun underAMinuteForALongTitleIsAClip() {
        // Comet's NOT_FOUND.mp4: about 8 s, served with HTTP 200.
        assertEquals(ErrorClipRules.REASON_SHORT_FOR_TITLE, detectErrorClip(input(durationMs = 8_000, expectedRuntimeMs = twoHours)))
        assertEquals(ErrorClipRules.REASON_SHORT_FOR_TITLE, detectErrorClip(input(durationMs = 59_000, expectedRuntimeMs = 10 * 60_000L)))
    }

    @Test
    fun shortContentOfItsOwnIsNotAClip() {
        // A trailer or a short: no runtime on record, or a short one.
        assertNull(detectErrorClip(input(durationMs = 30_000)))
        assertNull(detectErrorClip(input(durationMs = 45_000, expectedRuntimeMs = 60_000)))
        assertNull(detectErrorClip(input(durationMs = 50_000, expectedRuntimeMs = 9 * 60_000L)))
        // A 2.5 MB trailer the add-on serves itself, with no size or runtime on record.
        val trailer = StreamStartResponse(playback, redirected = false, totalBytes = 2_500_000)
        assertNull(detectErrorClip(input(trailer, durationMs = 90_000)))
    }

    @Test
    fun aLongTitleThatPlaysIsNotAClip() {
        assertNull(detectErrorClip(input(durationMs = twoHours, expectedRuntimeMs = twoHours, expectedBytes = 4 * gb)))
        assertNull(detectErrorClip(input(durationMs = 0L, expectedRuntimeMs = twoHours)))
        assertNull(detectErrorClip(input(durationMs = 60_000, expectedRuntimeMs = twoHours)))
    }

    @Test
    fun tinyFileForALargeAnnouncedSizeIsAClip() {
        val direct = StreamStartResponse(playback, redirected = false, totalBytes = 22_000)
        assertEquals(
            ErrorClipRules.REASON_TINY_FOR_SIZE_HINT,
            detectErrorClip(input(direct, durationMs = 120_000, expectedBytes = 20 * gb))
        )
        // An HLS playlist is tiny too, but the media it describes runs the full length.
        assertNull(detectErrorClip(input(direct, durationMs = twoHours, expectedBytes = 20 * gb)))
        assertNull(detectErrorClip(input(direct, durationMs = 0L, expectedBytes = 20 * gb)))
        assertNull(detectErrorClip(input(direct, durationMs = 120_000, expectedBytes = 50L * 1024 * 1024)))
    }

    @Test
    fun totalBytesComeFromTheRangeTotalOrAWholeAnswer() {
        assertEquals(19_856L, StreamStartResponses.totalBytes(206, "bytes 0-19855/19856", "19856"))
        assertEquals(4_000_000_000L, StreamStartResponses.totalBytes(206, "bytes 0-1023/4000000000", "1024"))
        assertEquals(-1L, StreamStartResponses.totalBytes(206, "bytes 0-1023/*", "1024"))
        assertEquals(-1L, StreamStartResponses.totalBytes(206, null, "1024"))
        assertEquals(413_778L, StreamStartResponses.totalBytes(200, null, "413778"))
        assertEquals(-1L, StreamStartResponses.totalBytes(200, null, null))
    }

    @Test
    fun answersAreFoundByThePlayersFormOfTheUrl() {
        StreamStartResponses.clear()
        // OkHttp normalizes the URL it reports; the player keeps the add-on's own spelling.
        val asPlayed = "https://AIO.example.org/playback/a b/file.mkv"
        val asOkHttp = "https://aio.example.org/playback/a%20b/file.mkv"
        StreamStartResponses.record(asOkHttp, "https://aio.example.org/static/500.mp4", 200, null, "21982")
        val response = StreamStartResponses.forUrl(asPlayed)
        assertEquals(true, response?.redirected)
        assertEquals(21_982L, response?.totalBytes)
        assertEquals("500", errorClipName(response))
        // A later good answer for the same URL replaces the clip.
        StreamStartResponses.record(asOkHttp, "https://cdn.example.net/file.mkv", 206, "bytes 0-9/5000000000", "10")
        assertNull(detectErrorClip(ErrorClipInput(asPlayed, StreamStartResponses.forUrl(asPlayed), 0L, 0L, 0L)))
        StreamStartResponses.clear()
    }

    @Test
    fun providerRuntimesAreRead() {
        assertEquals(136 * 60_000L, parseRuntimeMs("136 min"))
        assertEquals(136 * 60_000L, parseRuntimeMs("2h 16min"))
        assertEquals(120 * 60_000L, parseRuntimeMs("2h"))
        assertEquals(45 * 60_000L, parseRuntimeMs("45"))
        assertEquals(0L, parseRuntimeMs(null))
        assertEquals(0L, parseRuntimeMs("N/A"))
    }
}
