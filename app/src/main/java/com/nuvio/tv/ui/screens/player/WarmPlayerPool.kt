package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.nuvio.tv.core.player.DolbyVisionBaseLayerPolicy
import com.nuvio.tv.core.player.DolbyVisionConversionConfig
import com.nuvio.tv.core.player.DoviBridge
import com.nuvio.tv.core.player.PlayerSessionTracker
import com.nuvio.tv.data.local.Dv7HandlingMode
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.ui.screens.player.autosync.AutoSyncExtractorsFactory
import com.nuvio.tv.ui.screens.player.autosync.AutoSyncPreferences
import com.nuvio.tv.ui.screens.settings.MemoryBudget
import kotlin.math.abs

private const val TAG = "WarmPlayerPool"
private const val STARTUP_TRACE_TAG = "StartupTrace"

/** A player built and prepared for one stream before the press, waiting for the player screen. */
@UnstableApi
internal class WarmPlayer(
    val key: String,
    val owner: String,
    val recipe: ExoPlayerRecipe,
    val player: ExoPlayer,
    val trackSelector: NuvioTrackSelector,
    val mediaSourceFactory: PlayerMediaSourceFactory,
    val gainAudioProcessor: GainAudioProcessor,
    val nightModeAudioProcessor: NightModeAudioProcessor,
    val loadControlBuild: NuvioLoadControlBuild,
    val hooks: ExoPlayerHooks,
    private val gate: WarmStartLoadControl,
    private val startedAtMs: Long
) {
    /** A redirect the warm player followed before the screen could hear about it. */
    @Volatile var redirect: Pair<String, String>? = null
    private val recorder = StartupEventRecorder()
    private val preparedListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != Player.STATE_READY) return
            player.removeListener(this)
            Log.i(
                STARTUP_TRACE_TAG,
                "warm_prepared warm+${SystemClock.elapsedRealtime() - startedAtMs}ms " +
                    "buffered=${player.totalBufferedDuration}ms"
            )
        }
    }

    init {
        player.addListener(preparedListener)
        player.addAnalyticsListener(recorder)
    }

    /** The screen takes over: buffering is no longer capped. */
    fun adopt(): ExoPlayer {
        player.removeListener(preparedListener)
        gate.open()
        return player
    }

    /**
     * The warm player was prepared at the card's resume point; seek only if the screen wants another.
     * [previousSync]: land on the keyframe before [positionMs] (this one seek only).
     */
    fun seekIfMoved(positionMs: Long, previousSync: Boolean) {
        if (abs(player.currentPosition - positionMs) <= RESUME_TOLERANCE_MS) return
        Log.i(TAG, "warm player at ${player.currentPosition}ms, screen resumes at ${positionMs}ms; seeking")
        if (previousSync) {
            // Seek parameters apply when the playback thread handles the seek, so restoring them
            // right after leaves every later seek as it was.
            val previous = player.seekParameters
            player.setSeekParameters(SeekParameters.PREVIOUS_SYNC)
            player.seekTo(positionMs)
            player.setSeekParameters(previous)
        } else {
            player.seekTo(positionMs)
        }
    }

    /** Hands the screen's listeners what the warm player already reported while nobody listened. */
    fun replayStartupEvents(listener: Player.Listener, analyticsListener: AnalyticsListener) {
        player.removeAnalyticsListener(recorder)
        recorder.replay(analyticsListener)
        val videoSize = player.videoSize
        if (videoSize.width > 0 && videoSize.height > 0) listener.onVideoSizeChanged(videoSize)
        val tracks = player.currentTracks
        if (!tracks.isEmpty()) listener.onTracksChanged(tracks)
        if (player.playbackState == Player.STATE_READY) listener.onPlaybackStateChanged(Player.STATE_READY)
    }

    fun release(reason: String) {
        Log.i(TAG, "released warm player for $owner: $reason")
        runCatching { player.releaseAssHandlerCompat() }
        player.release()
    }

    private companion object {
        const val RESUME_TOLERANCE_MS = 1_000L
    }
}

/** Records the startup events the player screen's analytics listener acts on, for replay. */
@UnstableApi
private class StartupEventRecorder : AnalyticsListener {
    private val events = ArrayList<(AnalyticsListener) -> Unit>()

    fun replay(target: AnalyticsListener) {
        events.forEach { it(target) }
        events.clear()
    }

