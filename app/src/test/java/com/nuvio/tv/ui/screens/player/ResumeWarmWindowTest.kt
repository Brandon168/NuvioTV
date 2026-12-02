package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The window a resume warm holds, which is what makes prepare's first read after the seek come from
 * the preload instead of the network (prep_miss in the StartupTrace).
 *
 * A resume starts at one of two cue clusters: the one of the keyframe it snaps to (`debug.nuvio.ksync`)
 * or the one of the saved position itself. family.17's warm run held [cluster start + 2 MB] at the
 * cluster of the position the preload was warmed with; when the press starts elsewhere (or the read
 * runs past that window) the read falls through to a network open inside prepare.
 */
class ResumeWarmWindowTest {
    private val clusterBytes = 2 * 1024 * 1024
    private val maxBytes = 8 * 1024 * 1024

    private fun window(snapped: Long?, raw: Long?, merge: Boolean = true) =
        resumeWarmWindow(snapped, raw, merge, clusterBytes, maxBytes)

    @Test
    fun `no cue cluster means no window`() {
        assertNull(window(null, null).start)
        assertNull(window(null, 1_000L).start)
    }

    @Test
    fun `with the prep toggle off the window is the snapped cluster as before`() {
        val snapped = 1_560_372_179L
        val w = window(snapped, snapped + clusterBytes, merge = false)
        assertEquals(snapped, w.start)
        assertEquals(clusterBytes, w.length)
        assertNull(window(null, snapped, merge = false).start)
    }

    @Test
    fun `one start keeps the one-cluster window`() {
        val w = window(1_560_372_179L, 1_560_372_179L)
        assertEquals(1_560_372_179L, w.start)
        assertEquals(clusterBytes, w.length)
    }

    @Test
    fun `a snapped start on another cluster is covered by the merged window`() {
        // The press starts on the snapped keyframe; the raw position's cluster is one cluster later.
        val snapped = 1_560_372_179L
        val raw = snapped + clusterBytes
        val w = window(snapped, raw)
        assertEquals("window starts at the earlier candidate", snapped, w.start)
        assertEquals(
            "window reaches a cluster past the later candidate",
            raw + clusterBytes - snapped,
            w.length.toLong()
        )
        // Either start is inside the held bytes.
        val start = requireNotNull(w.start)
        val end = start + w.length
        assertEquals(true, snapped in start until end)
        assertEquals(true, raw in start until end)
    }

    @Test
    fun `the merged window stops growing at the cap`() {
        val w = window(0L, 100L * 1024 * 1024)
        assertEquals(0L, w.start)
        assertEquals(maxBytes, w.length)
    }

}
