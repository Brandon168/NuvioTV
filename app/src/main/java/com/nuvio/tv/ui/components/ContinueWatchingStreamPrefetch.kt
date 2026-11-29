package com.nuvio.tv.ui.components

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.data.local.BingeGroupCacheDataStore
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PlayerPreference
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.enabledAddons
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.StreamRepository
import com.nuvio.tv.ui.screens.home.ContinueWatchingItem
import com.nuvio.tv.ui.screens.player.StreamStartupPreloader
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/** How long a Continue Watching card must keep focus before its sources are searched. */
private const val CONTINUE_WATCHING_PREFETCH_DWELL_MS = 500L

/** How long a preload outlives its card's focus, so the press that took the focus can still claim it. */
private const val CONTINUE_WATCHING_PRELOAD_GRACE_MS = 5_000L

internal interface ContinueWatchingStreamPrefetcher {
    fun prefetch(item: ContinueWatchingItem)

    /** The card lost focus or left the screen. */
    fun release(item: ContinueWatchingItem)
}

internal val LocalContinueWatchingStreamPrefetcher =
    staticCompositionLocalOf<ContinueWatchingStreamPrefetcher?> { null }

/**
 * Starts the same source search the stream screen runs for a Continue Watching item, so
 * pressing the card finds the search already running or finished in the repository's
 * search sessions instead of starting it after navigation.
 */
