package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.os.SystemClock
import com.nuvio.tv.core.player.DolbyVisionBaseLayerPolicy
import com.nuvio.tv.core.player.DoviBridge
import com.nuvio.tv.data.local.Dv7HandlingMode

/**
 * The Dolby Vision / HDR decision for one play: the requested mode and, for AUTO, the display and
 * decoder capabilities DolbyVisionBaseLayerPolicy resolved them to.
 */
internal data class DvDecision(
    val requested: Dv7HandlingMode,
    val auto: DolbyVisionBaseLayerPolicy.Result?,
    val takenAtMs: Long
) {
    /** The mode the play runs in, before the per-stream libdovi probe can still fall back to HDR10. */
    val effectiveMode: Dv7HandlingMode
        get() = when (auto?.decision) {
            null -> requested
            DolbyVisionBaseLayerPolicy.Decision.NATIVE_DV7 -> Dv7HandlingMode.OFF
            DolbyVisionBaseLayerPolicy.Decision.CONVERT_TO_DV81 -> Dv7HandlingMode.DV81_LIBDOVI
            else -> Dv7HandlingMode.HDR10_BASE_LAYER
        }
}

/**
 * One DV decision per play, shared by WarmPlayerPool and the player screen.
 *
 * Some TVs report Dolby Vision only in some display modes: the living-room TV reports no DV at its
 * home-screen mode and DV at 23.976p. EarlyAfrSwitch moves the display to the stream's rate at the
 * press, so resolving again in initializePlayer picked another recipe than the warm player's (and
 * than a play without the early switch). The decision is therefore taken once, before the press,
 * and every later read for the same url reuses it.
 */
internal object DvDecisionSnapshot {
    /** Past this a stored decision is not reused (a play from elsewhere, long after the focus). */
    private const val MAX_AGE_MS = 30 * 60_000L

    private var url: String? = null
    private var decision: DvDecision? = null

    /** A fresh decision for [url] (at focus, before any switch), replacing the stored one. */
    @Synchronized
    fun take(
        url: String,
        requested: Dv7HandlingMode,
        nowMs: Long = SystemClock.elapsedRealtime(),
        resolve: () -> DolbyVisionBaseLayerPolicy.Result
    ): DvDecision = resolveDecision(requested, nowMs, resolve).also {
        this.url = url
        decision = it
    }

    /**
     * The stored decision for [url] if it is current, else a new one (stored).
     */
    @Synchronized
    fun forPlay(
        url: String,
        requested: Dv7HandlingMode,
        nowMs: Long = SystemClock.elapsedRealtime(),
        resolve: () -> DolbyVisionBaseLayerPolicy.Result
    ): DvDecision {
        val stored = decision
        if (stored != null && this.url == url && stored.requested == requested &&
            nowMs - stored.takenAtMs in 0..MAX_AGE_MS
        ) {
            return stored
        }
        return take(url, requested, nowMs, resolve)
    }

    /** The device's live read, for the callers above. */
    fun resolver(context: Context): () -> DolbyVisionBaseLayerPolicy.Result =
        { DolbyVisionBaseLayerPolicy.resolve(context = context, bridgeReady = DoviBridge.isLibraryLoaded) }

    @Synchronized
    internal fun clear() {
        url = null
        decision = null
    }

    private fun resolveDecision(
        requested: Dv7HandlingMode,
        nowMs: Long,
        resolve: () -> DolbyVisionBaseLayerPolicy.Result
    ) = DvDecision(
        requested = requested,
        auto = if (requested == Dv7HandlingMode.AUTO) resolve() else null,
        takenAtMs = nowMs
    )
}
