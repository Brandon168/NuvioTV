package com.nuvio.tv.ui.screens.player

import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.core.debrid.DirectDebridPlayableResult
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val SOURCE_FALLBACK_POLL_COUNT = 30
private const val SOURCE_FALLBACK_POLL_INTERVAL_MS = 500L

/**
 * Treats a source that shows no first frame within the configured start-up time as failed, so it
 * falls back to the next matching source. It has an effect only where that fallback applies. It
 * runs for both engines; the mpv startup watchdog keeps its own limits, so whichever fires first
 * starts the fallback.
 */
internal const val SOURCE_HTTP_ERROR_GRACE_MS = 6_000L

internal fun PlayerRuntimeController.scheduleSourceStartupTimeout() {
    sourceStartupTimeoutJob?.cancel()
    val url = currentStreamUrl
    sourceStartupTimeoutJob = scope.launch {
        val timeoutSeconds = streamAutoPlayFallbackStartupTimeoutSeconds
        val timeoutMs = timeoutSeconds * 1_000L
        // Family fork: a source that still answers an HTTP error after the player's first retries
        // does not get the whole timeout.
        val graceMs = minOf(SOURCE_HTTP_ERROR_GRACE_MS, timeoutMs)
        delay(graceMs)
        val refusedStatus = if (hasRenderedFirstFrame) null else StreamStartResponses.refusedStatus(url)
        if (refusedStatus == null) delay(timeoutMs - graceMs)
        if (hasRenderedFirstFrame || currentStreamUrl != url) return@launch
        if (_uiState.value.error != null || isInBackground) return@launch
        // The last source allowed keeps loading, as it would without the fallback.
        if (sourceFallbackAttempts >= streamAutoPlayFallbackMaxSources) return@launch
        val message = context.getString(R.string.player_error_source_startup_timeout, timeoutSeconds)
        if (tryFallbackToNextSourceAfterError(message, slowStart = true)) {
            val reason = if (refusedStatus == null) {
                "showed no first frame in ${timeoutSeconds}s"
            } else {
                "still answers HTTP $refusedStatus (599: unreachable) after ${graceMs / 1000}s"
            }
            Log.w(PlayerRuntimeController.TAG, "Source $reason, falling back")
        }
    }
}

/**
 * Starts the fallback over for a stream that replaced the playing one in place, such as the next
 * episode. Only a stream auto source selection picked falls back, [autoSelection] then holds the
 * sources tried before it, and the count belongs to the episode the sources were tried for.
 */
internal fun PlayerRuntimeController.restartSourceFallback(
    playbackUrl: String,
    autoSelection: SourceFallbackHandoff.TriedSources?
) {
    sourceFallbackJob?.cancel()
    autoSelectedSourceUrl = playbackUrl.takeIf { url ->
        autoSelection != null && url.isNotBlank() && !url.startsWith("torrent://")
    }
    sourceFallbackAttempts = autoSelection?.attempts ?: 0
    sourceFallbackTriedKeys.clear()
    autoSelection?.let { tried -> sourceFallbackTriedKeys += tried.keys }
}

/** Shows [errorMessage] as the playback error unless the next matching source is tried instead. */
internal fun PlayerRuntimeController.showErrorUnlessSourceFallback(errorMessage: String) {
    if (tryFallbackToNextSourceAfterError(errorMessage)) return
    _uiState.update {
        it.copy(
            error = errorMessage,
            isBuffering = false,
            showLoadingOverlay = false,
            showPauseOverlay = false
        )
    }
}

/**
 * When the auto-selected source fails before playback starts, quietly plays the next source that
 * auto source selection would pick, up to the configured number of further sources. It never
 * applies to a source the user picked, and it excludes the engine switch on error.
 *
 * Returns `true` when a fallback was started and the error must not be shown yet.
 */
