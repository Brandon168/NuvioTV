package com.nuvio.tv.ui.screens.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PreviewSeekTimingTest {

    /** The controller's side, reduced to what the timer drives: one pending target and the seeks it commits. */
    private class FakePlayer(scope: TestScope) {
        var position = 60_000L
        var pending: Long? = null
        val seeks = mutableListOf<Long>()
        val batcher = PreviewSeekBatcher(scope) { commit() }

        fun press(deltaMs: Long, repeats: Int = 0) {
            for (repeat in 0..repeats) {
                batcher.onStep(isRepeat = repeat > 0)
                pending = (pending ?: position) + deltaMs
            }
        }

        fun release() = batcher.onKeyUp()

        /** OnCommitPreviewSeek: OK, a hold's key-up and the timer all land here. */
        fun commit() {
            batcher.cancel()
            val target = pending ?: return
            pending = null
            seeks += target
            position = target
        }

        /** Back, OnSeekTo/OnSeekBy, a player rebuild or release. */
        fun cancel() {
            batcher.cancel()
            pending = null
        }
    }

    @Test
    fun `three quick taps batch into one seek after the last tap`() = runTest {
        val p = FakePlayer(this)
        repeat(3) {
            p.press(10_000L)
            p.release()
            advanceTimeBy(300L)
        }
        runCurrent()
        assertTrue(p.seeks.isEmpty())
        assertTrue(p.batcher.isCommitScheduled)
        advanceTimeBy(PreviewSeekBatcher.TAP_COMMIT_DELAY_MS - 300L - 1L)
        runCurrent()
        assertTrue(p.seeks.isEmpty())
        advanceTimeBy(2L)
        runCurrent()
        assertEquals(listOf(90_000L), p.seeks)
        advanceUntilIdle()
        assertEquals(1, p.seeks.size)
    }

    @Test
    fun `a single tap commits after the delay`() = runTest {
        val p = FakePlayer(this)
        p.press(-10_000L)
        p.release()
        advanceUntilIdle()
        assertEquals(listOf(50_000L), p.seeks)
    }

    @Test
    fun `a hold commits as soon as the key is released`() = runTest {
        val p = FakePlayer(this)
        p.press(10_000L, repeats = 5)
        p.release()
        assertEquals(1, p.seeks.size)
        assertFalse(p.batcher.isCommitScheduled)
        advanceUntilIdle()
        assertEquals(1, p.seeks.size)
    }

    @Test
    fun `a tap after a hold waits again, a hold after a tap commits at once`() = runTest {
        val p = FakePlayer(this)
        p.press(10_000L, repeats = 3)
        p.release()
        assertEquals(1, p.seeks.size)
        p.press(10_000L)
        p.release()
        assertEquals(1, p.seeks.size)
        advanceTimeBy(200L)
        p.press(10_000L, repeats = 2)
        p.release()
        assertEquals(2, p.seeks.size)
        advanceUntilIdle()
        assertEquals(2, p.seeks.size)
    }

    @Test
    fun `OK while a tap waits commits now and only once`() = runTest {
        val p = FakePlayer(this)
        p.press(10_000L)
        p.release()
        advanceTimeBy(100L)
        p.commit()
        assertEquals(listOf(70_000L), p.seeks)
        advanceUntilIdle()
        assertEquals(1, p.seeks.size)
    }

    @Test
    fun `Back while a tap waits cancels the seek`() = runTest {
        val p = FakePlayer(this)
        p.press(10_000L)
        p.release()
        advanceTimeBy(100L)
        p.cancel()
        advanceUntilIdle()
        assertTrue(p.seeks.isEmpty())
        assertEquals(60_000L, p.position)
    }

    @Test
    fun `a player release or another seek cancels the timer, no stale seek fires later`() = runTest {
        val p = FakePlayer(this)
        p.press(10_000L)
        p.release()
        p.cancel()
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(p.seeks.isEmpty())
        // A new tap after the cancel works normally.
        p.press(-5_000L)
        p.release()
        advanceUntilIdle()
        assertEquals(listOf(55_000L), p.seeks)
    }

    @Test
    fun `a new press during the wait restarts the timer and continues from the pending position`() = runTest {
        val p = FakePlayer(this)
        p.press(10_000L)
        p.release()
        advanceTimeBy(PreviewSeekBatcher.TAP_COMMIT_DELAY_MS - 50L)
        p.press(10_000L) // key-down only: no commit while the key is down
        advanceTimeBy(5_000L)
        runCurrent()
        assertTrue(p.seeks.isEmpty())
        p.release()
        advanceUntilIdle()
        assertEquals(listOf(80_000L), p.seeks)
    }

    @Test
    fun `hold ends on the first frame`() = runTest {
        val ends = mutableListOf<Boolean>()
        val hold = SeekPreviewHold(this) { ends += it }
        hold.start()
        assertTrue(hold.isActive)
        advanceTimeBy(1_200L)
        hold.onFirstFrame()
        assertEquals(listOf(true), ends)
        assertFalse(hold.isActive)
        advanceUntilIdle()
        assertEquals(listOf(true), ends)
        hold.onFirstFrame() // later frames are ignored
        assertEquals(listOf(true), ends)
    }

    @Test
    fun `hold ends after the cap when no frame comes`() = runTest {
        val ends = mutableListOf<Boolean>()
        val hold = SeekPreviewHold(this) { ends += it }
        hold.start()
        advanceTimeBy(SeekPreviewHold.MAX_HOLD_MS - 1L)
        runCurrent()
        assertTrue(ends.isEmpty())
        advanceTimeBy(2L)
        runCurrent()
        assertEquals(listOf(false), ends)
    }

    @Test
    fun `a cancelled hold never fires and a frame without a hold does nothing`() = runTest {
        val ends = mutableListOf<Boolean>()
        val hold = SeekPreviewHold(this) { ends += it }
        hold.onFirstFrame()
        hold.start()
        hold.cancel()
        advanceUntilIdle()
        hold.onFirstFrame()
        assertTrue(ends.isEmpty())
    }

    @Test
    fun `awaitEnd keeps the seek overlay up until the hold ends`() = runTest {
        val hold = SeekPreviewHold(this) { }
        var overlayHidden = false
        hold.start()
        launch {
            hold.awaitEnd()
            overlayHidden = true
        }
        advanceTimeBy(2_000L)
        runCurrent()
        assertFalse(overlayHidden)
        hold.onFirstFrame()
        runCurrent()
        assertTrue(overlayHidden)
        // No hold running: returns at once.
        var immediate = false
        launch {
            hold.awaitEnd()
            immediate = true
        }
        runCurrent()
        assertTrue(immediate)
    }
}