    override fun onVideoDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long
    ) {
        events += { it.onVideoDecoderInitialized(eventTime, decoderName, initializedTimestampMs, initializationDurationMs) }
    }

    override fun onVideoInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: DecoderReuseEvaluation?
    ) {
        events += { it.onVideoInputFormatChanged(eventTime, format, decoderReuseEvaluation) }
    }

    override fun onAudioDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long
    ) {
        events += { it.onAudioDecoderInitialized(eventTime, decoderName, initializedTimestampMs, initializationDurationMs) }
    }

    override fun onAudioInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: DecoderReuseEvaluation?
    ) {
        events += { it.onAudioInputFormatChanged(eventTime, format, decoderReuseEvaluation) }
    }

    override fun onVideoSizeChanged(eventTime: AnalyticsListener.EventTime, videoSize: VideoSize) {
        events += { it.onVideoSizeChanged(eventTime, videoSize) }
    }
}

/**
 * Holds at most one ExoPlayer, built exactly as the player screen would build it and prepared
 * (paused, no surface) for the stream a focused play control would start. The screen adopts it in
 * initializePlayer, skipping the build, prepare and first buffering. Main thread only.
 */
@UnstableApi
internal object WarmPlayerPool {
    private const val IDLE_RELEASE_MS = 60_000L
    /** Enough to reach READY with a decoded first frame, little enough to idle on a home screen. */
    private const val WARM_BUFFER_US = 4_000_000L

    class Take(val player: WarmPlayer?, val missReason: String?)

    private val mainHandler = Handler(Looper.getMainLooper())
    private var current: WarmPlayer? = null
    private val loggedSkips = HashSet<String>()
    private val idleRelease = Runnable { release(reason = "idle") }

    /** Builds and prepares a player for [url] unless one is already warm for it. */
    fun warm(
        context: Context,
        owner: String,
        url: String,
        headers: Map<String, String>?,
        resumePositionMs: Long,
        filename: String?,
        settings: PlayerSettings
    ) {
        if (!StartupExperimentToggles.warm) {
            release(reason = "toggle_off")
            skip("toggle_off (${StartupExperimentToggles.PROP_WARM}=0)")
            return
        }
        val request = PlayerMediaSourceFactory.normalizePlaybackRequest(url, headers)
        val key = WarmPlayerPolicy.key(request.url, request.headers)
        current?.let { existing ->
            if (existing.key == key) {
                scheduleIdleRelease()
                return
            }
            release(reason = "key_change")
        }
        val appContext = context.applicationContext
        val mimeType = PlayerMediaSourceFactory.inferMimeType(url = request.url, filename = filename)
        val skip = WarmPlayerPolicy.skipReason(
            engineIsExoPlayer = settings.internalPlayerEngine == InternalPlayerEngine.EXOPLAYER,
            playerOpen = PlayerSessionTracker.isOpen,
            adaptiveStream = mimeType == MimeTypes.APPLICATION_M3U8 || mimeType == MimeTypes.APPLICATION_MPD,
            httpStream = Uri.parse(request.url).scheme?.lowercase() in setOf("http", "https") &&
                !PlayerMediaSourceFactory.isLoopbackUrl(request.url)
        )
        if (skip != null) {
            skip(skip)
            return
        }
        val startedAt = SystemClock.elapsedRealtime()
        val warmPlayer = runCatching {
            build(appContext, key, owner, url, headers.orEmpty(), resumePositionMs, filename, settings, startedAt)
        }.onFailure { Log.w(TAG, "warm build failed for $owner: ${it.javaClass.simpleName} ${it.message}") }
            .getOrNull() ?: return
        current = warmPlayer
        scheduleIdleRelease()
        Log.i(TAG, "warming $owner resumeMs=$resumePositionMs")
    }

    /** Logs once per reason why a warm start could not happen. */
    fun skip(reason: String, detail: String? = null) {
        if (loggedSkips.add(reason)) {
            Log.i(TAG, if (detail.isNullOrEmpty()) "warm start skipped: $reason" else "warm start skipped: $reason ($detail)")
        }
    }

