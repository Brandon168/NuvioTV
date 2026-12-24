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
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class SeekThumbnailControllerTest {

    private fun fakeBitmap(w: Int = 320, h: Int = 180): Bitmap = mockk<Bitmap>(relaxed = true).apply {
        every { isRecycled } returns false
        every { width } returns w
        every { height } returns h
    }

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
        val bmp = fakeBitmap()
        var fallbackExtracts = 0
        val failingPrimary = object : SeekFrameBackend {
            override val name: String = "FakePrimary"
            override fun open(url: String, headers: Map<String, String>): Boolean = false
            override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? = null
            override fun release() {}
        }
        val workingFallback = object : SeekFrameBackend {
            override val name: String = "FakeFallback"
            override fun open(url: String, headers: Map<String, String>): Boolean = true
            override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? {
                fallbackExtracts++
                return bmp
            }
            override fun release() {}
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = SeekThumbnailController(
            scope = scope,
            primaryBackendFactory = { failingPrimary },
            fallbackBackendFactory = { workingFallback },
            idleReleaseMs = 0L
        )
        try {
            val mp4Source = SeekThumbnailSource(
                url = "https://cdn.example.com/film.mp4",
                durationMs = 3_600_000L,
                videoWidth = 1920,
                videoHeight = 1080
            )
            controller.requestPreview(mp4Source, positionMs = 122_000L, enabled = true)

            repeat(40) {
                if (controller.uiState.value.bitmap != null && !controller.uiState.value.isLoading) return@repeat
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
        val bmp = fakeBitmap()
        val extracts = AtomicInteger(0)
        val slowBackend = object : SeekFrameBackend {
            override val name: String = "FakeSlow"
            override fun open(url: String, headers: Map<String, String>): Boolean = true
            override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? {
                extracts.incrementAndGet()
                Thread.sleep(150L)
                return bmp
            }
            override fun release() {}
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = SeekThumbnailController(
            scope = scope,
            primaryBackendFactory = { slowBackend },
            fallbackBackendFactory = { slowBackend },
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
                if (controller.uiState.value.bitmap != null && !controller.uiState.value.isLoading) return@repeat
                delay(25L)
            }
            assertNotNull(controller.uiState.value.bitmap)
            assertEquals(122_000L, controller.uiState.value.positionMs)
            assertEquals(1, extracts.get())
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    /**
     * Regression for Master TV logcat bugs #1 (debounce starvation while holding) and #3
     * (un-cancellable future.get() cascade tripping streamUnsupported after 3 stale timeouts).
     */
    @Test
    fun `rapid scrub bucket changes while decode is in flight do not starve decode or trip circuit breaker`() = runBlocking {
        val decodedBuckets = CopyOnWriteArrayList<Long>()
        val openCount = AtomicInteger(0)
        val backend = object : SeekFrameBackend {
            override val name: String = "MediaMetadataRetriever"
            override fun open(url: String, headers: Map<String, String>): Boolean {
                openCount.incrementAndGet()
                return true
            }
            override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? {
                Thread.sleep(180L)
                decodedBuckets.add(timeMs)
                return fakeBitmap()
            }
            override fun release() {}
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = SeekThumbnailController(
            scope = scope,
            primaryBackendFactory = { backend },
            fallbackBackendFactory = { backend },
            idleReleaseMs = 0L,
            openTimeoutMs = 1_500L,
            frameTimeoutMs = 1_000L
        )
        try {
            val source = SeekThumbnailSource(
                url = "https://cdn.example.com/4k-movie.mkv",
                durationMs = 7_200_000L,
                videoWidth = 3840,
                videoHeight = 2160
            )
            // Simulate holding DPAD_RIGHT: 12 ticks jumping 10s each every 25ms (total 275ms > 180ms decode).
            for (i in 1..12) {
                controller.requestPreview(source, positionMs = i * 10_000L, enabled = true)
                delay(25L)
            }

            repeat(60) {
                if (controller.uiState.value.bitmap != null && !controller.uiState.value.isLoading) return@repeat
                delay(25L)
            }

            assertNotNull("Frame should be rendered after holding scrub", controller.uiState.value.bitmap)
            assertFalse(controller.uiState.value.isLoading)
            assertEquals(120_000L, controller.uiState.value.positionMs)
            assertEquals("Backend must only be opened once (no hung-executor resets)", 1, openCount.get())
            assertTrue("First bucket must start immediately without starvation", decodedBuckets.contains(10_000L))
            assertEquals("Final bucket must be decoded last", 120_000L, decodedBuckets.last())
            assertTrue(
                "Intermediate buckets should be conflated (got ${decodedBuckets.size}: $decodedBuckets)",
                decodedBuckets.size <= 4
            )

            // Verify releasing mid-decode still caches the completed frame without re-showing preview.
            controller.requestPreview(source, positionMs = 500_000L, enabled = true)
            delay(30L)
            controller.clearPreview()
            assertNull(controller.uiState.value.positionMs)
            delay(250L)
            assertNull("Cleared preview must stay hidden after in-flight decode completes", controller.uiState.value.positionMs)
            assertTrue("Completed frame must still be cached after clearPreview", decodedBuckets.contains(500_000L))

            val countBefore = decodedBuckets.size
            controller.requestPreview(source, positionMs = 500_000L, enabled = true)
            assertNotNull("Cached frame should display immediately on next scrub", controller.uiState.value.bitmap)
            assertFalse(controller.uiState.value.isLoading)
            assertEquals(countBefore, decodedBuckets.size)
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    /**
     * Regression for Master TV logcat bug #2: hardware MediaMetadataRetriever must ALWAYS be tried
     * first for .mkv, and software NextLibFFmpeg fallback must refuse >1080p (4K) streams.
     */
    @Test
    fun `hardware primary is always tried first for mkv and software ffmpeg fallback rejects 4k streams`() = runBlocking {
        val openOrder = CopyOnWriteArrayList<String>()
        val workingPrimary = object : SeekFrameBackend {
            override val name: String = "MediaMetadataRetriever"
            override fun open(url: String, headers: Map<String, String>): Boolean {
                openOrder.add(name)
                return true
            }
            override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? = fakeBitmap()
            override fun release() {}
        }
        val trackingFallback = object : SeekFrameBackend {
            override val name: String = "NextLibFFmpeg"
            override fun open(url: String, headers: Map<String, String>): Boolean {
                openOrder.add(name)
                return true
            }
            override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? = fakeBitmap()
            override fun release() {}
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val mkvController = SeekThumbnailController(
            scope = scope,
            primaryBackendFactory = { workingPrimary },
            fallbackBackendFactory = { trackingFallback },
            idleReleaseMs = 0L
        )
        try {
            val mkvSource = SeekThumbnailSource(
                url = "https://cdn.example.com/while-you-were-sleeping.mkv",
                durationMs = 6_000_000L,
                mimeType = "video/x-matroska",
                videoWidth = 3840,
                videoHeight = 2160
            )
            mkvController.requestPreview(mkvSource, positionMs = 60_000L, enabled = true)
            repeat(40) {
                if (mkvController.uiState.value.bitmap != null) return@repeat
                delay(25L)
            }
            assertNotNull(mkvController.uiState.value.bitmap)
            assertEquals(listOf("MediaMetadataRetriever"), openOrder)
        } finally {
            mkvController.release()
        }

        // Now verify 4K stream NEVER falls back to software FFmpeg when hardware fails.
        assertTrue(SeekThumbnailPolicy.exceedsSoftwareDecodeResolution(3840, 2160))
        assertTrue(SeekThumbnailPolicy.exceedsSoftwareDecodeResolution(3840, 1600))
        assertTrue(SeekThumbnailPolicy.exceedsSoftwareDecodeResolution(2560, 1440))
        assertFalse(SeekThumbnailPolicy.exceedsSoftwareDecodeResolution(1920, 1080))
        assertFalse(SeekThumbnailPolicy.exceedsSoftwareDecodeResolution(1920, 1088))

        val fallbackOpenedFor4k = AtomicInteger(0)
        val failingPrimary = object : SeekFrameBackend {
            override val name: String = "MediaMetadataRetriever"
            override fun open(url: String, headers: Map<String, String>): Boolean = false
            override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? = null
            override fun release() {}
        }
        val guardedFallback = object : SeekFrameBackend {
            override val name: String = "NextLibFFmpeg"
            override fun open(url: String, headers: Map<String, String>): Boolean {
                fallbackOpenedFor4k.incrementAndGet()
                return true
            }
            override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? = fakeBitmap()
            override fun release() {}
        }

        val controller4k = SeekThumbnailController(
            scope = scope,
            primaryBackendFactory = { failingPrimary },
            fallbackBackendFactory = { guardedFallback },
            idleReleaseMs = 0L
        )
        try {
            val source4k = SeekThumbnailSource(
                url = "https://cdn.example.com/4k-hdr.mkv",
                durationMs = 6_000_000L,
                videoWidth = 3840,
                videoHeight = 2160
            )
            controller4k.requestPreview(source4k, positionMs = 60_000L, enabled = true)
            repeat(40) {
                if (!controller4k.uiState.value.isLoading) return@repeat
                delay(25L)
            }
            assertNull(controller4k.uiState.value.bitmap)
            assertFalse(controller4k.uiState.value.isLoading)
            assertEquals("Software FFmpeg must not open for 4K streams", 0, fallbackOpenedFor4k.get())
        } finally {
            controller4k.release()
            scope.cancel()
        }
    }

    private fun waitUntil(timeoutMs: Long = 3_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10L)
        }
        return condition()
    }

    /**
     * Real TV, 4K MKV: the first frame of a new extractor took 15 s (one-time keyframe walk).
     * The prewarm pays it: one frame at the playback position, cached, backend marked warm.
     */
    @Test
    fun `prewarm decodes one frame at the playback position and the first scrub reuses the warm backend`() = runBlocking {
        val openCount = AtomicInteger(0)
        val extracts = CopyOnWriteArrayList<Long>()
        val backend = object : SeekFrameBackend {
            override val name: String = "MediaMetadataRetriever"
            override fun open(url: String, headers: Map<String, String>): Boolean {
                openCount.incrementAndGet()
                return true
            }
            override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? {
                extracts.add(timeMs)
                // The cold frame is far slower than the warm frame timeout.
                if (extracts.size == 1) Thread.sleep(400L)
                return fakeBitmap()
            }
            override fun release() {}
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = SeekThumbnailController(
            scope = scope,
            primaryBackendFactory = { backend },
            fallbackBackendFactory = { throw AssertionError("unused") },
            idleReleaseMs = 0L,
            frameTimeoutMs = 150L
        )
        try {
            val source = SeekThumbnailSource(url = "https://cdn.example.com/movie.mkv", durationMs = 3_600_000L)
            controller.prewarm(source, positionMs = 41_000L, enabled = true)
            assertTrue(waitUntil { extracts.size == 1 })
            Thread.sleep(600L)
            assertEquals(1, openCount.get())
            assertEquals(listOf(40_000L), extracts.toList())
            assertNull("Prewarm must not show a preview", controller.uiState.value.positionMs)

            // Warm now: a second prewarm is a no-op and the cached bucket is served at once.
            controller.prewarm(source, positionMs = 90_000L, enabled = true)
            controller.requestPreview(source, positionMs = 40_000L, enabled = true)
            assertNotNull("Prewarm frame must be in the cache", controller.uiState.value.bitmap)
            assertFalse(controller.uiState.value.isLoading)

            controller.requestPreview(source, positionMs = 600_000L, enabled = true)
            assertTrue(waitUntil { extracts.size == 2 && !controller.uiState.value.isLoading })
            assertEquals("First scrub should reuse prewarmed backend", 1, openCount.get())
            assertEquals(listOf(40_000L, 600_000L), extracts.toList())
        } finally {
            controller.release()
            scope.cancel()
        }
    }

    @Test
    fun `prewarm failures and timeouts never count as decode failures`() = runBlocking {
        for (warmupHangs in listOf(true, false)) {
            val hang = CountDownLatch(1)
            val opens = AtomicInteger(0)
            val extracts = AtomicInteger(0)
            val factory = {
                val id = opens.incrementAndGet()
                object : SeekFrameBackend {
                    override val name: String = "Fake$id"
                    override fun open(url: String, headers: Map<String, String>): Boolean = true
                    override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? {
                        val n = extracts.incrementAndGet()
                        if (warmupHangs && n == 1) while (hang.count > 0L) runCatching { hang.await() }
                        return null
                    }
                    override fun release() {}
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val controller = SeekThumbnailController(
                scope = scope,
                primaryBackendFactory = factory,
                fallbackBackendFactory = { throw AssertionError("4K must never open software fallback") },
                idleReleaseMs = 0L,
                openTimeoutMs = 50L,
                frameTimeoutMs = 150L,
                coldDecodeTimeoutMs = 150L
            )
            try {
                val source = SeekThumbnailSource(
                    url = "https://cdn.example.com/film-2160p.mkv",
                    durationMs = 6_000_000L,
                    videoWidth = 3840,
                    videoHeight = 2160
                )
                controller.prewarm(source, positionMs = 60_000L, enabled = true)
                assertTrue(waitUntil { extracts.get() == 1 })
                Thread.sleep(400L)
                // A failed warm-up is not tried again on the same stream.
                controller.prewarm(source, positionMs = 60_000L, enabled = true)
                Thread.sleep(150L)
                assertEquals(1, extracts.get())
                assertEquals(1, opens.get())

                // The limit is 3 decode failures in a row. Two failed scrubs after the failed
                // warm-up must leave previews enabled: the warm-up was not one of the three.
                controller.requestPreview(source, positionMs = 600_000L, enabled = true)
                assertTrue(waitUntil { extracts.get() == 2 && !controller.uiState.value.isLoading })
                controller.requestPreview(source, positionMs = 1_200_000L, enabled = true)
                assertTrue(waitUntil { extracts.get() == 3 && !controller.uiState.value.isLoading })
                controller.requestPreview(source, positionMs = 1_800_000L, enabled = true)
                // A fourth decode only happens if previews are still enabled. Do not read isLoading
                // right after the request: this fake returns at once and may already have finished.
                assertTrue(
                    "Warm-up failure (hang=$warmupHangs) must not count toward the limit",
                    waitUntil { extracts.get() == 4 && !controller.uiState.value.isLoading }
                )
                // The third real failure is what disables the stream.
                controller.requestPreview(source, positionMs = 2_400_000L, enabled = true)
                assertFalse(controller.uiState.value.isLoading)
            } finally {
                hang.countDown()
                controller.release()
                scope.cancel()
            }
        }
    }

    @Test
    fun `a scrub during the warm-up waits for it and then decodes the latest position on the same backend`() = runBlocking {
        val walk = CountDownLatch(1)
        val opens = AtomicInteger(0)
        val releases = AtomicInteger(0)
        val extracts = CopyOnWriteArrayList<Long>()
        val factory = {
            opens.incrementAndGet()
            object : SeekFrameBackend {
                override val name: String = "MediaMetadataRetriever"
                override fun open(url: String, headers: Map<String, String>): Boolean = true
                override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? {
                    extracts.add(timeMs)
                    if (extracts.size == 1) while (walk.count > 0L) runCatching { walk.await() }
                    return fakeBitmap()
                }
                override fun release() {
                    releases.incrementAndGet()
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = SeekThumbnailController(
            scope = scope,
            primaryBackendFactory = factory,
            fallbackBackendFactory = { throw AssertionError("unused") },
            idleReleaseMs = 0L,
            openTimeoutMs = 100L,
            // A scrub's own allowance is far shorter than the walk still in flight.
            frameTimeoutMs = 150L,
            coldDecodeTimeoutMs = 10_000L
        )
        try {
            val source = SeekThumbnailSource(url = "https://cdn.example.com/movie.mkv", durationMs = 3_600_000L)
            controller.prewarm(source, positionMs = 40_000L, enabled = true)
            assertTrue(waitUntil { extracts.size == 1 })

            controller.requestPreview(source, positionMs = 300_000L, enabled = true)
            controller.requestPreview(source, positionMs = 600_000L, enabled = true)
            controller.requestPreview(source, positionMs = 900_000L, enabled = true)
            Thread.sleep(700L)
            assertEquals("Scrub must wait for the walk, not start another", 1, extracts.size)
            assertEquals(1, opens.get())
            assertTrue(controller.uiState.value.isLoading)
            assertNull(controller.uiState.value.bitmap)

            walk.countDown()
            assertTrue(waitUntil { controller.uiState.value.bitmap != null && !controller.uiState.value.isLoading })
            assertEquals(listOf(40_000L, 900_000L), extracts.toList())
            assertEquals(1, opens.get())
            assertEquals(0, releases.get())
        } finally {
            walk.countDown()
            controller.release()
            scope.cancel()
        }
    }

    /**
     * Regression for Master TV logcat bug #3: a decode that times out is abandoned, the next
     * request gets a fresh extractor, and the late worker frees only its own extractor.
     */
    @Test
    fun `timed out decode is replaced and the late worker releases only its own backend`() = runBlocking {
        val bmp = fakeBitmap()
        val hang = CountDownLatch(1)
        val opens = AtomicInteger(0)
        val releases = CopyOnWriteArrayList<Int>()
        val extracts = CopyOnWriteArrayList<Int>()
        val factory = {
            val id = opens.incrementAndGet()
            object : SeekFrameBackend {
                override val name: String = "Fake$id"
                override fun open(url: String, headers: Map<String, String>): Boolean = true
                override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? {
                    extracts.add(id)
                    if (id == 1) {
                        // Like a native decode: not interruptible.
                        while (hang.count > 0L) runCatching { hang.await() }
                    }
                    return bmp
                }
                override fun release() {
                    releases.add(id)
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = SeekThumbnailController(
            scope = scope,
            primaryBackendFactory = factory,
            fallbackBackendFactory = { throw AssertionError("4K must never open software fallback") },
            idleReleaseMs = 0L,
            openTimeoutMs = 100L,
            frameTimeoutMs = 150L,
            coldDecodeTimeoutMs = 150L
        )
        try {
            val source = SeekThumbnailSource(
                url = "https://cdn.example.com/film-2160p.mkv",
                durationMs = 6_000_000L,
                videoWidth = 3840,
                videoHeight = 2160
            )
            controller.requestPreview(source, positionMs = 600_000L, enabled = true)
            repeat(80) {
                if (!controller.uiState.value.isLoading) return@repeat
                delay(25L)
            }
            assertFalse("Timed out decode must stop the spinner", controller.uiState.value.isLoading)
            assertNull(controller.uiState.value.bitmap)

            controller.requestPreview(source, positionMs = 1_200_000L, enabled = true)
            repeat(80) {
                if (controller.uiState.value.bitmap != null) return@repeat
                delay(25L)
            }
            assertNotNull("One timeout must not disable thumbnails", controller.uiState.value.bitmap)
            assertEquals(2, opens.get())
            assertTrue(releases.isEmpty())

            hang.countDown()
            repeat(80) {
                if (releases.isNotEmpty()) return@repeat
                delay(25L)
            }
            assertEquals(listOf(1), releases.toList())

            // The replacement extractor is still the active one.
            controller.requestPreview(source, positionMs = 1_800_000L, enabled = true)
            repeat(80) {
                if (extracts.size >= 3 && !controller.uiState.value.isLoading) return@repeat
                delay(25L)
            }
            assertEquals(listOf(1, 2, 2), extracts.toList())
            assertEquals(2, opens.get())
        } finally {
            hang.countDown()
            controller.release()
            scope.cancel()
        }
    }

    /**
     * A connection-less extractor stays open while idle (reopening repeats the platform MKV
     * extractor's 20-keyframe walk); one that holds a connection is released.
     */
    @Test
    fun `idle release keeps a connection-less backend and releases one that holds a connection`() = runBlocking {
        for (keepOpen in listOf(true, false)) {
            val bmp = fakeBitmap()
            val releases = AtomicInteger(0)
            val backend = object : SeekFrameBackend {
                override val name: String = "Fake"
                override val releaseWhenIdle: Boolean get() = !keepOpen
                override fun open(url: String, headers: Map<String, String>): Boolean = true
                override fun extractFrame(timeMs: Long, maxWidth: Int, maxHeight: Int): Bitmap? = bmp
                override fun release() {
                    releases.incrementAndGet()
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val controller = SeekThumbnailController(
                scope = scope,
                primaryBackendFactory = { backend },
                fallbackBackendFactory = { throw AssertionError("unused") },
                idleReleaseMs = 60L
            )
            try {
                val source = SeekThumbnailSource(url = "https://cdn.example.com/film.mkv", durationMs = 3_600_000L)
                controller.requestPreview(source, positionMs = 300_000L, enabled = true)
                repeat(80) {
                    if (controller.uiState.value.bitmap != null) return@repeat
                    delay(25L)
                }
                assertNotNull(controller.uiState.value.bitmap)
                controller.clearPreview()
                delay(400L)
                assertEquals(if (keepOpen) 0 else 1, releases.get())
            } finally {
                controller.release()
                scope.cancel()
            }
        }
    }

    /**
     * Regression for Master TV logcat bug #5: RangeHttpMediaDataSource probes via Range GET,
     * pins redirect URL, caches repeated header/cue blocks, and falls back on non-206 servers.
     */
    @Test
    fun `range http media data source reads ranges, pins redirect, caches repeated blocks, and rejects non-206`() {
        val payload = ByteArray(512 * 1024) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val rangeRequests = CopyOnWriteArrayList<String>()

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/redirect") {
                    return MockResponse()
                        .setResponseCode(302)
                        .addHeader("Location", "/cdn/movie.mkv")
                }
                if (path == "/no-range") {
                    return MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(payload, 0, 1024))
                }
                if (path == "/cdn/movie.mkv") {
                    val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(400)
                    rangeRequests.add("$path|$range|${request.getHeader("X-Test-Header")}")
                    val match = Regex("bytes=(\\d+)-(\\d+)").matchEntire(range)
                        ?: return MockResponse().setResponseCode(416)
                    val start = match.groupValues[1].toInt()
                    val end = minOf(match.groupValues[2].toInt(), payload.size - 1)
                    val len = end - start + 1
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Range", "bytes $start-$end/${payload.size}")
                        .addHeader("Accept-Ranges", "bytes")
                        .setBody(Buffer().write(payload, start, len))
                }
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val ds = RangeHttpMediaDataSource(
                initialUrl = server.url("/redirect").toString(),
                headers = mapOf("X-Test-Header" to "ok", "Range" to "bytes=999-1000"),
                blockSize = 128 * 1024,
                maxCacheBytes = 512 * 1024
            )
            assertTrue("Probe should succeed across 302 redirect", ds.probe())
            assertEquals(payload.size.toLong(), ds.size)
            assertEquals(1, rangeRequests.size)
            assertEquals("/cdn/movie.mkv|bytes=0-65535|ok", rangeRequests[0])

            // Head read hits initialChunk with zero extra HTTP requests.
            val headBuf = ByteArray(1024)
            assertEquals(1024, ds.readAt(512L, headBuf, 0, headBuf.size))
            assertArrayEquals(payload.copyOfRange(512, 1536), headBuf)
            assertEquals(1, rangeRequests.size)

            // Read in block 2 (256 KB..384 KB) issues one 128 KB Range GET directly to pinned URL.
            val cueBuf = ByteArray(4096)
            assertEquals(4096, ds.readAt(262_144L + 100L, cueBuf, 0, cueBuf.size))
            assertArrayEquals(payload.copyOfRange(262_144 + 100, 262_144 + 100 + 4096), cueBuf)
            assertEquals(2, rangeRequests.size)
            assertEquals("/cdn/movie.mkv|bytes=262144-393215|ok", rangeRequests[1])

            // Repeated read in block 2 hits LRU cache with zero additional HTTP requests.
            val cueBuf2 = ByteArray(2048)
            assertEquals(2048, ds.readAt(262_144L + 8192L, cueBuf2, 0, cueBuf2.size))
            assertArrayEquals(payload.copyOfRange(262_144 + 8192, 262_144 + 8192 + 2048), cueBuf2)
            assertEquals(2, rangeRequests.size)

            // Straddling read across block 2 -> block 3 fetches block 3 once and stitches cleanly.
            val straddleStart = 393_216L - 64L
            val straddleBuf = ByteArray(128)
            assertEquals(128, ds.readAt(straddleStart, straddleBuf, 0, straddleBuf.size))
            assertArrayEquals(
                payload.copyOfRange(straddleStart.toInt(), straddleStart.toInt() + 128),
                straddleBuf
            )
            assertEquals(3, rangeRequests.size)
            assertEquals(-1, ds.readAt(payload.size.toLong(), straddleBuf, 0, 16))
            ds.close()

            // Sequential reads (one large keyframe) grow the request: 1, 2, then 4 blocks.
            rangeRequests.clear()
            val seq = RangeHttpMediaDataSource(
                initialUrl = server.url("/cdn/movie.mkv").toString(),
                blockSize = 16 * 1024,
                maxCacheBytes = 512 * 1024
            )
            assertTrue(seq.probe())
            val frameStart = 160 * 1024
            val frameBuf = ByteArray(112 * 1024)
            var read = 0
            while (read < frameBuf.size) {
                val n = seq.readAt((frameStart + read).toLong(), frameBuf, read, frameBuf.size - read)
                assertTrue(n > 0)
                read += n
            }
            assertArrayEquals(payload.copyOfRange(frameStart, frameStart + frameBuf.size), frameBuf)
            assertEquals(
                listOf("bytes=0-65535", "bytes=163840-180223", "bytes=180224-212991", "bytes=212992-278527"),
                rangeRequests.map { it.split('|')[1] }
            )
            seq.close()

            // Non-206 server must return false from probe() so caller falls back cleanly.
            val noRangeDs = RangeHttpMediaDataSource(server.url("/no-range").toString())
            assertFalse(noRangeDs.probe())
            noRangeDs.close()
        } finally {
            server.shutdown()
        }
    }
}
