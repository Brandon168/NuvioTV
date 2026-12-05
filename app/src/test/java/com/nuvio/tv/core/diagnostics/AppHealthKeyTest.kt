package com.nuvio.tv.core.diagnostics

import android.app.Application
import io.mockk.confirmVerified
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AppHealthKeyTest {
    private val valid = "0123456789abcdef".repeat(4)

    @Test
    fun sixtyFourLowercaseHexIsStored() {
        assertEquals(AppHealthKey.Action.STORE, AppHealthKey.classify(valid))
    }

    @Test
    fun emptyClears() {
        assertEquals(AppHealthKey.Action.CLEAR, AppHealthKey.classify(""))
    }

    @Test
    fun anythingElseIsRefused() {
        for (bad in listOf(
            null,
            valid.uppercase(),
            valid.dropLast(1),
            valid + "0",
            valid.dropLast(1) + "g",
            " $valid",
            "$valid\n",
            " ",
        )) {
            assertEquals("for ${bad?.length}", AppHealthKey.Action.REFUSE, AppHealthKey.classify(bad))
        }
    }

    @Test
    fun buildKeyWinsThenStoredThenOff() {
        assertEquals("built", AppHealthKey.choose("built", valid))
        assertEquals(valid, AppHealthKey.choose("", valid))
        assertEquals("", AppHealthKey.choose("", null))
        assertEquals("", AppHealthKey.choose("", ""))
        assertEquals("", AppHealthKey.choose("", "not-a-key"))
    }

    @Test
    fun noKeyMeansOff() {
        // With no key, install must not touch the app (no callbacks, no files) or start any thread.
        val app = mockk<Application>()
        AppHealthReporter.install(app, AppHealthKey.choose("", null))
        confirmVerified(app)
        assertFalse(Thread.getAllStackTraces().keys.any { it.name.startsWith("app-health") })
    }
}
