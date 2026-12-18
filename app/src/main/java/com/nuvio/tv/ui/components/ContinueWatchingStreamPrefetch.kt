package com.nuvio.tv.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.core.player.TrailerPlayerPool
import com.nuvio.tv.data.local.BingeGroupCacheDataStore
import com.nuvio.tv.data.local.FrameRateMatchingMode
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PlayerPreference
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.enabledAddons
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.StreamRepository
import com.nuvio.tv.ui.screens.home.ContinueWatchingItem
import com.nuvio.tv.ui.screens.player.DvDecisionSnapshot
import com.nuvio.tv.ui.screens.player.EarlyAfrSwitch
import com.nuvio.tv.ui.screens.player.StreamStartupPreloader
import com.nuvio.tv.ui.screens.player.WarmPlayerPool
import com.nuvio.tv.ui.screens.player.streamFilenameFromUrl
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** How long a Continue Watching card must keep focus before its sources are searched. */
private const val CONTINUE_WATCHING_PREFETCH_DWELL_MS = 500L

/**
 * How long a preload outlives the focus that started it, so the press that took the focus (and the
 * detail page's play button after a card or row press) can still claim it.
 */
private const val PRELOAD_GRACE_MS = 10_000L

/** How long the warm player waits for the preload (head and frame-rate probe) before giving up. */
private const val WARM_AFTER_PRELOAD_WAIT_MS = 15_000L

/** What a focused play target would start: the same search and resume point the stream screen uses. */
data class PlaybackPrefetchTarget(
    val type: String,
    val videoId: String,
    val season: Int?,
    val episode: Int?,
    val contentId: String?,
    val resumePositionMs: Long
)

internal interface ContinueWatchingStreamPrefetcher {
    fun prefetch(target: PlaybackPrefetchTarget)

    /** The target lost focus or left the screen. */
    fun release(target: PlaybackPrefetchTarget)

    /** The target was pressed: start what can run ahead of the player screen. */
    fun onPlayPressed(target: PlaybackPrefetchTarget, activity: Activity?)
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
    private val bingeGroupCacheDataStore: BingeGroupCacheDataStore,
    private val trailerPlayerPool: TrailerPlayerPool
) : ViewModel(), ContinueWatchingStreamPrefetcher {

    @Volatile private var lastSettings: PlayerSettings? = null

    init {
        // A trailer needs the decoder and the bandwidth more than a player nobody pressed yet.
        viewModelScope.launch {
            trailerPlayerPool.isTrailerPlaying.collect { playing ->
                if (playing) WarmPlayerPool.release(reason = "trailer")
            }
        }
    }

    private var lastFocusedVideoId: String? = null
    private var pickJob: Job? = null
    private var pendingRelease: Job? = null
    private var pendingReleaseVideoId: String? = null

    override fun prefetch(target: PlaybackPrefetchTarget) {
        val request = target
        lastFocusedVideoId = request.videoId
        pendingRelease?.cancel()
        pendingRelease = null
        // Focus moved to another card: the previous card's preload is not going to be pressed.
        pendingReleaseVideoId?.takeIf { it != request.videoId }?.let { previous ->
            StreamStartupPreloader.release(previous)
            WarmPlayerPool.release(owner = previous, reason = "focus_moved")
        }
        pendingReleaseVideoId = null
        Log.d(TAG, "Prefetching sources for play target ${request.videoId}")
        pickJob?.cancel()
        pickJob = viewModelScope.launch {
            runCatching { preloadTopStream(request) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    Log.w(TAG, "Preload skipped for ${request.videoId}: ${error.message}")
                }
        }
    }

    override fun release(target: PlaybackPrefetchTarget) {
        val request = target
        if (request.videoId != lastFocusedVideoId) return
        pendingRelease?.cancel()
        pendingReleaseVideoId = request.videoId
        pendingRelease = viewModelScope.launch {
            delay(PRELOAD_GRACE_MS)
            if (lastFocusedVideoId == request.videoId) {
                pickJob?.cancel()
                lastFocusedVideoId = null
            }
            StreamStartupPreloader.release(request.videoId)
            WarmPlayerPool.release(owner = request.videoId, reason = "focus_left")
            pendingReleaseVideoId = null
        }
    }

    override fun onPlayPressed(target: PlaybackPrefetchTarget, activity: Activity?) {
        val settings = lastSettings ?: return
        if (activity == null || settings.frameRateMatchingMode == FrameRateMatchingMode.OFF) return
        val preload = StreamStartupPreloader.preloadFor(target.videoId) ?: return
        val detection = preload.frameRate ?: return
        // The DV decision must be read before the switch: some TVs report DV only at some modes.
        DvDecisionSnapshot.forPlay(preload.url, settings.dv7HandlingMode, resolve = DvDecisionSnapshot.resolver(context))
        EarlyAfrSwitch.onPress(activity, detection, settings.resolutionMatchingEnabled)
    }

    /**
     * Runs the stream screen's search for the item (which keeps it in the repository's search
     * sessions for the press), then preloads the stream its auto-play would start.
     */
    private suspend fun preloadTopStream(request: PlaybackPrefetchTarget) {
        val searchStartedAt = android.os.SystemClock.elapsedRealtime()
        val settings = playerSettingsDataStore.playerSettings.first()
        lastSettings = settings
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
        val headers = pick.behaviorHints?.proxyHeaders?.request
        // The player keys its frame-rate cache by the same fallback name, so the probe here is a hit there.
        val filename = pick.behaviorHints?.filename ?: streamFilenameFromUrl(url)
        // The play's DV decision, read now at the home screen's display mode (see DvDecisionSnapshot).
        DvDecisionSnapshot.take(url, settings.dv7HandlingMode, resolve = DvDecisionSnapshot.resolver(context))
        StreamStartupPreloader.preload(
            context = context,
            owner = request.videoId,
            url = url,
            headers = headers,
            resumePositionMs = request.resumePositionMs,
            filename = filename,
            probeFrameRate = settings.frameRateMatchingMode != FrameRateMatchingMode.OFF
        )
        warmPlayer(request, url, headers, filename, settings)
    }

    /** Prepares the player itself once the preload is in, so the press skips build and prepare. */
    private suspend fun warmPlayer(
        request: PlaybackPrefetchTarget,
        url: String,
        headers: Map<String, String>?,
        filename: String?,
        settings: PlayerSettings
    ) {
        val preload = StreamStartupPreloader.preloadFor(request.videoId)
        if (preload == null) {
            WarmPlayerPool.skip("no_preload")
            return
        }
        val waitedAt = android.os.SystemClock.elapsedRealtime()
        val settled = withContext(Dispatchers.IO) { preload.awaitSettled(WARM_AFTER_PRELOAD_WAIT_MS) }
        if (!settled) {
            // Says whether the preload's probe never settled or the preload was released under us.
            WarmPlayerPool.skip(
                "preload_not_settled",
                "after ${android.os.SystemClock.elapsedRealtime() - waitedAt}ms"
            )
            return
        }
        if (lastFocusedVideoId != request.videoId) {
            WarmPlayerPool.skip("focus_moved_before_warm")
            return
        }
        if (trailerPlayerPool.isTrailerPlaying.value) {
            WarmPlayerPool.skip("trailer")
            return
        }
        WarmPlayerPool.warm(
            context = context,
            owner = request.videoId,
            url = url,
            headers = headers,
            resumePositionMs = request.resumePositionMs,
            filename = filename,
            settings = settings
        )
    }

    override fun onCleared() {
        super.onCleared()
        lastFocusedVideoId?.let {
            StreamStartupPreloader.release(it)
            WarmPlayerPool.release(owner = it, reason = "vm_cleared")
        }
        pendingReleaseVideoId?.let {
            StreamStartupPreloader.release(it)
            WarmPlayerPool.release(owner = it, reason = "vm_cleared")
        }
        lastFocusedVideoId = null
        pendingReleaseVideoId = null
    }

    private companion object {
        const val TAG = "CwStreamPrefetch"
    }
}

