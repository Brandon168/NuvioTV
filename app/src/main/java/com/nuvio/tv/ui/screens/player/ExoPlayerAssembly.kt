package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.graphics.RectF
import android.util.Log
import android.view.accessibility.CaptioningManager
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.MappingTrackSelector.MappedTrackInfo
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import com.nuvio.tv.core.player.BitrateAwareLoadControl
import com.nuvio.tv.core.player.DolbyVisionConversionConfig
import com.nuvio.tv.core.player.DolbyVisionExtractorsFactory
import com.nuvio.tv.data.local.AudioOutputChannels
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.ui.screens.settings.MemoryBudget

/*
 * The ExoPlayer build shared by the player screen and WarmPlayerPool, so a player prepared before
 * the press is built exactly like the one the screen would build at the press.
 */

/** Everything that shapes a built ExoPlayer and cannot change once it is prepared. */
internal data class ExoPlayerRecipe(
    val settings: PlayerSettings,
    val isHls: Boolean,
    val parallelOverheadMb: Int,
    val libdoviConversionActive: Boolean,
    val tunnelingActive: Boolean,
    val dvConfig: DolbyVisionConversionConfig,
    val stripDvRpu: Boolean,
    val autoSync: Boolean,
    val convertToDv81Active: Boolean,
    val mapDv7ToHevc: Boolean,
    val bluetoothOutput: Boolean,
    val pcmFallback: Boolean,
    val useLibass: Boolean
) {
    val forcePassthrough: Boolean
        get() = !bluetoothOutput && settings.forceOpticalPassthrough && settings.decoderPriority != 0
    val initialForcePcm: Boolean get() = pcmFallback || bluetoothOutput
    val decoderPriority: Int
        get() = if (pcmFallback || forcePassthrough || bluetoothOutput) {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        } else {
            settings.decoderPriority
        }
    val downmixEnabled: Boolean get() = settings.effectiveDownmixEnabled || bluetoothOutput
    val audioOutputChannels: AudioOutputChannels
        get() = if (bluetoothOutput) AudioOutputChannels.CHANNELS_2_0 else settings.audioOutputChannels

    /** Names of the inputs that differ from [other], for the warm-start miss reason. */
    fun differences(other: ExoPlayerRecipe): List<String> = differingValues(other).map { it.first }

    /** Each differing input with this recipe's value and [other]'s, for the warm-start miss log. */
    fun differenceDetails(other: ExoPlayerRecipe): String =
        differingValues(other).joinToString(" ") { (name, mine, theirs) ->
            // PlayerSettings is too long for one log line; its name says enough.
            if (name == "settings") name else "$name=$mine->$theirs"
        }

    private fun differingValues(other: ExoPlayerRecipe): List<Triple<String, Any?, Any?>> = listOf(
        Triple("settings", settings, other.settings),
        Triple("hls", isHls, other.isHls),
        Triple("parallel", parallelOverheadMb, other.parallelOverheadMb),
        Triple("libdovi", libdoviConversionActive, other.libdoviConversionActive),
        Triple("tunneling", tunnelingActive, other.tunnelingActive),
        Triple("dv_config", dvConfig, other.dvConfig),
        Triple("strip_dv_rpu", stripDvRpu, other.stripDvRpu),
        Triple("autosync", autoSync, other.autoSync),
        Triple("dv81", convertToDv81Active, other.convertToDv81Active),
        Triple("dv7_to_hevc", mapDv7ToHevc, other.mapDv7ToHevc),
        Triple("bluetooth", bluetoothOutput, other.bluetoothOutput),
        Triple("pcm_fallback", pcmFallback, other.pcmFallback),
        Triple("libass", useLibass, other.useLibass)
    ).filter { it.second != it.third }
}

/**
 * What the renderers ask of the screen that owns the player. A warm player is built before that
 * screen exists, so these start neutral and are pointed at the screen when it adopts the player.
 */