internal fun PlayerRuntimeController.tryFallbackToNextSourceAfterError(
    errorMessage: String,
    error: androidx.media3.common.PlaybackException? = null,
    /** The source did not fail, it only ran out of time: it stays if it starts before the switch. */
    slowStart: Boolean = false
): Boolean {
    if (sourceFallbackJob?.isActive == true) return true
    // Family fork: a stream the user picked falls back too, to the next one below it in the list.
    if (!sourceFallbackOnFailureActive || autoSwitchInternalPlayerOnErrorEnabled) return false
    if (hasRenderedFirstFrame && !tunneledFirstFrameAssumed) return false
    // Family fork: the same URL gets its own retries first; a blip must not swap the release.
    if (error != null && sameUrlRetryLeft(error)) return false
    val failedUrl = currentStreamUrl
    if (failedUrl.isBlank() || failedUrl.startsWith("torrent://") || isServerStream) return false
    if (contentType.equals("cloud", ignoreCase = true)) return false
    val autoSelected = streamAutoPlayFallbackActive && failedUrl == autoSelectedSourceUrl
    if (sourceFallbackAttempts >= streamAutoPlayFallbackMaxSources) {
        // The last source tried was saved for reuse when it started playing, but it failed.
        streamCacheKey?.let { key -> scope.launch { streamLinkCacheDataStore.remove(key) } }
        return false
    }
    val videoId = currentVideoId ?: contentId ?: return false

    val state = _uiState.value
    val failedAddonName = currentAddonName
    val failedInfoHash = state.currentStreamInfoHash ?: navigationArgs.infoHash
    sourceFallbackTriedKeys += "url:$failedUrl"
    val season = currentSeason
    val episode = currentEpisode
    val failedFilename = currentFilename
    val failedVideoSize = currentVideoSize

    sourceFallbackJob = scope.launch {
        showRecoveryOverlay()
        val tryingMessage = context.getString(R.string.player_trying_another_source)
        setLoadingStatus("source_fallback", tryingMessage, showOverlay = true)
        android.widget.Toast.makeText(context, tryingMessage, android.widget.Toast.LENGTH_SHORT).show()
        // Joins the shared source search, so results the stream screen already found are reused.
        loadSourceStreams(forceRefresh = false)
        val settings = playerSettingsDataStore.playerSettings.first()
        val installedAddonNames = streamAddonsFor(videoId).map { it.displayName }.toSet()

        var polls = 0
        while (sourceFallbackAttempts < streamAutoPlayFallbackMaxSources) {
            val sources = _uiState.value
            val candidates = sources.sourceAllStreams.withoutFailedRelease(
                failedUrl = failedUrl,
                failedInfoHash = failedInfoHash,
                failedFilename = failedFilename,
                failedVideoSize = failedVideoSize
            )
            val next = if (autoSelected) {
                nextSourceFallbackCandidate(
                    streams = candidates,
                    settings = settings,
                    installedAddonNames = installedAddonNames,
                    triedKeys = sourceFallbackTriedKeys,
                    failedAddonName = failedAddonName,
                    failedInfoHash = failedInfoHash
                )
            } else {
                nextStreamBelowPick(
                    streams = sources.sourceAllStreams,
                    candidates = candidates,
                    triedKeys = sourceFallbackTriedKeys,
                    failedUrl = failedUrl,
                    failedAddonName = failedAddonName,
                    failedInfoHash = failedInfoHash
                )
            }
            if (next == null) {
                val searchDone = !sources.isLoadingSourceStreams &&
                    (sources.sourceAllStreams.isNotEmpty() || sources.sourceStreamsError != null)
                if (searchDone || polls >= SOURCE_FALLBACK_POLL_COUNT) break
                delay(SOURCE_FALLBACK_POLL_INTERVAL_MS)
                polls++
                continue
            }
            if (slowStart && hasRenderedFirstFrame && currentStreamUrl == failedUrl && _uiState.value.error == null) {
                Log.i(PlayerRuntimeController.TAG, "Source started while the next one was looked up; staying on it")
                _uiState.update { it.copy(isBuffering = false, showLoadingOverlay = false, loadingMessage = null) }
                return@launch
            }
            sourceFallbackTriedKeys += next.sourceFallbackKey()
            sourceFallbackAttempts++

            val playable = (directDebridResolver.resolveToPlayableStream(next, season, episode)
                as? DirectDebridPlayableResult.Success)?.stream
            val url = playable?.getStreamUrl()
            if (playable == null || url.isNullOrBlank() || url == failedUrl) {
                Log.d(PlayerRuntimeController.TAG, "Fallback source from ${next.addonName} has no playable link, trying the next one")
                continue
            }
            Log.i(
                PlayerRuntimeController.TAG,
                "Source failed to start, falling back to ${playable.name ?: playable.addonName} from ${playable.addonName}"
            )
            switchToSourceStream(playable)
            if (autoSelected) autoSelectedSourceUrl = currentStreamUrl
            sourceFallbackTriedKeys += "url:$currentStreamUrl"
            return@launch
        }

        // The last source that failed may have been saved for reuse.
        streamCacheKey?.let { streamLinkCacheDataStore.remove(it) }
        _uiState.update {
            it.copy(
                error = errorMessage,
                isBuffering = false,
                showLoadingOverlay = false,
                showPauseOverlay = false
            )
        }
    }
    return true
}