    /**
     * The player screen's turn: the warm player if it matches this stream and build, else null
     * with the reason. Either way the pool is empty afterwards.
     */
    fun take(
        url: String,
        headers: Map<String, String>,
        recipe: ExoPlayerRecipe,
        blockedReason: String?
    ): Take {
        mainHandler.removeCallbacks(idleRelease)
        val warm = current
        current = null
        // "pool_empty" (nothing was ever warmed for this stream) must not read as "no reason": it is
        // the one miss that says the warm path was never reached, not that it was refused.
        if (warm == null) return Take(null, blockedReason ?: "pool_empty")
        val request = PlayerMediaSourceFactory.normalizePlaybackRequest(url, headers)
        val reason = blockedReason ?: WarmPlayerPolicy.missReason(
            warmKey = warm.key,
            key = WarmPlayerPolicy.key(request.url, request.headers),
            failed = warm.player.playerError != null || warm.player.playbackState == Player.STATE_IDLE,
            recipeDifferences = warm.recipe.differences(recipe)
        )
        if (reason != null) {
            if (reason.startsWith("recipe:")) {
                // warm -> player value of each differing input, e.g. a DV decision taken twice.
                Log.w(TAG, "warm recipe mismatch: ${warm.recipe.differenceDetails(recipe)}")
            }
            warm.release(reason)
            return Take(null, reason)
        }
        // The preload now belongs to the playback, not the focus that started it.
        StreamStartupPreloader.claim(request.url, request.headers)
        return Take(warm, null)
    }

    /** Releases the warm player ([owner] null: whichever it is). */
    fun release(owner: String? = null, reason: String) {
        val warm = current ?: return
        if (owner != null && warm.owner != owner) return
        current = null
        mainHandler.removeCallbacks(idleRelease)
        warm.release(reason)
    }

    private fun scheduleIdleRelease() {
        mainHandler.removeCallbacks(idleRelease)
        mainHandler.postDelayed(idleRelease, IDLE_RELEASE_MS)
    }