internal class ExoPlayerHooks {
    @Volatile var subtitleDelayUs: () -> Long = { 0L }
    @Volatile var audioDelayUs: () -> Long = { 0L }
    @Volatile var shouldStripSdh: () -> Boolean = { false }
    @Volatile var isBuiltInSubtitle: () -> Boolean = { true }
    @Volatile var isSidecarAddonSubtitleActive: () -> Boolean = { false }
    @Volatile var videoBoundsFraction: () -> RectF? = { null }
    @Volatile var playbackSpeed: () -> Float = { 1f }
    @Volatile var onCuesShown: (List<Cue>) -> Unit = {}
    @Volatile var streamMimeType: () -> String? = { null }

    private var audioSink: PlaybackSpeedAwareAudioSink? = null
    private var onAudioSink: (PlaybackSpeedAwareAudioSink) -> Unit = {}
    private var ffmpegRendererReported = false
    private var ffmpegRenderer: FfmpegAudioRenderer? = null
    private var onFfmpegRenderer: (FfmpegAudioRenderer?) -> Unit = {}

    fun audioSinkCreated(sink: PlaybackSpeedAwareAudioSink) {
        audioSink = sink
        onAudioSink(sink)
    }

    fun ffmpegRendererChanged(renderer: FfmpegAudioRenderer?) {
        ffmpegRendererReported = true
        ffmpegRenderer = renderer
        onFfmpegRenderer(renderer)
    }

    /** Points the build callbacks at the owner and replays what the build already reported. */
    fun bindAudioCallbacks(
        onSink: (PlaybackSpeedAwareAudioSink) -> Unit,
        onRenderer: (FfmpegAudioRenderer?) -> Unit
    ) {
        onAudioSink = onSink
        onFfmpegRenderer = onRenderer
        audioSink?.let(onSink)
        if (ffmpegRendererReported) onRenderer(ffmpegRenderer)
    }
}