/**
 * The best stream auto source selection would pick from [streams], leaving out the sources
 * already tried and other copies of the torrent that failed.
 */
internal fun nextSourceFallbackCandidate(
    streams: List<Stream>,
    settings: PlayerSettings,
    installedAddonNames: Set<String>,
    triedKeys: Set<String>,
    failedAddonName: String?,
    failedInfoHash: String?
): Stream? {
    val untried = streams.filterNot { stream ->
        stream.sourceFallbackKey() in triedKeys ||
            (failedInfoHash != null && stream.addonName == failedAddonName &&
                stream.getEffectiveInfoHash().equals(failedInfoHash, ignoreCase = true))
    }
    return StreamAutoPlaySelector.selectAutoPlayStream(
        streams = untried,
        mode = settings.streamAutoPlayMode,
        regexPattern = settings.streamAutoPlayRegex,
        source = settings.streamAutoPlaySource,
        installedAddonNames = installedAddonNames,
        selectedAddons = settings.streamAutoPlaySelectedAddons,
        selectedPlugins = settings.streamAutoPlaySelectedPlugins
    )
}

/** Identifies a source across fresh, prepared and resolved copies of the same stream. */
internal fun Stream.sourceFallbackKey(): String =
    getEffectiveInfoHash()?.lowercase()?.let { hash -> "torrent:$addonName:$hash:${getEffectiveFileIdx() ?: -1}" }
        ?: getStreamUrl()?.let { url -> "url:$url" }
        ?: "meta:$addonName:${name.orEmpty()}:${description.orEmpty()}"

/**
 * Family fork: [this] without other copies of the release that failed: the same URL, the same
 * torrent from any add-on, or the same file (name and size as the add-ons announce them).
 */
internal fun List<Stream>.withoutFailedRelease(
    failedUrl: String,
    failedInfoHash: String?,
    failedFilename: String?,
    failedVideoSize: Long?
): List<Stream> = filterNot { stream ->
    stream.getStreamUrl() == failedUrl ||
        (!failedInfoHash.isNullOrBlank() && stream.getEffectiveInfoHash().equals(failedInfoHash, ignoreCase = true)) ||
        (!failedFilename.isNullOrBlank() &&
            stream.behaviorHints?.filename.equals(failedFilename, ignoreCase = true) &&
            (failedVideoSize == null || stream.behaviorHints?.videoSize == null ||
                stream.behaviorHints?.videoSize == failedVideoSize))
}

/**
 * Family fork: for a stream the user picked, the next one to try is the first of [candidates]
 * listed below the lowest stream already tried in [streams] (the pick itself at first). A pick the
 * list no longer holds starts from the top.
 */
internal fun nextStreamBelowPick(
    streams: List<Stream>,
    candidates: List<Stream>,
    triedKeys: Set<String>,
    failedUrl: String,
    failedAddonName: String?,
    failedInfoHash: String?
): Stream? {
    val lowestTried = streams.indexOfLast { stream ->
        stream.sourceFallbackKey() in triedKeys ||
            stream.getStreamUrl()?.let { url -> url == failedUrl || "url:$url" in triedKeys } == true ||
            (!failedInfoHash.isNullOrBlank() && stream.addonName == failedAddonName &&
                stream.getEffectiveInfoHash().equals(failedInfoHash, ignoreCase = true))
    }
    val allowed = candidates.toSet()
    return streams.drop(lowestTried + 1).firstOrNull { stream ->
        stream in allowed && stream.sourceFallbackKey() !in triedKeys &&
            stream.getStreamUrl()?.let { url -> "url:$url" in triedKeys } != true
    }
}
