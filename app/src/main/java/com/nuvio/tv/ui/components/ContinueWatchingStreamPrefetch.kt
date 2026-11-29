package com.nuvio.tv.ui.components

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
import com.nuvio.tv.domain.repository.StreamRepository
import com.nuvio.tv.ui.screens.home.ContinueWatchingItem
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/** How long a Continue Watching card must keep focus before its sources are searched. */
private const val CONTINUE_WATCHING_PREFETCH_DWELL_MS = 500L

internal fun interface ContinueWatchingStreamPrefetcher {
    fun prefetch(item: ContinueWatchingItem)
}

internal val LocalContinueWatchingStreamPrefetcher =
    staticCompositionLocalOf<ContinueWatchingStreamPrefetcher?> { null }

/**
 * Starts the same source search the stream screen runs for a Continue Watching item, so
 * pressing the card finds the search already running or finished in the repository's
 * search sessions instead of starting it after navigation.
 */
@HiltViewModel
internal class ContinueWatchingStreamPrefetchViewModel @Inject constructor(
    private val streamRepository: StreamRepository
) : ViewModel(), ContinueWatchingStreamPrefetcher {

    override fun prefetch(item: ContinueWatchingItem) {
        val (type, videoId, season, episode) = when (item) {
            is ContinueWatchingItem.InProgress -> PrefetchRequest(
                item.progress.contentType,
                item.progress.videoId,
                item.progress.season,
                item.progress.episode
            )
            is ContinueWatchingItem.NextUp -> {
                if (!item.info.hasAired) return
                PrefetchRequest(item.info.contentType, item.info.videoId, item.info.season, item.info.episode)
            }
        }
        Log.d(TAG, "Prefetching sources for Continue Watching item $videoId")
        viewModelScope.launch {
            // The search session outlives this collector; the first emission is enough to start it.
            runCatching {
                streamRepository.getStreamsFromAllAddons(
                    type = type,
                    videoId = videoId,
                    season = season,
                    episode = episode
                ).first()
            }
        }
    }

    private companion object {
        const val TAG = "CwStreamPrefetch"
    }

    private data class PrefetchRequest(
        val type: String,
        val videoId: String,
        val season: Int?,
        val episode: Int?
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
        if (latestAvailability.canStream(item)) {
            prefetcher.prefetch(item)
        }
    }
}