/** Upgrades HLS and VC-1 video the device under-reports so ExoPlayer still tries to decode it. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class NuvioTrackSelector(
    context: Context,
    private val mimeTypeProvider: () -> String?
) : DefaultTrackSelector(
    context,
    AdaptiveTrackSelection.Factory(
        ADAPTIVE_QUALITY_INCREASE_MIN_DURATION_MS,
        AdaptiveTrackSelection.DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS,
        AdaptiveTrackSelection.DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS,
        AdaptiveTrackSelection.DEFAULT_BANDWIDTH_FRACTION
    )
) {
    override fun selectAllTracks(
        mappedTrackInfo: MappedTrackInfo,
        rendererFormatSupports: Array<out Array<out IntArray>>,
        rendererMixedMimeTypeAdaptationSupports: IntArray,
        params: Parameters
    ): Array<ExoTrackSelection.Definition?> {
        val streamMime = mimeTypeProvider()
        val isHls = streamMime != null && (
            streamMime.equals(MimeTypes.APPLICATION_M3U8, ignoreCase = true) ||
            streamMime.lowercase().contains("mpegurl") ||
            streamMime.lowercase().contains("m3u8")
        )
        Log.d("NuvioTrackSelector", "selectAllTracks run: streamMime=$streamMime, isHls=$isHls")
        if (isHls) {
            for (rendererIndex in 0 until mappedTrackInfo.rendererCount) {
                if (mappedTrackInfo.getRendererType(rendererIndex) == C.TRACK_TYPE_VIDEO) {
                    val trackGroups = mappedTrackInfo.getTrackGroups(rendererIndex)
                    for (groupIndex in 0 until trackGroups.length) {
                        val group = trackGroups[groupIndex]
                        for (trackIndex in 0 until group.length) {
                            val format = group.getFormat(trackIndex)
                            val support = rendererFormatSupports[rendererIndex][groupIndex][trackIndex]
                            val formatSupport = RendererCapabilities.getFormatSupport(support)
                            Log.d("NuvioTrackSelector", "Evaluating track: id=${format.id}, res=${format.width}x${format.height}, mime=${format.sampleMimeType}, codecs=${format.codecs}, support=${formatSupport}")
                            if (formatSupport == C.FORMAT_EXCEEDS_CAPABILITIES) {
                                val mime = format.sampleMimeType
                                val isAvcOrHevc = mime == MimeTypes.VIDEO_H264 || mime == MimeTypes.VIDEO_H265
                                val isAtMost1080p = format.width <= 1920 && format.height <= 1080
                                val codecs = format.codecs?.lowercase() ?: ""
                                val is10Bit = codecs.contains("main10") || codecs.contains("hevc.2") || codecs.contains("hev2")
                                val isHdr = format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084
                                val isStandard8Bit = !is10Bit && !isHdr

                                Log.d("NuvioTrackSelector", "Conditions for id=${format.id}: isAvcOrHevc=$isAvcOrHevc, isAtMost1080p=$isAtMost1080p, isStandard8Bit=$isStandard8Bit")
                                if (isAvcOrHevc && isAtMost1080p && isStandard8Bit) {
                                    Log.i("NuvioTrackSelector", "Upgraded track support to FORMAT_HANDLED for id=${format.id}")
                                    rendererFormatSupports[rendererIndex][groupIndex][trackIndex] =
                                        RendererCapabilities.create(
                                            C.FORMAT_HANDLED,
                                            RendererCapabilities.ADAPTIVE_SEAMLESS,
                                            RendererCapabilities.getTunnelingSupport(support),
                                            RendererCapabilities.getHardwareAccelerationSupport(support),
                                            RendererCapabilities.getDecoderSupport(support)
                                        )
                                }
                            }
                        }
                    }
                }
            }
        }
        var forceVc1VideoSelection = false
        for (rendererIndex in 0 until mappedTrackInfo.rendererCount) {
            if (mappedTrackInfo.getRendererType(rendererIndex) == C.TRACK_TYPE_VIDEO) {
                val trackGroups = mappedTrackInfo.getTrackGroups(rendererIndex)
                for (groupIndex in 0 until trackGroups.length) {
                    val group = trackGroups[groupIndex]
                    for (trackIndex in 0 until group.length) {
                        val format = group.getFormat(trackIndex)
                        val support = rendererFormatSupports[rendererIndex][groupIndex][trackIndex]
                        val formatSupport = RendererCapabilities.getFormatSupport(support)
                        if (Vc1VideoFormatHeuristics.isLikelyVc1(format.sampleMimeType, format.codecs, format.label) &&
                            formatSupport != C.FORMAT_HANDLED &&
                            formatSupport != C.FORMAT_UNSUPPORTED_DRM
                        ) {
                            forceVc1VideoSelection = true
                            Log.i("NuvioTrackSelector", "Upgraded VC-1 track support to FORMAT_HANDLED so ExoPlayer attempts decoding: id=${format.id}")
                            rendererFormatSupports[rendererIndex][groupIndex][trackIndex] =
                                RendererCapabilities.create(
                                    C.FORMAT_HANDLED,
                                    RendererCapabilities.ADAPTIVE_SEAMLESS,
                                    RendererCapabilities.getTunnelingSupport(support),
                                    RendererCapabilities.getHardwareAccelerationSupport(support),
                                    RendererCapabilities.getDecoderSupport(support)
                                )
                        }
                    }
                }
            }
        }
        val selectionParams = if (forceVc1VideoSelection) {
            params.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                .setExceedVideoConstraintsIfNecessary(true)
                .setExceedRendererCapabilitiesIfNecessary(true)
                .setTunnelingEnabled(false)
                .build()
        } else {
            params
        }
        return super.selectAllTracks(
            mappedTrackInfo,
            rendererFormatSupports,
            rendererMixedMimeTypeAdaptationSupports,
            selectionParams
        )
    }
}

/** The player screen's startup track selection parameters. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun DefaultTrackSelector.applyNuvioStartupParameters(
    context: Context?,
    tunnelingActive: Boolean,
    safeAudioMode: Boolean,
    audioDisabled: Boolean,
    forceVc1: Boolean,
    preferredAudioLanguages: List<String>,
    useForcedSubtitles: Boolean
) {
    setParameters(buildUponParameters().setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true))
    if (tunnelingActive && !safeAudioMode) {
        setParameters(buildUponParameters().setTunnelingEnabled(true))
    } else if (safeAudioMode) {
        setParameters(buildUponParameters().setTunnelingEnabled(false).setConstrainAudioChannelCountToDeviceCapabilities(true))
    }
    if (audioDisabled) {
        setParameters(buildUponParameters().setDisabledTrackTypes(setOf(C.TRACK_TYPE_AUDIO)))
    }
    if (forceVc1) {
        setParameters(
            buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                .setExceedVideoConstraintsIfNecessary(true)
                .setExceedRendererCapabilitiesIfNecessary(true)
                .setForceHighestSupportedBitrate(true)
        )
    }

    if (preferredAudioLanguages.isNotEmpty()) {
        setParameters(buildUponParameters().setPreferredAudioLanguages(*preferredAudioLanguages.toTypedArray()))
    }

    val captioningManager = context?.getSystemService(Context.CAPTIONING_SERVICE) as? CaptioningManager
    if (captioningManager != null) {
        if (!captioningManager.isEnabled) {
            setParameters(buildUponParameters().setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT))
        }
        captioningManager.locale?.let { locale ->
            setParameters(buildUponParameters().setPreferredTextLanguage(locale.isO3Language))
        }
    }
    // Forced mode: disable ExoPlayer auto text selection; our logic handles it.
    if (useForcedSubtitles) {
        setParameters(buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true))
    }
    // When forced subtitles are disabled, tell ExoPlayer to ignore
    // SELECTION_FLAG_FORCED so it won't auto-select forced tracks.
    if (!useForcedSubtitles) {
        val currentFlags = parameters.ignoredTextSelectionFlags
        setParameters(
            buildUponParameters().setIgnoredTextSelectionFlags(
                currentFlags or C.SELECTION_FLAG_FORCED
            )
        )
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun buildNuvioBandwidthMeter(context: Context, isHls: Boolean): BandwidthMeter {
    val raw = if (NuvioExoPlayerPerformanceHelper.enabled) {
        NuvioExoPlayerPerformanceHelper.buildBandwidthMeter(context)
    } else {
        DefaultBandwidthMeter.Builder(context)
            .setInitialBitrateEstimate(ADAPTIVE_INITIAL_BITRATE_ESTIMATE_BPS)
            .build()
    }
    return SafeBandwidthMeter(raw, isHls)
}

internal class NuvioLoadControlBuild(
    val loadControl: DefaultLoadControl,
    val bitrateAware: BitrateAwareLoadControl?,
    val effectiveBackBufferMs: Int,
    val configuredBackBufferMs: Int
)

/**
 * Master toggles off => stock Media3 (DefaultLoadControl, single connection, no cache). DV7 to
 * DV8.1 conversion runs libdovi off-heap, outside the heap budget; a large heap buffer on top of
 * that is what pushed the Fire TV into the lowmemorykiller spiral, so for confirmed DV7 on low-RAM
 * the back buffer is dropped and the budget shrinks at first frame.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun buildNuvioLoadControl(
    context: Context,
    playerSettings: PlayerSettings,
    parallelOverheadMb: Int,
    libdoviConversionActive: Boolean,
    host: String
): NuvioLoadControlBuild {
    if (playerSettings.nuvioPerformanceModeEnabled) {
        Log.i(
            PlayerRuntimeController.TAG,
            "BUFFER_GATE: engine=exo-native-perf master=on parallelOverheadMb=$parallelOverheadMb; NuvioExoPlayerPerformanceHelper.buildLoadControl host=$host"
        )
        return NuvioLoadControlBuild(
            loadControl = NuvioExoPlayerPerformanceHelper.buildLoadControl(context, parallelOverheadMb),
            bitrateAware = null,
            effectiveBackBufferMs = NuvioExoPlayerPerformanceHelper.backBufferMs,
            configuredBackBufferMs = 0
        )
    }
    if (!playerSettings.bufferEngineEnabled) {
        // Stock LoadControl: DefaultLoadControl configured with 1.5s back buffer so 1s rewind doesn't clear buffer.
        Log.i(
            PlayerRuntimeController.TAG,
            "BUFFER_GATE: engine=exo-stock master=off; DefaultLoadControl " +
                    "(1.5s back buffer, no VOD cache) host=$host"
        )
        return NuvioLoadControlBuild(
            loadControl = DefaultLoadControl.Builder()
                .setBackBuffer(1_500, /* retainBackBufferFromKeyframe = */ true)
                .build(),
            bitrateAware = null,
            effectiveBackBufferMs = 1_500,
            configuredBackBufferMs = 0
        )
    }
    val bufferSettings = playerSettings.bufferSettings
    // Managed (default) caps the buffer at the device budget; off uses Target Buffer Size.
    // Stay full here even on a DV display; first frame tightens only for confirmed DV7.
    val budgetManaged = playerSettings.bufferBudgetManaged
    val budgetMbEffective = if (budgetManaged) {
        (MemoryBudget.budgetMb - parallelOverheadMb).coerceAtLeast(MemoryBudget.MIN_BUFFER_MB)
    } else {
        (MemoryBudget.effectiveBufferMb(bufferSettings.targetBufferSizeMb) - parallelOverheadMb)
            .coerceAtLeast(MemoryBudget.MIN_BUFFER_MB)
    }
    val budgetBytes = budgetMbEffective.toLong() * 1024L * 1024L
    // Build with the user's back buffer so seek-back works immediately, except on a heap
    // bound device, where the load control would hold it for the whole session.
    val configuredBackBufferMs = bufferSettings.backBufferDurationMs
    val backBufferMsAtBuild = if (libdoviConversionActive && MemoryBudget.isLowRamTier) {
        0
    } else {
        configuredBackBufferMs
    }
    Log.i(
        PlayerRuntimeController.TAG,
        "BUFFER_GATE: engine=exo-custom master=on " +
                "lowRam=${MemoryBudget.isLowRamTier} " +
                "allowLarge=${playerSettings.allowLargeTargetBuffer} " +
                "dv7conv=$libdoviConversionActive " +
                "managed=$budgetManaged " +
                "parallelOverheadMb=$parallelOverheadMb " +
                "backBufferMsAtBuild=$backBufferMsAtBuild (set=$configuredBackBufferMs, lowered to 0 only for real DV7) " +
                "budgetMb=$budgetMbEffective host=$host"
    )
    val allocator = androidx.media3.exoplayer.upstream.DefaultAllocator(
        true,
        C.DEFAULT_BUFFER_SEGMENT_SIZE,
        64,
        playerSettings.nuvioPerformanceModeEnabled
    )
    // Both engines report through the same sampler, so whichever built last owns it.
    NuvioExoPlayerPerformanceHelper.liveAllocator = allocator
    val bitrateAware = BitrateAwareLoadControl(
        minBufferMs = bufferSettings.minBufferMs,
        maxBufferMs = bufferSettings.maxBufferMs,
        bufferForPlaybackMs = bufferSettings.bufferForPlaybackMs,
        bufferForPlaybackAfterRebufferMs = bufferSettings.bufferForPlaybackAfterRebufferMs,
        // Allow buffering past the byte budget until the minimum time threshold is
        // met. Without this, high-bitrate remux files (e.g. 100+ Mbps UHD MKV with
        // multiple audio tracks) exhaust the 500MB byte cap in <5s of content before
        // minBufferMs is satisfied, leaving ExoPlayer stuck in STATE_BUFFERING.
        prioritizeTimeOverSizeThresholds = true,
        backBufferDurationMs = backBufferMsAtBuild,
        retainBackBufferFromKeyframe = true,
        budgetBytes = budgetBytes,
        allocator = allocator
    )
    return NuvioLoadControlBuild(
        loadControl = bitrateAware,
        bitrateAware = bitrateAware,
        effectiveBackBufferMs = backBufferMsAtBuild,
        configuredBackBufferMs = configuredBackBufferMs
    )
}

