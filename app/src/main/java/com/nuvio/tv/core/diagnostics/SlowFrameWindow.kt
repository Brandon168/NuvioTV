package com.nuvio.tv.core.diagnostics

/**
 * Counts frames and slow frames (over 50 ms) per window of foreground time, and says when to report
 * a slow-frames probe: only when slow >= 3, at most once per 10 minutes of foreground. Not thread-safe;
 * the reporter calls it from its one frame-metrics thread. No allocation per frame.
 */
class SlowFrameWindow(
    private val windowMs: Long = 10 * 60 * 1000L,
    private val slowFrameNs: Long = 50_000_000L,
    private val minSlow: Int = 3,
) {
    var frames = 0L
        private set
    var slow = 0L
        private set
    private var windowStartFgMs = 0L
    private var lastReportFgMs = -windowMs

    fun onFrame(totalDurationNs: Long) {
        frames++
        if (totalDurationNs > slowFrameNs) slow++
    }

    /**
     * [foregroundMs] = foreground time so far this launch. When the window is full, or the app is
     * [backgrounding], returns [frames, slow] to report (and starts a new window) or null.
     */
    fun check(foregroundMs: Long, backgrounding: Boolean): LongArray? {
        val windowFull = foregroundMs - windowStartFgMs >= windowMs
        if (!windowFull && !backgrounding) return null
        val report = slow >= minSlow && foregroundMs - lastReportFgMs >= windowMs
        if (!report && !windowFull) return null
        val result = if (report) longArrayOf(frames, slow) else null
        if (report) lastReportFgMs = foregroundMs
        frames = 0
        slow = 0
        windowStartFgMs = foregroundMs
        return result
    }
}
