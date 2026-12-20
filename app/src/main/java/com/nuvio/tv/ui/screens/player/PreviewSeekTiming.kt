package com.nuvio.tv.ui.screens.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Batches left/right taps into one seek, like Kodi's seek delay.
 *
 * A tap (key-up with no key repeat seen in that press) waits [tapCommitDelayMs] before
 * [commit] runs; another press in that window restarts the wait, so three quick taps make
 * one seek (and one rebuffer on a debrid stream) and the preview has time to decode a frame.
 * A hold (a key repeat seen in this press) still commits as soon as the key is released.
 */
internal class PreviewSeekBatcher(
    private val scope: CoroutineScope,
    private val tapCommitDelayMs: Long = TAP_COMMIT_DELAY_MS,
    private val commit: () -> Unit
) {
    companion object {
        const val TAP_COMMIT_DELAY_MS = 750L
    }

    private var commitJob: Job? = null
    private var heldThisPress = false

    val isCommitScheduled: Boolean get() = commitJob?.isActive == true

    /** A left/right key-down: the first one of a press, or a key repeat of a hold. */
    fun onStep(isRepeat: Boolean) {
        cancelCommitJob()
        heldThisPress = isRepeat
    }

    /** The left/right key-up: a hold commits now, a tap waits for the next tap. */
    fun onKeyUp() {
        cancelCommitJob()
        if (heldThisPress) {
            heldThisPress = false
            commit()
            return
        }
        commitJob = scope.launch {
            delay(tapCommitDelayMs)
            commitJob = null
            commit()
        }
    }

    /** Drops a scheduled commit (a commit, a cancel, a seek elsewhere, a player rebuild). */
    fun cancel() {
        cancelCommitJob()
        heldThisPress = false
    }

    private fun cancelCommitJob() {
        commitJob?.cancel()
        commitJob = null
    }
}

/**
 * Keeps the seek preview card up after a commit until the player shows a frame at the new
 * position ([onFirstFrame]) or [maxHoldMs] passes, so a thumbnail that lands during the
 * seek's rebuffer covers the black screen.
 */
internal class SeekPreviewHold(
    private val scope: CoroutineScope,
    private val maxHoldMs: Long = MAX_HOLD_MS,
    private val onEnd: (byFirstFrame: Boolean) -> Unit
) {
    companion object {
        const val MAX_HOLD_MS = 5_000L
    }

    private var holdJob: Job? = null

    val isActive: Boolean get() = holdJob?.isActive == true

    fun start() {
        holdJob?.cancel()
        holdJob = scope.launch {
            delay(maxHoldMs)
            holdJob = null
            onEnd(false)
        }
    }

    fun onFirstFrame() {
        val job = holdJob ?: return
        holdJob = null
        job.cancel()
        onEnd(true)
    }

    /** Waits until a running hold ends (returns at once when none runs). */
    suspend fun awaitEnd() {
        holdJob?.join()
    }

    /** Stops the hold without [onEnd]: whoever cancels owns the preview from here. */
    fun cancel() {
        holdJob?.cancel()
        holdJob = null
    }
}
