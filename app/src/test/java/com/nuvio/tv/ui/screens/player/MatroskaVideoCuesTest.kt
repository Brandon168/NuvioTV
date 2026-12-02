package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class MatroskaVideoCuesTest {

    private fun element(id: Long, content: ByteArray, sizeWidth: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        val idBytes = generateSequence(id) { it ushr 8 }.takeWhile { it != 0L }.map { (it and 0xFFL).toInt() }
            .toList().reversed()
        idBytes.forEach { out.write(it) }
        val width = if (sizeWidth > 0) sizeWidth else (1..8).first { content.size.toLong() < (1L shl (7 * it)) - 1 }
        for (i in 0 until width) {
            var b = ((content.size.toLong() ushr (8 * (width - 1 - i))) and 0xFF).toInt()
            if (i == 0) b = b or (0x80 ushr (width - 1))
            out.write(b)
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun uint(id: Long, value: Long): ByteArray {
        val bytes = generateSequence(value) { it ushr 8 }.takeWhile { it != 0L }.map { (it and 0xFFL).toByte() }
            .toList().reversed().toByteArray().let { if (it.isEmpty()) byteArrayOf(0) else it }
        return element(id, bytes)
    }

    private fun concat(vararg parts: ByteArray): ByteArray = parts.fold(ByteArray(0)) { a, b -> a + b }

    private fun position(track: Long, cluster: Long) =
        element(0xB7, concat(uint(0xF7, track), uint(0xF1, cluster)))

    private fun point(time: Long, vararg positions: ByteArray) =
        element(0xBB, concat(uint(0xB3, time), *positions))

    private val crc = element(0xBF, byteArrayOf(1, 2, 3, 4))

    private fun cues(vararg children: ByteArray) = element(0x1C53BB6B, concat(*children), sizeWidth = 8)

    /** Points as (time, tracks), read back with the same parser the rewrite uses. */
    private fun scanAll(bytes: ByteArray): Pair<Int, LongArray> {
        val scan = MatroskaStartLayout.videoCues(bytes, 0, bytes.size, 1_000_000L, setOf(1L, 2L, 3L, 4L), rewrite = false)!!
        return scan.pointsBefore to scan.keyframesMs
    }

    @Test
    fun `keeps only the video track's points and positions, at the same size`() {
        val original = cues(
            crc,
            point(0, position(1, 100)),
            point(500, position(3, 150)),
            point(1000, position(3, 180), position(1, 200)),
            point(1500, position(4, 250)),
            point(2000, position(1, 300))
        )
        val trailer = byteArrayOf(0x12, 0x34, 0x56)
        val bytes = original + trailer
        val scan = MatroskaStartLayout.videoCues(bytes, 0, bytes.size, 1_000_000L, setOf(1L), rewrite = true)!!

        assertTrue(scan.rewritten)
        assertTrue(scan.complete)
        assertEquals(5, scan.pointsBefore)
        assertEquals(3, scan.pointsAfter)
        assertEquals(original.size.toLong(), scan.bytesBefore)
        assertTrue(scan.bytesAfter < scan.bytesBefore)
        assertArrayEquals(longArrayOf(0, 1000, 2000), scan.keyframesMs)
        // Same position, header width and total length; what follows the Cues is untouched.
        assertEquals(original.size + trailer.size, bytes.size)
        assertArrayEquals(trailer, bytes.copyOfRange(original.size, bytes.size))
        assertArrayEquals(original.copyOfRange(0, 4), bytes.copyOfRange(0, 4))
        assertEquals(0x01, bytes[4].toInt() and 0xFF)

        // The rewritten element holds the video points only, and every one names track 1.
        val (points, times) = scanAll(bytes)
        assertEquals(3, points)
        assertArrayEquals(longArrayOf(0, 1000, 2000), times)
        val again = MatroskaStartLayout.videoCues(bytes, 0, bytes.size, 1_000_000L, setOf(1L), rewrite = true)!!
        assertFalse("a second pass finds nothing to drop", again.rewritten)

        // The mixed point now points at the video cluster.
        assertEquals(200L, MatroskaStartLayout.clusterBefore(bytes, 0, bytes.size, 1_000_000L, 1200))
        assertEquals(300L, MatroskaStartLayout.clusterBefore(bytes, 0, bytes.size, 1_000_000L, 5000))

        // A Void fills the freed bytes right up to the old end of the Cues.
        val newEnd = scan.bytesAfter.toInt()
        assertEquals(0xEC, bytes[newEnd].toInt() and 0xFF)
    }

    @Test
    fun `void fills every gap size from 2 bytes up`() {
        for (padding in 0 until 12) {
            // A trackless CueTrackPositions of [padding] content bytes: the gap is 2 + padding.
            val original = cues(point(0, position(1, 100), element(0xB7, ByteArray(padding))))
            val bytes = original.copyOf()
            val scan = MatroskaStartLayout.videoCues(bytes, 0, bytes.size, 1_000_000L, setOf(1L), rewrite = true)!!
            assertTrue(scan.rewritten)
            val voidAt = scan.bytesAfter.toInt()
            val voidLength = original.size - voidAt
            assertEquals(2 + padding, voidLength)
            // Reparse the Void header: it must end exactly at the old end.
            val first = bytes[voidAt + 1].toInt() and 0xFF
            val width = (0 until 8).first { first and (0x80 shr it) != 0 } + 1
            var size = (first and (0xFF shr width)).toLong()
            for (i in 1 until width) size = (size shl 8) or (bytes[voidAt + 1 + i].toLong() and 0xFF)
            assertEquals("padding $padding", voidLength.toLong(), 1 + width + size)
        }
    }

    @Test
    fun `leaves the cues alone when nothing would go or the toggle is off`() {
        val onlyVideo = cues(point(0, position(1, 100)), point(1000, position(1, 200)))
        val copy = onlyVideo.copyOf()
        val scan = MatroskaStartLayout.videoCues(copy, 0, copy.size, 1_000_000L, setOf(1L), rewrite = true)!!
        assertFalse(scan.rewritten)
        assertArrayEquals(onlyVideo, copy)

        val mixed = cues(point(0, position(1, 100)), point(500, position(2, 150)))
        val mixedCopy = mixed.copyOf()
        val off = MatroskaStartLayout.videoCues(mixedCopy, 0, mixedCopy.size, 1_000_000L, setOf(1L), rewrite = false)!!
        assertFalse(off.rewritten)
        assertArrayEquals(mixed, mixedCopy)
        assertArrayEquals(longArrayOf(0), off.keyframesMs)

        assertNull(MatroskaStartLayout.videoCues(mixed.copyOf(), 0, mixed.size, 1_000_000L, emptySet(), rewrite = true))
    }

    @Test
    fun `incomplete cues are scanned but never rewritten`() {
        val full = cues(point(0, position(1, 100)), point(500, position(2, 150)), point(1000, position(1, 200)))
        val truncated = full.copyOf(full.size - 3)
        val scan = MatroskaStartLayout.videoCues(truncated, 0, truncated.size, 1_000_000L, setOf(1L), rewrite = true)!!
        assertFalse(scan.rewritten)
        assertFalse(scan.complete)
    }

    @Test
    fun `keyframe at or before a position`() {
        val keyframes = longArrayOf(0, 2002, 4004, 6006)
        assertEquals(4004L, MatroskaStartLayout.keyframeAtOrBefore(keyframes, 5000))
        assertEquals(4004L, MatroskaStartLayout.keyframeAtOrBefore(keyframes, 4004))
        assertEquals(6006L, MatroskaStartLayout.keyframeAtOrBefore(keyframes, 99_000))
        assertNull(MatroskaStartLayout.keyframeAtOrBefore(longArrayOf(1000), 500))
    }

    @Test
    fun `cue times round up to whole ms on a finer timestamp scale`() {
        val bytes = cues(point(1_234_567, position(1, 100)))
        val scan = MatroskaStartLayout.videoCues(bytes, 0, bytes.size, 1_000L, setOf(1L), rewrite = false)!!
        assertArrayEquals(longArrayOf(1235), scan.keyframesMs)
    }

    @Test
    fun `toggle values`() {
        assertTrue(StartupExperimentToggles.parse(null))
        assertTrue(StartupExperimentToggles.parse(""))
        assertTrue(StartupExperimentToggles.parse("1\n"))
        assertFalse(StartupExperimentToggles.parse("0"))
        assertFalse(StartupExperimentToggles.parse("0\n"))
    }

    /** Ad hoc: NUVIO_CUES_BIN=/path/cues.bin runs the rewrite on a real file's Cues. */
    @Test
    fun `real cues file`() {
        val path = System.getenv("NUVIO_CUES_BIN") ?: return
        val bytes = File(path).readBytes()
        val before = MatroskaStartLayout.clusterBefore(bytes.copyOf(), 0, bytes.size, 1_000_000L, 139_075)
        val started = System.nanoTime()
        val scan = MatroskaStartLayout.videoCues(bytes, 0, bytes.size, 1_000_000L, setOf(1L), rewrite = true)
        val ms = (System.nanoTime() - started) / 1_000_000
        assertNotNull(scan)
        System.getenv("NUVIO_CUES_OUT")?.let { File(it).writeBytes(bytes) }
        println(
            "real cues: points=${scan!!.pointsBefore}->${scan.pointsAfter} bytes=${scan.bytesBefore}->${scan.bytesAfter} " +
                "ms=$ms keyframes=${scan.keyframesMs.size} keyframe<=139075=" +
                "${MatroskaStartLayout.keyframeAtOrBefore(scan.keyframesMs, 139_075)} " +
                "cluster before=$before after=${MatroskaStartLayout.clusterBefore(bytes, 0, bytes.size, 1_000_000L, 139_075)}"
        )
    }
}
