package com.nuvio.tv.ui.screens.search

import android.speech.SpeechRecognizer.ERROR_NO_MATCH
import android.speech.SpeechRecognizer.ERROR_RECOGNIZER_BUSY
import android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSearchTest {
    private class Rig(val scope: TestScope) {
        val attempts = mutableListOf<VoiceSearch.Attempt>()
        val closed = mutableListOf<VoiceSearch.Attempt>()
        val submissions = mutableListOf<String>()
        val failures = mutableListOf<Int>()
        val logs = mutableListOf<String>()
        var allowed = true
        var cue: VoiceCue? = null
        val voice = VoiceSearch(
            scope, { scope.currentTime }, { allowed },
            listen = { attempt ->
                attempts.add(attempt)
                val release: () -> Unit = { closed.add(attempt) }
                release
            },
            cue = { cue = it }, level = {},
            submit = { submissions.add(it) }, failure = { failures.add(it) },
            log = { logs.add(it) }
        )

        fun tick(ms: Long) {
            scope.advanceTimeBy(ms)
            scope.runCurrent()
        }
    }

    @Test fun remoteStartupAndEarlyFailuresRecoverOnlyOnce() = runTest {
        for (error in listOf(ERROR_NO_MATCH, ERROR_SPEECH_TIMEOUT, null)) with(Rig(this)) {
            voice.toggle()
            val first = attempts.single()
            tick(250)
            first.ready()
            tick(381)
            assertEquals(VoiceCue.STARTING, cue)
            tick(69)
            assertEquals(VoiceCue.SPEAK, cue)
            tick(1400)
            if (error == null) first.result(" \u200E") else first.error(error)
            assertEquals(VoiceCue.RETRYING, cue)
            assertEquals(listOf(first), closed)
            tick(250)
            val second = attempts[1]
            first.result("stale")
            first.error(ERROR_NO_MATCH)
            tick(1100)
            assertEquals(VoiceCue.REPEAT, cue)
            tick(1500)
            second.result(" Up ")
            second.result("duplicate")
            assertEquals(listOf("Up"), submissions)
            assertTrue(logs.none { "Up" in it })
            assertEquals(attempts, closed)
            assertNull(cue)
        }
    }

    @Test fun earlyEndStillRetriesAfterSlowProcessing() = runTest {
        for (empty in listOf(true, false)) with(Rig(this)) {
            voice.toggle()
            val first = attempts.single()
            tick(400)
            first.ready()
            tick(2200)
            first.end()
            tick(1800)
            first.end()
            if (empty) first.result(null) else first.error(ERROR_NO_MATCH)
            tick(250)
            assertEquals(2, attempts.size)
            attempts.last().result("Up")
            assertEquals(listOf("Up"), submissions)
        }
    }

    @Test fun endBeforeCueSuppressesLateReadyAndSubmitsImmediately() = runTest {
        with(Rig(this)) {
            voice.toggle()
            val first = attempts.single()
            tick(400)
            first.end()
            first.ready()
            tick(900)
            first.rms(5f)
            assertEquals(VoiceCue.PROCESSING, cue)
            first.result("It")
            assertEquals(listOf("It"), submissions)
            assertNull(cue)
            voice.toggle()
            attempts.last().result("Up")
            assertEquals(listOf("It", "Up"), submissions)
            tick(1500)
            assertNull(cue)
        }
    }

    @Test fun cancelPauseOrPermissionLossStopsPendingRecovery() = runTest {
        for (cancel in listOf(true, false)) with(Rig(this)) {
            voice.toggle()
            attempts.single().error(ERROR_NO_MATCH)
            if (cancel) voice.cancel() else allowed = false
            tick(5000)
            assertEquals(1, attempts.size)
            assertNull(cue)
            allowed = true
            voice.toggle()
            if (cancel) voice.toggle() else allowed = false
            attempts.last().result("late")
            assertTrue(submissions.isEmpty())
            assertEquals(attempts, closed)
        }
    }

    @Test fun earlyEndThenLateFailureOrWatchdogNeverReopensMic() = runTest {
        for (hung in listOf(true, false)) with(Rig(this)) {
            voice.toggle()
            tick(1200)
            attempts.single().end()
            tick(5000)
            if (!hung) attempts.single().error(ERROR_NO_MATCH)
            tick(45000)
            assertEquals(1, attempts.size)
            assertEquals(attempts, closed)
            assertEquals(1, failures.size)
            assertNull(cue)
        }
    }

    @Test fun silenceBusyHangAndFailedRepeatAreTerminal() = runTest {
        with(Rig(this)) {
            voice.toggle()
            tick(4500)
            attempts.single().error(ERROR_NO_MATCH)
            voice.toggle()
            attempts.last().error(ERROR_RECOGNIZER_BUSY)
            voice.toggle()
            tick(46000)
            voice.toggle()
            attempts.last().error(ERROR_NO_MATCH)
            tick(300)
            attempts.last().result(null)
            tick(50000)
            assertEquals(5, attempts.size)
            assertEquals(attempts, closed)
            assertEquals(listOf(ERROR_NO_MATCH, ERROR_RECOGNIZER_BUSY, ERROR_SPEECH_TIMEOUT, ERROR_NO_MATCH), failures)
            assertNull(cue)
        }
    }
}
