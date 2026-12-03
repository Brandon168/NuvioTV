package com.nuvio.tv.ui.screens.player

/**
 * How long a player read may wait for the preload it claimed before opening the stream itself.
 *
 * A preload that is still in flight has already paid the stream's resolve: the add-on link's
 * redirect chain (AIOStreams -> MediaFusion -> api.torbox.app -> CDN) plus the first byte, which is
 * the slowest part of a cold open (2.5-4.5 s on the playroom Chromecast, 2026-12-03). Cutting over
 * to a direct open at a fixed 3 s throws that away and pays the chain again on the extractor's
 * thread, which is the 7-9 s press-to-first-frame case in the v6 matrix (a read that started its own
 * open at the press, 5.5 s, in the rounds whose preload missed the 3 s window).
 *
 * So a preload inside its own budget is waited out, with the remaining time capped by
 * [MAX_WAIT_MS]; a preload with nothing held and nothing in flight (failed, released, or past its
 * budget) gets the old fixed [BASE_WAIT_MS], because nothing is coming and the direct open must
 * start. Measured, not guessed: the resolve is only "moved earlier" for free - it is never free at
 * press time.
 */
internal object PreloadClaimPolicy {
    /** The fixed budget the player had before: a preload that is ready, or one that is not coming. */
    const val BASE_WAIT_MS = 3_000L

    /** The most a read waits for a preload that is still working, counted from the preload's start. */
    const val MAX_WAIT_MS = 8_000L

    /**
     * The wait, in ms, for one player read at [inFlightMs] after the preload started: the rest of
     * the preload's budget when it is still working, the old fixed budget when it is not.
     */
    fun waitMs(readyNow: Boolean, released: Boolean, inFlightMs: Long): Long = when {
        // Held already (or given up): the latch is down, so this returns at once either way.
        readyNow || released -> BASE_WAIT_MS
        // Never started, or already past its budget: the direct open must start now.
        inFlightMs <= 0L || inFlightMs >= MAX_WAIT_MS -> BASE_WAIT_MS
        else -> (MAX_WAIT_MS - inFlightMs).coerceIn(BASE_WAIT_MS, MAX_WAIT_MS)
    }
}
