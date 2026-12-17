package com.nuvio.tv.ui.screens.player

import android.graphics.Bitmap
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeekThumbnailControllerTest {

    @Test
    fun `eligibility accepts progressive http and file streams and rejects live, hls, dash, torrent and drm`() {
        val valid = SeekThumbnailSource(
            url = "https://cdn.example.com/movie.mkv",
            durationMs = 7_200_000L
        )
        assertTrue(SeekThumbnailPolicy.isEligible(valid))
        assertTrue(SeekThumbnailPolicy.isEligible(valid.copy(url = "file:///data/local/tmp/sample.mp4")))
        assertFalse(SeekThumbnailPolicy.isEligible(valid.copy(isLive = true)))
        assertFalse(SeekThumbnailPolicy.isEligible(valid.copy(isTorrent = true)))
        assertFalse(SeekThumbnailPolicy.isEligible(valid.copy(isEncrypted = true)))
        assertFalse(SeekThumbnailPolicy.isEligible(valid.copy(durationMs = 15_000L)))
        assertFalse(SeekThumbnailPolicy.isEligible(valid.copy(url = "https://cdn.example.com/live/master.m3u8?token=1")))
        assertFalse(SeekThumbnailPolicy.isEligible(valid.copy(url = "https://cdn.example.com/stream.mpd")))
        assertFalse(SeekThumbnailPolicy.isEligible(valid.copy(mimeType = "application/x-mpegURL")))
        assertFalse(SeekThumbnailPolicy.isEligible(valid.copy(url = "torrent://abc123")))
    }

    @Test
    fun `bucket quantization adapts to duration and clamps to valid stream bounds`() {
        assertEquals(5_000L, SeekThumbnailPolicy.bucketIntervalMs(10 * 60_000L))
        assertEquals(10_000L, SeekThumbnailPolicy.bucketIntervalMs(90 * 60_000L))
        assertEquals(15_000L, SeekThumbnailPolicy.bucketIntervalMs(180 * 60_000L))

        assertEquals(0L, SeekThumbnailPolicy.bucketMsFor(-5_000L, 600_000L))
        assertEquals(15_000L, SeekThumbnailPolicy.bucketMsFor(14_200L, 600_000L))
        assertEquals(599_000L, SeekThumbnailPolicy.bucketMsFor(600_000L, 600_000L))
    }

    @Test
    fun `falls back to secondary decoder when primary cannot open and serves cached buckets immediately`() = runBlocking {
        val fakeBitmap = mockk<Bitmap>(relaxed = true).apply {
            every { isRecycled } returns false
            every { width } returns 320
            every { height } returns 180
        }
        var fallbackExtracts = 0
        val failingPrimary = object : SeekFrameBackend {
            override fun open(url: String, headers: Map<String, String>): Boolean = false
            override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? = null
            override fun release() {}
        }
        val workingFallback = object : SeekFrameBackend {
            override fun open(url: String, headers: Map<String, String>): Boolean = true
            override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? {
                fallbackExtracts++
                return fakeBitmap
            }
            override fun release() {}
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = SeekThumbnailController(
            scope = scope,
            primaryBackendFactory = { failingPrimary },
            fallbackBackendFactory = { workingFallback },
            debounceMs = 0L,
            idleReleaseMs = 0L
        )
        try {
            val mp4Source = SeekThumbnailSource(url = "https://cdn.example.com/film.mp4", durationMs = 3_600_000L)
            assertFalse(SeekThumbnailPolicy.prefersFfmpegFirst(mp4Source))
            assertTrue(SeekThumbnailPolicy.prefersFfmpegFirst(mp4Source.copy(url = "https://cdn.example.com/film.mkv")))
            controller.requestPreview(mp4Source, positionMs = 122_000L, enabled = true)

            repeat(40) {
                if (controller.uiState.value.bitmap != null) return@repeat
                delay(25L)
            }
            assertNotNull(controller.uiState.value.bitmap)
            assertFalse(controller.uiState.value.isLoading)
            assertEquals(1, fallbackExtracts)

            // Same 10 s bucket (120_000 ms) hits cache with zero additional backend calls.
            controller.requestPreview(mp4Source, positionMs = 123_500L, enabled = true)
            assertNotNull(controller.uiState.value.bitmap)
            assertEquals(1, fallbackExtracts)

            controller.clearPreview()
            assertNull(controller.uiState.value.positionMs)
            assertNull(controller.uiState.value.bitmap)
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    @Test
    fun `repeated requests in the same in-flight bucket coalesce into one decode`() = runBlocking {
        val fakeBitmap = mockk<Bitmap>(relaxed = true).apply {
            every { isRecycled } returns false
            every { width } returns 320
            every { height } returns 180
        }
        var extracts = 0
        val slowBackend = object : SeekFrameBackend {
            override fun open(url: String, headers: Map<String, String>): Boolean = true
            override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? {
                extracts++
                Thread.sleep(150L)
                return fakeBitmap
            }
            override fun release() {}
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = SeekThumbnailController(
            scope = scope,
            primaryBackendFactory = { slowBackend },
            fallbackBackendFactory = { slowBackend },
            debounceMs = 0L,
            idleReleaseMs = 0L
        )
        try {
            val source = SeekThumbnailSource(url = "https://cdn.example.com/film.mp4", durationMs = 3_600_000L)
            controller.requestPreview(source, positionMs = 120_000L, enabled = true)
            delay(20L)
            controller.requestPreview(source, positionMs = 121_000L, enabled = true)
            delay(20L)
            controller.requestPreview(source, positionMs = 122_000L, enabled = true)

            repeat(40) {
                if (controller.uiState.value.bitmap != null) return@repeat
                delay(25L)
            }
            assertNotNull(controller.uiState.value.bitmap)
            assertEquals(122_000L, controller.uiState.value.positionMs)
            assertEquals(1, extracts)
        } finally {
            controller.release()
            scope.cancel()
        }
    }
}
