package com.nuvio.tv.core.diagnostics

import com.nuvio.tv.BuildConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppHealthPayloadTest {
    private val id = "0b6f6c1e-8d3a-4f5e-9a51-2c1d3e4f5a6b"

    @Test
    fun committedBuildHasNoKey() {
        assertEquals("", BuildConfig.APP_HEALTH_KEY)
    }

    @Test
    fun tagLowercasesReplacesAndTruncates() {
        assertEquals("illegalstateexception", AppHealthPayload.sanitizeTag("IllegalStateException"))
        assertEquals("a-b-c.d_e-f", AppHealthPayload.sanitizeTag("A b/c.d_e\$f"))
        assertEquals(40, AppHealthPayload.sanitizeTag("x".repeat(100)).length)
        assertEquals("unknown", AppHealthPayload.sanitizeTag(""))
        assertEquals("unknown", AppHealthPayload.sanitizeTag(null))
        assertEquals("--", AppHealthPayload.sanitizeTag("é!"))
    }

    @Test
    fun buildKeepsAllowedCharsOnly() {
        assertEquals("1.1.1+family.9", AppHealthPayload.sanitizeBuild("1.1.1+family.9"))
        assertEquals("1.0-debug-x", AppHealthPayload.sanitizeBuild("1.0-debug x"))
        assertEquals(40, AppHealthPayload.sanitizeBuild("9".repeat(80)).length)
        assertEquals("unknown", AppHealthPayload.sanitizeBuild(null))
    }

    @Test
    fun eventNames() {
        listOf("uncaught-exception", "native-crash", "anr", "low-memory-kill", "slow-start", "slow-frames")
            .forEach { assertTrue(it, AppHealthPayload.isValidEvent(it)) }
        listOf("", "a", "Anr", "1anr", "slow_start", "x".repeat(42)).forEach {
            assertFalse(it, AppHealthPayload.isValidEvent(it))
        }
    }

    @Test
    fun bodyHasExactlyTheContractKeys() {
        val text = AppHealthPayload.body(
            id, "1.1.1+family.9", "uncaught-exception", 1_764_900_000L,
            mapOf("exc" to "NullPointerException", "where" to "HomeViewModel.load"),
        )!!
        val root = Json.parseToJsonElement(text).jsonObject
        assertEquals(setOf("kind", "id", "app", "payload"), root.keys)
        assertEquals("web", root["kind"]!!.jsonPrimitive.content)
        assertEquals(id, root["id"]!!.jsonPrimitive.content)
        val app = root["app"]!!.jsonObject
        assertEquals(setOf("version", "build"), app.keys)
        assertEquals("tv-android", app["version"]!!.jsonPrimitive.content)
        assertEquals("1.1.1+family.9", app["build"]!!.jsonPrimitive.content)
        assertEquals(setOf("probe"), root["payload"]!!.jsonObject.keys)
        val probe = root["payload"]!!.jsonObject["probe"]!!.jsonObject
        assertEquals(setOf("event", "at", "exc", "where"), probe.keys)
        assertEquals("uncaught-exception", probe["event"]!!.jsonPrimitive.content)
        assertEquals(1_764_900_000L, probe["at"]!!.jsonPrimitive.long)
        assertFalse(probe["at"]!!.jsonPrimitive.isString)
        assertEquals("nullpointerexception", probe["exc"]!!.jsonPrimitive.content)
        assertEquals("homeviewmodel.load", probe["where"]!!.jsonPrimitive.content)
    }

    @Test
    fun numbersStayNumbersAndReservedKeysCannotBeOverwritten() {
        val text = AppHealthPayload.body(
            id, "1", "slow-frames", 5L,
            mapOf("frames" to 1200L, "slow" to 7, "event" to "x", "at" to 9L),
        )!!
        val probe = Json.parseToJsonElement(text).jsonObject["payload"]!!.jsonObject["probe"]!!.jsonObject
        assertEquals(JsonPrimitive(1200L), probe["frames"])
        assertEquals(JsonPrimitive(7L), probe["slow"])
        assertEquals("slow-frames", probe["event"]!!.jsonPrimitive.content)
        assertEquals(5L, probe["at"]!!.jsonPrimitive.long)
    }

    @Test
    fun noFieldsForAnr() {
        val text = AppHealthPayload.body(id, "1", "anr", 1L)!!
        val probe = Json.parseToJsonElement(text).jsonObject["payload"]!!.jsonObject["probe"]!!.jsonObject
        assertEquals(setOf("event", "at"), probe.keys)
    }

    @Test
    fun invalidEventOrOversizeGivesNull() {
        assertNull(AppHealthPayload.body(id, "1", "Bad Event", 1L))
        val many = (1..4000).associate { "f$it" to "y".repeat(40) }
        assertNull(AppHealthPayload.body(id, "1", "slow-frames", 1L, many))
    }

    @Test
    fun excAndWhereTags() {
        assertEquals("illegalargumentexception", AppHealthPayload.excTag(IllegalArgumentException("secret path /x")))
        val stack = arrayOf(
            StackTraceElement("java.util.ArrayList", "get", "ArrayList.java", 1),
            StackTraceElement("com.nuvio.tv.ui.screens.home.HomeViewModel\$load\$1", "invokeSuspend", "H.kt", 2),
            StackTraceElement("com.nuvio.tv.MainActivity", "onCreate", "M.kt", 3),
        )
        assertEquals("homeviewmodel-load-1.invokesuspend", AppHealthPayload.whereTag(stack))
        assertEquals("outside", AppHealthPayload.whereTag(arrayOf(stack[0])))
        val long = StackTraceElement("com.nuvio.tv.${"A".repeat(60)}", "m", null, 1)
        assertEquals(40, AppHealthPayload.whereTag(arrayOf(long)).length)
    }

    @Test
    fun queueKeepsNewestTwenty() {
        var queue = emptyList<String>()
        (1..25).forEach { queue = AppHealthPayload.appendCapped(queue, "r$it") }
        assertEquals(20, queue.size)
        assertEquals("r6", queue.first())
        assertEquals("r25", queue.last())
    }

    @Test
    fun outcomes() {
        assertEquals(AppHealthPayload.Outcome.SENT, AppHealthPayload.outcome(204))
        assertEquals(AppHealthPayload.Outcome.DROP, AppHealthPayload.outcome(400))
        assertEquals(AppHealthPayload.Outcome.DROP, AppHealthPayload.outcome(401))
        assertEquals(AppHealthPayload.Outcome.KEEP, AppHealthPayload.outcome(429))
        assertEquals(AppHealthPayload.Outcome.KEEP, AppHealthPayload.outcome(-1))
        assertEquals(AppHealthPayload.Outcome.KEEP, AppHealthPayload.outcome(503))
    }

    @Test
    fun crashLoopRecordsOncePerHour() {
        val mark = AppHealthPayload.crashMark("npe", "a.b", 1000L)
        assertTrue(AppHealthPayload.shouldRecordCrash(null, "npe", "a.b", 1000L))
        assertFalse(AppHealthPayload.shouldRecordCrash(mark, "npe", "a.b", 1010L))
        assertFalse(AppHealthPayload.shouldRecordCrash(mark, "npe", "a.b", 1000L + 3599))
        assertTrue(AppHealthPayload.shouldRecordCrash(mark, "npe", "a.b", 1000L + 3600))
        assertTrue(AppHealthPayload.shouldRecordCrash(mark, "ise", "a.b", 1010L))
        assertTrue(AppHealthPayload.shouldRecordCrash("garbage", "npe", "a.b", 1010L))
        assertTrue(AppHealthPayload.shouldRecordCrash(mark, "npe", "a.b", 900L))
    }

    @Test
    fun slowFramesOncePerTenMinutesOfForeground() {
        val w = SlowFrameWindow()
        val slow = 60_000_000L
        val fast = 10_000_000L
        repeat(100) { w.onFrame(fast) }
        repeat(3) { w.onFrame(slow) }
        assertNull(w.check(60_000L, backgrounding = false))
        val first = w.check(60_000L, backgrounding = true)!!
        assertEquals(103L, first[0])
        assertEquals(3L, first[1])
        // Within 10 min of foreground after a report: nothing, even when backgrounding again.
        repeat(5) { w.onFrame(slow) }
        assertNull(w.check(120_000L, backgrounding = true))
        // Window full at 10 min after the report: reports what it saw.
        val second = w.check(660_000L, backgrounding = false)!!
        assertEquals(5L, second[0])
        assertEquals(5L, second[1])
        // Fewer than 3 slow frames: a full window closes without a report.
        repeat(2) { w.onFrame(slow) }
        assertNull(w.check(1_260_000L, backgrounding = false))
        assertEquals(0L, w.frames)
    }

    @Test
    fun lowMemoryKillCountsOnlyWhenUserFacing() {
        // foreground 100, foreground service 125, visible 200, perceptible 230
        for (importance in listOf(1, 100, 125, 200, 230)) {
            assertTrue("importance $importance", AppHealthPayload.isUserFacingLowMemoryKill(importance))
        }
        // unknown 0, just past perceptible, service 300, cached 400, gone 1000, nonsense
        for (importance in listOf(0, 231, 300, 400, 1000, -1)) {
            assertFalse("importance $importance", AppHealthPayload.isUserFacingLowMemoryKill(importance))
        }
    }
}