@HiltViewModel
@androidx.annotation.OptIn(UnstableApi::class)
internal class ContinueWatchingStreamPrefetchViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val streamRepository: StreamRepository,
    private val addonRepository: AddonRepository,
    private val playerSettingsDataStore: PlayerSettingsDataStore,
    private val bingeGroupCacheDataStore: BingeGroupCacheDataStore
) : ViewModel(), ContinueWatchingStreamPrefetcher {

    private var lastFocusedVideoId: String? = null
    private var pickJob: Job? = null
    private var pendingRelease: Job? = null
    private var pendingReleaseVideoId: String? = null

    override fun prefetch(item: ContinueWatchingItem) {
        val request = item.toPrefetchRequest() ?: return
        lastFocusedVideoId = request.videoId
        pendingRelease?.cancel()
        pendingRelease = null
        // Focus moved to another card: the previous card's preload is not going to be pressed.
        pendingReleaseVideoId?.takeIf { it != request.videoId }?.let(StreamStartupPreloader::release)
        pendingReleaseVideoId = null
        Log.d(TAG, "Prefetching sources for Continue Watching item ${request.videoId}")
        pickJob?.cancel()
        pickJob = viewModelScope.launch {
            runCatching { preloadTopStream(request) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    Log.w(TAG, "Preload skipped for ${request.videoId}: ${error.message}")
                }
        }
    }

    override fun release(item: ContinueWatchingItem) {
        val request = item.toPrefetchRequest() ?: return
        if (request.videoId != lastFocusedVideoId) return
        pendingRelease?.cancel()
        pendingReleaseVideoId = request.videoId
        pendingRelease = viewModelScope.launch {
            delay(CONTINUE_WATCHING_PRELOAD_GRACE_MS)
            if (lastFocusedVideoId == request.videoId) {
                pickJob?.cancel()
                lastFocusedVideoId = null
            }
            StreamStartupPreloader.release(request.videoId)
            pendingReleaseVideoId = null
        }
    }

    /**
     * Runs the stream screen's search for the item (which keeps it in the repository's search
     * sessions for the press), then preloads the stream its auto-play would start.
     */
    private suspend fun preloadTopStream(request: PrefetchRequest) {
        val searchStartedAt = android.os.SystemClock.elapsedRealtime()
        val settings = playerSettingsDataStore.playerSettings.first()
        // Same inputs as StreamScreenViewModel's auto-play pick; anything it would not auto-play
        // in the internal ExoPlayer is only searched, not preloaded.
        val preloadable = settings.streamAutoPlayMode != StreamAutoPlayMode.MANUAL &&
            settings.playerPreference == PlayerPreference.INTERNAL &&
            settings.internalPlayerEngine == InternalPlayerEngine.EXOPLAYER &&
            !settings.streamReuseLastLinkEnabled
        val search = streamRepository.getStreamsFromAllAddons(
            type = request.type,
            videoId = request.videoId,
            season = request.season,
            episode = request.episode
        )
        if (!preloadable) {
            // The search session outlives this collector; the first emission is enough to start it.
            search.first()
            return
        }
        // Auto-play picks once every add-on has answered, so wait for the last emission too.
        var lastSuccess: List<AddonStreams>? = null
        search.collect { result ->
            if (result is NetworkResult.Success) lastSuccess = result.data
        }
        val groups = lastSuccess ?: return
        val installedOrder = addonRepository.getInstalledAddons().first().enabledAddons().map { it.displayName }
        val bingeGroup = if (settings.streamAutoPlayPreferBingeGroupForNextEpisode &&
            settings.streamAutoPlayReuseBingeGroup
        ) {
            request.contentId?.let { bingeGroupCacheDataStore.get(it) }
        } else {
            null
        }
        val streams = StreamAutoPlaySelector.orderAddonStreams(groups, installedOrder).flatMap { it.streams }
        val pick = StreamAutoPlaySelector.selectAutoPlayStream(
            streams = streams,
            mode = settings.streamAutoPlayMode,
            regexPattern = settings.streamAutoPlayRegex,
            source = settings.streamAutoPlaySource,
            installedAddonNames = installedOrder.toSet(),
            selectedAddons = settings.streamAutoPlaySelectedAddons,
            selectedPlugins = settings.streamAutoPlaySelectedPlugins,
            preferredBingeGroup = bingeGroup,
            preferBingeGroupInSelection = bingeGroup != null
        ) ?: return
        val url = pick.getStreamUrl()
        if (url == null || pick.isTorrent() || pick.isExternal() || pick.serverTarget != null ||
            pick.youTubeIdToResolve() != null
        ) {
            return
        }
        if (lastFocusedVideoId != request.videoId) return
        Log.i(
            TAG,
            "Preloading top stream for ${request.videoId} after " +
                "${android.os.SystemClock.elapsedRealtime() - searchStartedAt}ms search, resumeMs=${request.resumePositionMs}"
        )
        StreamStartupPreloader.preload(
            context = context,
            owner = request.videoId,
            url = url,
            headers = pick.behaviorHints?.proxyHeaders?.request,
            resumePositionMs = request.resumePositionMs
        )
    }

    private fun ContinueWatchingItem.toPrefetchRequest(): PrefetchRequest? = when (this) {
        is ContinueWatchingItem.InProgress -> PrefetchRequest(
            progress.contentType,
            progress.videoId,
            progress.season,
            progress.episode,
            progress.contentId,
            progress.position.coerceAtLeast(0L)
        )
        is ContinueWatchingItem.NextUp -> if (info.hasAired) {
            PrefetchRequest(info.contentType, info.videoId, info.season, info.episode, info.contentId, 0L)
        } else {
            null
        }
    }

    private companion object {
        const val TAG = "CwStreamPrefetch"
    }

    private data class PrefetchRequest(
        val type: String,
        val videoId: String,
        val season: Int?,
        val episode: Int?,
        val contentId: String?,
        val resumePositionMs: Long
    )
}

@Composable
internal fun ContinueWatchingStreamPrefetchProvider(content: @Composable () -> Unit) {
    val viewModel: ContinueWatchingStreamPrefetchViewModel = hiltViewModel()
    CompositionLocalProvider(LocalContinueWatchingStreamPrefetcher provides viewModel, content = content)
}

/** Prefetches [item]'s sources once it has stayed focused for the dwell time. */
@Composable
internal fun ContinueWatchingFocusPrefetchEffect(item: ContinueWatchingItem, isFocused: Boolean) {
    val prefetcher = LocalContinueWatchingStreamPrefetcher.current ?: return
    val availability = LocalPlaybackAvailability.current
    val latestAvailability by rememberUpdatedState(availability)
    LaunchedEffect(item, isFocused) {
        if (!isFocused) return@LaunchedEffect
        delay(CONTINUE_WATCHING_PREFETCH_DWELL_MS)
        if (!latestAvailability.canStream(item)) return@LaunchedEffect
        prefetcher.prefetch(item)
        // Runs when focus moves on or the card leaves (a press navigates away, too).
        try {
            awaitCancellation()
        } finally {
            prefetcher.release(item)
        }
    }
}