/** DV conversion, RPU and HDR10+ stripping, and the vendored Matroska extractor. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun buildNuvioExtractorsFactory(recipe: ExoPlayerRecipe): ExtractorsFactory {
    val extractorsFactory = DefaultExtractorsFactory()
        .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
        .setTsExtractorTimestampSearchBytes(1500 * TsExtractor.TS_PACKET_SIZE)
    // Always use DolbyVisionExtractorsFactory: when no DV feature is active it still swaps stock
    // Matroska for the vendored extractor (DTS-HD MA / DTS:X first-sample sniff). MP4/TS
    // extractors are returned untouched when config is inactive.
    return DolbyVisionExtractorsFactory(
        delegate = extractorsFactory,
        config = recipe.dvConfig,
        stripDvRpu = recipe.stripDvRpu,
        stripHdr10PlusSei = recipe.settings.stripHdr10PlusSei
    )
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun buildNuvioRenderersFactory(
    context: Context,
    recipe: ExoPlayerRecipe,
    hooks: ExoPlayerHooks,
    gainAudioProcessor: GainAudioProcessor,
    nightModeAudioProcessor: NightModeAudioProcessor
): DefaultRenderersFactory = SubtitleOffsetRenderersFactory(
    context = context,
    subtitleDelayUsProvider = { hooks.subtitleDelayUs() },
    audioDelayUsProvider = { hooks.audioDelayUs() },
    shouldNormalizeCuePositionProvider = { true },
    shouldStripSdhProvider = { hooks.shouldStripSdh() },
    isBuiltInSubtitleProvider = { hooks.isBuiltInSubtitle() },
    isSidecarAddonSubtitleActiveProvider = { hooks.isSidecarAddonSubtitleActive() },
    videoBoundsFractionProvider = { hooks.videoBoundsFraction() },
    gainAudioProcessor = gainAudioProcessor,
    nightModeAudioProcessor = nightModeAudioProcessor,
    downmixEnabled = recipe.downmixEnabled,
    audioOutputChannels = recipe.audioOutputChannels,
    downmixNormalizationEnabled = !recipe.settings.maintainOriginalAudioOnDownmix,
    downmixLfeLevel = recipe.settings.downmixLfeLevel.level,
    forceOpticalPassthrough = recipe.forcePassthrough,
    bluetoothForcePcm = recipe.bluetoothOutput,
    playbackSpeedProvider = { hooks.playbackSpeed() },
    initialForcePcm = recipe.initialForcePcm,
    preferSoftwareAudioOnly = recipe.bluetoothOutput,
    mapDv7ToHevc = recipe.mapDv7ToHevc,
    onPlaybackSpeedAwareAudioSinkCreated = hooks::audioSinkCreated,
    onFfmpegAudioRendererChanged = hooks::ffmpegRendererChanged,
    onCuesShown = { cues -> hooks.onCuesShown(cues) }
).setExtensionRendererMode(recipe.decoderPriority)
    .setEnableDecoderFallback(true)
    .setMediaCodecSelector(createDolbyVisionFallbackCodecSelector(convertToDv81Active = recipe.convertToDv81Active))
    .applyMapDv7ToHevcIfSupported(recipe.mapDv7ToHevc)

@androidx.annotation.OptIn(UnstableApi::class)
internal fun buildNuvioExoPlayer(
    context: Context,
    headers: Map<String, String>,
    bandwidthMeter: BandwidthMeter,
    trackSelector: DefaultTrackSelector,
    loadControl: LoadControl,
    extractorsFactory: ExtractorsFactory,
    renderersFactory: DefaultRenderersFactory,
    useLibass: Boolean,
    libassRenderScale: Float,
    mediaSourceFactory: PlayerMediaSourceFactory
): ExoPlayer {
    val playerDataSourceFactory = PlayerPlaybackNetworking.createDataSourceFactory(context, headers)
    val builder = ExoPlayer.Builder(context)
        .setBandwidthMeter(bandwidthMeter)
        .setTrackSelector(trackSelector)
        .setMediaSourceFactory(DefaultMediaSourceFactory(playerDataSourceFactory, extractorsFactory))
        .setLoadControl(loadControl)
        .setReleaseTimeoutMs(PLAYER_RELEASE_TIMEOUT_MS)
        .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
    if (!useLibass) {
        mediaSourceFactory.configureSubtitleParsing(
            extractorsFactory = extractorsFactory,
            subtitleParserFactory = null
        )
        return builder.setRenderersFactory(renderersFactory).build()
    }
    com.nuvio.tv.libass.media.AssHandler.setRenderScale(libassRenderScale)
    return builder.buildWithAssSupportCompat(
        context = context,
        playerMediaSourceFactory = mediaSourceFactory,
        dataSourceFactory = playerDataSourceFactory,
        extractorsFactory = extractorsFactory,
        renderersFactory = renderersFactory
    )
}

/** The stream-independent media source settings; parallel connections never apply to torrents. */
internal fun PlayerMediaSourceFactory.applyPlayerSettings(playerSettings: PlayerSettings, isTorrentStream: Boolean) {
    bufferEngineEnabled = playerSettings.bufferEngineEnabled
    bufferBudgetManaged = playerSettings.bufferBudgetManaged
    vodCacheEnabled = playerSettings.vodCacheEnabled
    vodCacheSizeMode = playerSettings.vodCacheSizeMode
    vodCacheSizeMb = playerSettings.vodCacheSizeMb
    nativeEngineEnabled = playerSettings.nuvioPerformanceModeEnabled

    nuvioPerformanceModeEnabled = playerSettings.nuvioPerformanceModeEnabled
    if (playerSettings.parallelNetworkEnabled && !isTorrentStream) {
        useParallelConnections = playerSettings.useParallelConnections
        parallelConnectionCount = playerSettings.parallelConnectionCount
        parallelChunkSizeKb = playerSettings.parallelChunkSizeKb
    } else {
        // Reset each playback so the factory doesn't keep last stream's state.
        useParallelConnections = false
    }
}

