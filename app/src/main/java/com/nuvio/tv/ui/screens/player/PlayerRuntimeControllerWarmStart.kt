package com.nuvio.tv.ui.screens.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.upstream.DefaultAllocator

/** Points the renderers' questions and build callbacks at this player screen. */
internal fun PlayerRuntimeController.bindExoPlayerHooks(hooks: ExoPlayerHooks, recipe: ExoPlayerRecipe) {
    hooks.subtitleDelayUs = { subtitleDelayUs.get() + streamSubtitleDelayUs.get() }
    hooks.audioDelayUs = audioDelayUs::get
    hooks.shouldStripSdh = { currentPlayerSettingsForReport.subtitleStyle.stripSdh }
    hooks.isBuiltInSubtitle = { _uiState.value.selectedAddonSubtitle == null }
    hooks.isSidecarAddonSubtitleActive = { isSidecarAddonSubtitleActive() }
    hooks.videoBoundsFraction = { exoPlayerView?.videoBoundsFraction(videoAspectRatio) }
    hooks.playbackSpeed = { _uiState.value.playbackSpeed }
    hooks.onCuesShown = subtitleCueTracker::update
    hooks.streamMimeType = { currentStreamMimeType }
    hooks.bindAudioCallbacks(
        onSink = { playbackSpeedAwareAudioSink = it },
        onRenderer = { renderer ->
            ffmpegAudioRenderer = renderer
            renderer?.applyDownmixSettings(
                downmixEnabled = recipe.downmixEnabled,
                audioOutputChannels = recipe.audioOutputChannels,
                downmixNormalizationEnabled = !recipe.settings.maintainOriginalAudioOnDownmix,
                lfeMixLevel = recipe.settings.downmixLfeLevel.level,
                forceOpticalPassthrough = recipe.forcePassthrough
            )
            applyCenterMixLevel(_uiState.value.centerMixLevelDb)
            updateAudioControlAvailability()
        }
    )
}

internal fun PlayerRuntimeController.applyLoadControlBuild(build: NuvioLoadControlBuild) {
    _loadControl = build.loadControl
    currentBitrateAwareLoadControl = build.bitrateAware
    effectiveBackBufferDurationMs = build.effectiveBackBufferMs
    configuredBackBufferMs = build.configuredBackBufferMs
}

/**
 * Takes over a player WarmPlayerPool prepared for this stream: its parts replace the ones this
 * screen would have built, and the screen's selection parameters (equal ones change nothing) apply.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun PlayerRuntimeController.adoptWarmPlayer(warm: WarmPlayer, recipe: ExoPlayerRecipe) {
    trackSelector?.let { warm.trackSelector.setParameters(it.parameters) }
    trackSelector = warm.trackSelector
    mediaSourceFactory = warm.mediaSourceFactory.apply {
        sharePreload = false
        onStreamRedirected = { requestedUrl, resolvedUrl -> handleStreamRedirect(requestedUrl, resolvedUrl) }
    }
    warm.redirect?.let { (requestedUrl, resolvedUrl) -> handleStreamRedirect(requestedUrl, resolvedUrl) }
    gainAudioProcessor = warm.gainAudioProcessor
    nightModeAudioProcessor = warm.nightModeAudioProcessor
    nightModeAudioProcessor.setMode(recipe.settings.nightMode)
    applyLoadControlBuild(warm.loadControlBuild)
    (warm.loadControlBuild.bitrateAware?.allocator as? DefaultAllocator)?.let {
        NuvioExoPlayerPerformanceHelper.liveAllocator = it
    }
    bindExoPlayerHooks(warm.hooks, recipe)
    _exoPlayer = warm.adopt()
}
