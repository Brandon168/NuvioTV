package com.nuvio.tv.ui.screens.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@UnstableApi
class StreamStartupPreloadTest {

    private class FakeDataSource(
        private val onRead: (ByteArray, Int, Int) -> Int = { _, _, len -> len }
    ) : DataSource {
        var closed = false
            private set

        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long = 0L
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = onRead(buffer, offset, length)
        override fun getUri(): Uri? = null
        override fun close() {
            closed = true
        }
    }

    @Test
    fun `takeLive skips forward outside the monitor so dropLive never blocks`() {
        val preload = StreamStartupPreload("k", "owner", "https://h/a.mkv")
        val inRead = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val source = FakeDataSource { _, _, len ->
            inRead.countDown()
            assertTrue("dropLive should not deadlock on takeLive's read", allowFinish.await(5, TimeUnit.SECONDS))
            len
        }
        preload.setLive(source, position = 100L)

        var taken: DataSource? = null
        val reader = Thread { taken = preload.takeLive(position = 228L) }
        reader.start()

        assertTrue(inRead.await(5, TimeUnit.SECONDS))
        // Runs on another thread while takeLive is blocked in source.read(); must not block.
        preload.dropLive()
        allowFinish.countDown()
        reader.join(5_000)

        assertSame(source, taken)
        assertEquals(false, source.closed)
    }

    @Test
    fun `takeLive closes and returns null on zero-byte read instead of spinning`() {
        val preload = StreamStartupPreload("k", "owner", "https://h/a.mkv")
        val source = FakeDataSource { _, _, _ -> 0 }
        preload.setLive(source, position = 100L)

        assertNull(preload.takeLive(position = 164L))
        assertTrue(source.closed)
    }

    @Test
    fun `setLive closes any replaced source and closes incoming source after release`() {
        val preload = StreamStartupPreload("k", "owner", "https://h/a.mkv")
        val first = FakeDataSource()
        val second = FakeDataSource()
        val third = FakeDataSource()

        preload.setLive(first, position = 10L)
        preload.setLive(second, position = 20L)
        assertTrue(first.closed)
        assertEquals(false, second.closed)
        assertNotNull(preload.takeLive(position = 20L))

        preload.release()
        preload.setLive(third, position = 30L)
        assertTrue(third.closed)
    }
}
