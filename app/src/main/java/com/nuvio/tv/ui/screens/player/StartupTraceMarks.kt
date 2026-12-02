package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import android.util.Log

/**
 * Press-relative marks for the code between prepare() and the first frame that has no player
 * controller at hand: the preloaded data source and the Matroska extractor fork (Java, hence the
 * static accessors). Same line shape as the controller's own stages
 * (`StartupTrace: <step> press+Nms <detail>`), so one logcat run says which part of prepare costs
 * the time — a second HTTP request, or the cue and track parsing.
 */
object StartupTraceMarks {
    private const val TAG = "StartupTrace"

    /** The press this launch started from, on the same clock (elapsedRealtime) as [mark]. */
    @Volatile
    @JvmStatic
    var pressElapsedMs: Long = 0L

    @JvmStatic
    @JvmOverloads
    fun mark(step: String, detail: String = "") {
        val press = pressElapsedMs
        val since = if (press > 0L) "press+${SystemClock.elapsedRealtime() - press}ms" else "press+?ms"
        Log.i(TAG, if (detail.isEmpty()) "$step $since" else "$step $since $detail")
    }
}