    private fun build(
        context: Context,
        key: String,
        owner: String,
        url: String,
        headers: Map<String, String>,
        resumePositionMs: Long,
        filename: String?,
        settings: PlayerSettings,
        startedAt: Long
    ): WarmPlayer {
        val recipe = recipeFor(context, settings, url)
        NuvioExoPlayerPerformanceHelper.updateSettings(settings, context)
        NuvioExoPlayerPerformanceHelper.enabled = settings.nuvioPerformanceModeEnabled
        val hooks = ExoPlayerHooks()
        val gainAudioProcessor = GainAudioProcessor()
        val nightModeAudioProcessor = NightModeAudioProcessor().apply { setMode(settings.nightMode) }
        val trackSelector = NuvioTrackSelector(context) { hooks.streamMimeType() }.apply {
            applyNuvioStartupParameters(
                context = context,
                tunnelingActive = recipe.tunnelingActive,
                safeAudioMode = false,
                audioDisabled = false,
                forceVc1 = Vc1VideoFormatHeuristics.isLikelyVc1Stream(filename, url),
                preferredAudioLanguages = resolvePreferredAudioLanguages(
                    preferredAudioLanguage = settings.preferredAudioLanguage,
                    secondaryPreferredAudioLanguage = settings.secondaryPreferredAudioLanguage,
                    deviceLanguages = resolveDeviceAudioLanguages()
                ),
                useForcedSubtitles = settings.subtitleStyle.useForcedSubtitles
            )
        }
        val loadControlBuild = buildNuvioLoadControl(
            context = context,
            playerSettings = settings,
            parallelOverheadMb = recipe.parallelOverheadMb,
            libdoviConversionActive = recipe.libdoviConversionActive,
            host = Uri.parse(url).host.orEmpty()
        )
        val gate = WarmStartLoadControl(loadControlBuild.loadControl, WARM_BUFFER_US)
        val mediaSourceFactory = PlayerMediaSourceFactory(context).apply {
            applyPlayerSettings(settings, isTorrentStream = false)
            // A miss must still find the preloaded start for the screen's own player.
            sharePreload = true
        }
        val extractorsFactory = buildNuvioExtractorsFactory(recipe).let {
            if (recipe.autoSync) AutoSyncExtractorsFactory(delegate = it, sourceKey = url) else it
        }
        val player = buildNuvioExoPlayer(
            context = context,
            headers = headers,
            bandwidthMeter = buildNuvioBandwidthMeter(context, isHls = false),
            trackSelector = trackSelector,
            loadControl = gate,
            extractorsFactory = extractorsFactory,
            renderersFactory = buildNuvioRenderersFactory(context, recipe, hooks, gainAudioProcessor, nightModeAudioProcessor),
            useLibass = recipe.useLibass,
            libassRenderScale = settings.libassRenderScale.scale,
            mediaSourceFactory = mediaSourceFactory
        )
        val warmPlayer = WarmPlayer(
            key = key,
            owner = owner,
            recipe = recipe,
            player = player,
            trackSelector = trackSelector,
            mediaSourceFactory = mediaSourceFactory,
            gainAudioProcessor = gainAudioProcessor,
            nightModeAudioProcessor = nightModeAudioProcessor,
            loadControlBuild = loadControlBuild,
            hooks = hooks,
            gate = gate,
            startedAtMs = startedAt
        )
        mediaSourceFactory.onStreamRedirected = { requested, resolved -> warmPlayer.redirect = requested to resolved }
        try {
            // Same values the screen applies, so adopting changes nothing in the audio path.
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                false
            )
            if (settings.skipSilence) player.skipSilenceEnabled = true
            val mediaSource = mediaSourceFactory.createMediaSource(
                context = context,
                url = url,
                headers = headers,
                filename = filename,
                audioDelayUsProvider = { hooks.audioDelayUs() }
            )
            // Start on the keyframe the screen will resume at, so adopting needs no seek.
            val startPositionMs = StreamStartupPreloader.resumeStartPosition(
                StreamStartupPreloader.videoKeyframes(url, headers), resumePositionMs
            )
            if (startPositionMs != resumePositionMs) {
                Log.i(STARTUP_TRACE_TAG, "ksync warm resume=${resumePositionMs}ms keyframe=${startPositionMs}ms")
            }
            if (startPositionMs > 0L) {
                player.setMediaSource(mediaSource, startPositionMs)
            } else {
                player.setMediaSource(mediaSource)
            }
            player.playWhenReady = false
            player.prepare()
        } catch (e: Exception) {
            warmPlayer.release("prepare_failed")
            throw e
        }
        return warmPlayer
    }

    /**
     * The recipe initializePlayer computes for a fresh player screen (no per-stream fallbacks yet).
     * Kept in step with initializePlayer by the recipe comparison in [take]: a drift is a miss.
     */
    private fun recipeFor(context: Context, settings: PlayerSettings, url: String): ExoPlayerRecipe {
        val route = AudioOutputRouteDetector.detect(context)
        val tunnelingActive = settings.effectiveTunnelingEnabled &&
            !AudioOutputRouteDetector.isUsbMediaOutput(context, route)
        // The same decision the player screen reads at the press (taken at focus, before the
        // early display switch), so the two recipes cannot drift on a display-mode change.
        val dvDecision = DvDecisionSnapshot.forPlay(
            url = url,
            requested = settings.dv7HandlingMode,
            resolve = DvDecisionSnapshot.resolver(context)
        )
        val autoResult = dvDecision.auto
        var effectiveDv7Mode = dvDecision.effectiveMode
        val libdoviModeOverride = settings.dv7LibdoviModeOverride
        val libdoviModeOverrideActive = libdoviModeOverride in 0..4 &&
            settings.dv7HandlingMode == Dv7HandlingMode.DV81_LIBDOVI &&
            effectiveDv7Mode == Dv7HandlingMode.DV81_LIBDOVI
        val conversionActive = effectiveDv7Mode == Dv7HandlingMode.DV81_LIBDOVI &&
            DoviBridge.probeRealtimeConversionSupport(url).supported
        if (settings.dv7HandlingMode == Dv7HandlingMode.AUTO &&
            effectiveDv7Mode == Dv7HandlingMode.DV81_LIBDOVI && !conversionActive
        ) {
            effectiveDv7Mode = Dv7HandlingMode.HDR10_BASE_LAYER
        }
        val manualDv81Selected = settings.dv7HandlingMode == Dv7HandlingMode.DV81_LIBDOVI
        val mapDv7ToHevc = effectiveDv7Mode == Dv7HandlingMode.HDR10_BASE_LAYER
        // The player screen logs the same fields (DV7_AUTO); a mismatch between the two lines is
        // what makes take() release the warm player with "recipe:...".
        Log.i(
            TAG,
            "warm recipe: requested=${settings.dv7HandlingMode} decision=${autoResult?.decision} " +
                "effective=$effectiveDv7Mode hdrCapsKnown=${autoResult?.hdrCapsKnown} " +
                "displayDv=${autoResult?.displayDv} displayHdr10=${autoResult?.displayHdr10} " +
                "dvheDtb=${autoResult?.codecSupportsDvheDtb} dvheSt=${autoResult?.codecSupportsDvheSt} " +
                "bridgeReady=${autoResult?.bridgeReady} conversionActive=$conversionActive " +
                "snapshotAgeMs=${SystemClock.elapsedRealtime() - dvDecision.takenAtMs} " +
                "rawCaps=${runCatching {
                    context.getSystemService(android.hardware.display.DisplayManager::class.java)
                        ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
                        ?.hdrCapabilities?.supportedHdrTypes?.joinToString(",")
                }.getOrNull()}"
        )
        // The extractors read this while the warm player parses the stream.
        com.nuvio.tv.core.player.dvmkv.DolbyVisionCompatibility.setHdr10BaseLayerModeActive(
            when (settings.dv7HandlingMode) {
                Dv7HandlingMode.AUTO -> autoResult?.displayDv != true
                else -> effectiveDv7Mode == Dv7HandlingMode.HDR10_BASE_LAYER ||
                    effectiveDv7Mode == Dv7HandlingMode.STRIP_DV
            }
        )
        val parallelOverheadMb = if (settings.parallelNetworkEnabled && settings.useParallelConnections) {
            val chunkMb = Math.ceil(settings.parallelChunkSizeKb / 1024.0)
                .toInt()
                .coerceAtMost(MemoryBudget.tierMaxChunkMb)
            MemoryBudget.parallelOverheadMb(settings.parallelConnectionCount, chunkMb)
        } else {
            0
        }
        AutoSyncPreferences.ensureLoaded(context)
        return ExoPlayerRecipe(
            settings = settings,
            isHls = false,
            parallelOverheadMb = parallelOverheadMb,
            libdoviConversionActive = effectiveDv7Mode == Dv7HandlingMode.DV81_LIBDOVI,
            tunnelingActive = tunnelingActive,
            dvConfig = DolbyVisionConversionConfig(
                active = conversionActive,
                forcedMode = if (libdoviModeOverrideActive) libdoviModeOverride else -1,
                preserveMapping = settings.dv7ToDv81PreserveMappingEnabled && manualDv81Selected,
                dv5Enabled = settings.dv5ToDv81Enabled,
                manualDv81 = manualDv81Selected
            ),
            stripDvRpu = settings.dv7HandlingMode == Dv7HandlingMode.STRIP_DV ||
                effectiveDv7Mode == Dv7HandlingMode.HDR10_BASE_LAYER,
            autoSync = AutoSyncPreferences.isEnabled(context),
            convertToDv81Active = !mapDv7ToHevc &&
                autoResult?.decision == DolbyVisionBaseLayerPolicy.Decision.CONVERT_TO_DV81,
            mapDv7ToHevc = mapDv7ToHevc,
            bluetoothOutput = route?.isBluetooth == true || AudioOutputRouteDetector.isBluetoothMediaOutput(context),
            pcmFallback = false,
            useLibass = settings.useLibass
        )
    }
}

/** The pool's decisions, kept free of Android types so they can be unit tested. */
internal object WarmPlayerPolicy {
    fun key(url: String, headers: Map<String, String>): String = buildString {
        append(url)
        headers.toSortedMap(String.CASE_INSENSITIVE_ORDER).forEach { (name, value) ->
            append('|').append(name.lowercase()).append('=').append(value)
        }
    }

    /** Why a stream is not warmed, or null to warm it. */
    fun skipReason(
        engineIsExoPlayer: Boolean,
        playerOpen: Boolean,
        adaptiveStream: Boolean,
        httpStream: Boolean
    ): String? = when {
        !engineIsExoPlayer -> "engine"
        playerOpen -> "player_open"
        adaptiveStream -> "adaptive_stream"
        !httpStream -> "not_http"
        else -> null
    }

    /** Why the screen cannot adopt the warm player, or null to adopt it. */
    fun missReason(
        warmKey: String,
        key: String,
        failed: Boolean,
        recipeDifferences: List<String>
    ): String? = when {
        warmKey != key -> "other_stream"
        failed -> "warm_failed"
        recipeDifferences.isNotEmpty() -> "recipe:" + recipeDifferences.joinToString("+")
        else -> null
    }
}
