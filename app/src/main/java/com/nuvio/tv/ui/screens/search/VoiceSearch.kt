package com.nuvio.tv.ui.screens.search

import android.speech.SpeechRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class VoiceCue { STARTING, SPEAK, RETRYING, REPEAT, PROCESSING }

// Main thread only. Each listener belongs to exactly one recognizer, even on a fast restart.
internal class VoiceSearch(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val allowed: () -> Boolean,
    private val listen: (Attempt) -> (() -> Unit),
    private val cue: (VoiceCue?) -> Unit,
    private val level: (Float) -> Unit,
    private val submit: (String) -> Unit,
    private val failure: (Int) -> Unit,
    private val log: (String) -> Unit
) {
    private var current: Attempt? = null
    private var retryJob: Job? = null

    fun toggle() {
        if (current != null || retryJob != null) cancel() else start(false)
    }

    fun cancel() {
        retryJob?.cancel()
        retryJob = null
        current?.finish("cancel")
        cue(null)
        level(0f)
    }

    private fun start(repeat: Boolean) {
        if (!allowed()) return cancel()
        val attempt = Attempt(repeat)
        current = attempt
        cue(if (repeat) VoiceCue.RETRYING else VoiceCue.STARTING)
        attempt.begin()
    }

    inner class Attempt(private val repeat: Boolean) {
        private val started = now()
        private val elapsed get() = now() - started
        private var close: (() -> Unit)? = null
        private var timer: Job? = null
        private var promptJob: Job? = null
        private var readyReported = false
        private var endedAt: Long? = null
        private var prompted = false

        private fun record(event: String) =
            log("attempt=${if (repeat) 2 else 1} elapsedMs=$elapsed event=$event")

        private fun active(): Boolean {
            if (current !== this) return false
            if (allowed()) return true
            cancel()
            return false
        }

        fun begin() {
            record("start")
            val release = try {
                listen(this)
            } catch (_: RuntimeException) {
                if (current === this) {
                    finish("unavailable")
                    failure(UNAVAILABLE)
                }
                return
            }
            if (current !== this) return release()
            close = release
            schedulePrompt(1100L) // Some services omit ready.
            timer = scope.launch {
                delay(45_000) // Last resort for a hung service.
                error(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
            }
        }

        private fun schedulePrompt(at: Long) {
            promptJob?.cancel()
            promptJob = scope.launch {
                delay(at - elapsed)
                if (active() && endedAt == null) {
                    prompted = true
                    record("cue")
                    cue(if (repeat) VoiceCue.REPEAT else VoiceCue.SPEAK)
                }
            }
        }

        fun ready() {
            if (!active() || readyReported || endedAt != null) return
            readyReported = true
            record("ready")
            // Remote audio lagged mic open by up to 400 ms. Only delay the UI cue.
            if (!prompted) schedulePrompt(maxOf(700L, elapsed + 450L))
        }

        fun end() {
            if (!active() || endedAt != null) return
            endedAt = elapsed
            promptJob?.cancel()
            record("end")
            level(0f)
            cue(VoiceCue.PROCESSING)
        }

        fun rms(value: Float) {
            if (endedAt == null && prompted && active()) level(((value + 2f) / 12f).coerceIn(0f, 1f))
        }

        fun result(text: String?) {
            if (!active()) return
            val query = text.orEmpty().replace("\u200E", "").replace("\u200F", "").trim()
            if (query.isEmpty()) return error(SpeechRecognizer.ERROR_NO_MATCH, "empty")
            finish("success")
            submit(query)
        }

        fun error(code: Int, outcome: String = "error-$code") {
            if (!active()) return
            // Allow the 2.2 s request plus service/remote startup. Processing after
            // end-of-speech isn't time the user had to speak.
            val retry = !repeat && elapsed <= RETRY_WINDOW_MS && (endedAt ?: elapsed) < 3200L &&
                (code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
            finish(outcome)
            if (retry) {
                cue(VoiceCue.RETRYING)
                retryJob = scope.launch {
                    delay(250) // Let the service release the old mic session.
                    retryJob = null
                    if (elapsed <= RETRY_WINDOW_MS) start(true) else cancel()
                }
            } else failure(code)
        }

        fun finish(event: String) {
            current = null
            timer?.cancel()
            promptJob?.cancel()
            record(event)
            level(0f)
            cue(null)
            close?.invoke()
            close = null
        }
    }

    companion object {
        private const val RETRY_WINDOW_MS = 5000L
        const val UNAVAILABLE = -1
    }
}