@Composable
internal fun ContinueWatchingStreamPrefetchProvider(content: @Composable () -> Unit) {
    val viewModel: ContinueWatchingStreamPrefetchViewModel = hiltViewModel()
    CompositionLocalProvider(LocalContinueWatchingStreamPrefetcher provides viewModel, content = content)
}

internal fun ContinueWatchingItem.toPlaybackPrefetchTarget(): PlaybackPrefetchTarget? = when (this) {
    is ContinueWatchingItem.InProgress -> PlaybackPrefetchTarget(
        type = progress.contentType,
        videoId = progress.videoId,
        season = progress.season,
        episode = progress.episode,
        contentId = progress.contentId,
        resumePositionMs = progress.position.coerceAtLeast(0L)
    )
    is ContinueWatchingItem.NextUp -> if (info.hasAired) {
        PlaybackPrefetchTarget(
            type = info.contentType,
            videoId = info.videoId,
            season = info.season,
            episode = info.episode,
            contentId = info.contentId,
            resumePositionMs = 0L
        )
    } else {
        null
    }
}

/** Wraps a play control's click so the press can start work ahead of the player screen. */
@Composable
internal fun rememberPlayPressAction(target: PlaybackPrefetchTarget?, onClick: () -> Unit): () -> Unit {
    val prefetcher = LocalContinueWatchingStreamPrefetcher.current
    val context = LocalContext.current
    val latestOnClick by rememberUpdatedState(onClick)
    return remember(prefetcher, target, context) {
        {
            if (prefetcher != null && target != null) prefetcher.onPlayPressed(target, context.findActivity())
            latestOnClick()
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Prefetches [item]'s sources once it has stayed focused for the dwell time. */
@Composable
internal fun ContinueWatchingFocusPrefetchEffect(item: ContinueWatchingItem, isFocused: Boolean) {
    val availability = LocalPlaybackAvailability.current
    val latestAvailability by rememberUpdatedState(availability)
    PlaybackFocusPrefetchEffect(
        target = item.toPlaybackPrefetchTarget(),
        isFocused = isFocused,
        canStream = { latestAvailability.canStream(item) }
    )
}

/**
 * Prefetches (and preloads) what pressing a focused play control would start, once it has kept
 * focus for the dwell time: Continue Watching cards and the detail page's play button.
 */
@Composable
internal fun PlaybackFocusPrefetchEffect(
    target: PlaybackPrefetchTarget?,
    isFocused: Boolean,
    canStream: () -> Boolean = { true }
) {
    val prefetcher = LocalContinueWatchingStreamPrefetcher.current ?: return
    val latestCanStream by rememberUpdatedState(canStream)
    LaunchedEffect(target, isFocused) {
        if (!isFocused || target == null) return@LaunchedEffect
        delay(CONTINUE_WATCHING_PREFETCH_DWELL_MS)
        if (!latestCanStream()) return@LaunchedEffect
        prefetcher.prefetch(target)
        // Runs when focus moves on or the control leaves (a press navigates away, too).
        try {
            awaitCancellation()
        } finally {
            prefetcher.release(target)
        }
    }
}
