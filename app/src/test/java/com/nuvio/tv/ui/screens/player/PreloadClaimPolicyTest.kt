package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The wait a claimed player read gets before it opens the stream itself. The rule under test: a
 * preload still working keeps its already-paid resolve (waited out, up to its budget); anything
 * else gets the old fixed budget and lets the direct open start.
 */
class PreloadClaimPolicyTest {

    @Test
    fun `a preload that already holds the start is served at once`() {
        // The latch is down, so base is the wait whether the job is still settling or not.
        assertEquals(
            PreloadClaimPolicy.BASE_WAIT_MS,
            PreloadClaimPolicy.waitMs(readyNow = true, released = false, inFlightMs = 1_200L)
        )
    }

    @Test
    fun `a released preload is not waited for`() {
        assertEquals(
            PreloadClaimPolicy.BASE_WAIT_MS,
            PreloadClaimPolicy.waitMs(readyNow = false, released = true, inFlightMs = 2_000L)
        )
    }

    @Test
    fun `a preload that never started is not waited for`() {
        assertEquals(
            PreloadClaimPolicy.BASE_WAIT_MS,
            PreloadClaimPolicy.waitMs(readyNow = false, released = false, inFlightMs = 0L)
        )
    }

    @Test
    fun `an in-flight preload is waited out for the rest of its budget`() {
        // The v6 case that matters: the press lands ~2.3 s into a preload that needs ~5.8 s.
        assertEquals(
            5_700L,
            PreloadClaimPolicy.waitMs(readyNow = false, released = false, inFlightMs = 2_300L)
        )
        assertEquals(
            3_500L,
            PreloadClaimPolicy.waitMs(readyNow = false, released = false, inFlightMs = 4_500L)
        )
    }

    @Test
    fun `the wait never drops below the base budget and never exceeds the maximum`() {
        // 7.5 s in: 0.5 s of budget left, but a read is never given less than the base wait.
        assertEquals(
            PreloadClaimPolicy.BASE_WAIT_MS,
            PreloadClaimPolicy.waitMs(readyNow = false, released = false, inFlightMs = 7_500L)
        )
        // Past the budget the preload is treated as one that is not coming.
        assertEquals(
            PreloadClaimPolicy.BASE_WAIT_MS,
            PreloadClaimPolicy.waitMs(readyNow = false, released = false, inFlightMs = 9_000L)
        )
        assertEquals(
            PreloadClaimPolicy.MAX_WAIT_MS - 1L,
            PreloadClaimPolicy.waitMs(readyNow = false, released = false, inFlightMs = 1L)
        )
    }
}