/**
 * Holds a warm player's buffering to a short start while nobody watches it, so a focused card
 * does not pull the whole buffer budget; [open] hands control back to the real load control.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class WarmStartLoadControl(
    val delegate: DefaultLoadControl,
    private val warmBufferUs: Long
) : LoadControl {
    @Volatile private var open = false

    fun open() {
        open = true
    }

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        delegate.shouldContinueLoading(parameters) &&
            (open || parameters.bufferedDurationUs < warmBufferUs || !delegate.shouldStartPlayback(parameters))

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean =
        delegate.shouldStartPlayback(parameters)

    override fun onPrepared(playerId: PlayerId) = delegate.onPrepared(playerId)

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>
    ) = delegate.onTracksSelected(parameters, trackGroups, trackSelections)

    override fun onStopped(playerId: PlayerId) = delegate.onStopped(playerId)

    override fun onReleased(playerId: PlayerId) = delegate.onReleased(playerId)

    override fun getAllocator(): Allocator = delegate.allocator

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = delegate.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean =
        delegate.retainBackBufferFromKeyframe(playerId)

    override fun shouldContinuePreloading(
        timeline: androidx.media3.common.Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long
    ): Boolean = delegate.shouldContinuePreloading(timeline, mediaPeriodId, bufferedDurationUs)
}
