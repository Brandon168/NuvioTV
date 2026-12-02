package com.nuvio.tv.ui.screens.player

import android.app.Activity
import android.os.SystemClock
import android.util.Log
import com.nuvio.tv.core.player.FrameRateUtils
import com.nuvio.tv.core.player.PlayerSessionTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Starts the display mode switch at the press when the focus preload already probed the frame
 * rate, so the TV's resync overlaps navigation instead of the player's start. The player's own
 * AFR preflight then finds the display at the right mode (or joins the switch in flight).
 */
internal object EarlyAfrSwitch {
    /** The player screen restores the original mode when it closes; a press that never opens one restores here. */
    private const val PLAYER_OPEN_TIMEOUT_MS = 15_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun onPress(
        activity: Activity,
        detection: FrameRateUtils.FrameRateDetection,
        resolutionMatchingEnabled: Boolean
    ) {
        scope.launch {
            val targetFrameRate = FrameRateUtils.refineFrameRateForDisplay(
                activity = activity,
                detectedFps = detection.snapped,
                prefer23976Near24 = detection.raw in 23.95f..23.999f
            )
            Log.i("StartupTrace", "early_afr_switch fps=$targetFrameRate at=${SystemClock.elapsedRealtime()}")
            FrameRateUtils.matchFrameRateAndWait(
                activity = activity,
                frameRate = targetFrameRate,
                videoWidth = detection.videoWidth,
                videoHeight = detection.videoHeight,
                resolutionMatchingEnabled = resolutionMatchingEnabled
            )
        }
        scope.launch {
            val opened = withTimeoutOrNull(PLAYER_OPEN_TIMEOUT_MS) {
                PlayerSessionTracker.isSessionOpen.first { it }
            }
            if (opened == null) {
                Log.i("StartupTrace", "early_afr_switch restored: no player opened")
                FrameRateUtils.restoreOriginalDisplayMode(activity)
            }
        }
    }
}
