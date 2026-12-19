package com.nuvio.tv.ui.screens.player

import android.util.Log
import androidx.media3.common.Player
import com.nuvio.tv.R
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * Family fork: when the media that answered is a resolver's "stream unavailable" clip and not the
 * title ([detectErrorClip]), the start counts as failed: the next source is tried, or the error is
 * shown when none is left. Checked once per stream, as soon as the player knows the media, before
 * a resume position is applied and before the first frame shows. Returns true when the clip was
 * caught and the caller must not go on starting playback.
 */
internal fun PlayerRuntimeController.maybeFallBackFromErrorClip(player: Player, mediaKnown: Boolean): Boolean {
    val url = currentStreamUrl
    if (errorClipHandledUrl == url) return true
    if (errorClipCheckedUrl == url || hasRenderedFirstFrame) return false
    val duration = player.duration.takeIf { it > 0L } ?: 0L
    // The timeline arrives before the duration for some containers; READY is the last chance.
    if (!mediaKnown && duration <= 0L) return false
    errorClipCheckedUrl = url
    if (!url.startsWith("http", ignoreCase = true) || isServerStream) return false
    if (contentType.equals("cloud", ignoreCase = true) || player.isCurrentMediaItemLive) return false
    if (com.nuvio.tv.core.usenet.UsenetSidecar.isSessionUrl(url)) return false

    val response = StreamStartResponses.forUrl(url)
    val reason = detectErrorClip(
        ErrorClipInput(
            requestUrl = url,
            response = response,
            durationMs = duration,
            expectedRuntimeMs = expectedTitleRuntimeMs(),
            expectedBytes = currentVideoSize ?: 0L
        )
    ) ?: return false

    val clipName = errorClipName(response).takeIf { reason == ErrorClipRules.REASON_ADDON_REDIRECT }
    Log.w(
        PlayerRuntimeController.TAG,
        "Error clip instead of the stream: reason=$reason clip=${clipName ?: "unknown"} durationMs=$duration " +
            "bytes=${response?.totalBytes ?: -1L} addon=$currentAddonName"
    )
    errorClipHandledUrl = url
    player.playWhenReady = false
    player.volume = 0f
    // The clip stays behind the loading screen until the player is released.
    showRecoveryOverlay()
    val message = context.getString(R.string.player_error_source_unavailable_clip) +
        (clipName?.let { " ($it)" } ?: "")
    scope.launch {
        // Not from inside the player's own callback.
        yield()
        if (currentStreamUrl != url) return@launch
        // None of the clip counts as watched, and it must not come back as the link to reuse.
        releasePlayer(flushPlaybackState = false)
        hasRenderedFirstFrame = false
        streamCacheKey?.let { key -> streamLinkCacheDataStore.remove(key) }
        if (tryFallbackToNextSourceAfterError(message)) return@launch
        cancelNextEpisodeAutoPlayOnFatalError()
        _uiState.update {
            it.copy(error = message, isBuffering = false, showLoadingOverlay = false, showPauseOverlay = false)
        }
    }
    return true
}

/** How long the title runs, from an earlier playback or the provider's metadata; 0 when unknown. */
private fun PlayerRuntimeController.expectedTitleRuntimeMs(): Long {
    pendingResumeProgress?.duration?.takeIf { it > 0L }?.let { return it }
    val id = contentId ?: return 0L
    val meta = metaRepository.getCachedMeta(contentType ?: "movie", id) ?: return 0L
    val episodeMinutes = currentVideoId?.let { videoId -> meta.videos.firstOrNull { it.id == videoId }?.runtime }
    if (episodeMinutes != null && episodeMinutes > 0) return episodeMinutes * 60_000L
    return parseRuntimeMs(meta.runtime)
}
