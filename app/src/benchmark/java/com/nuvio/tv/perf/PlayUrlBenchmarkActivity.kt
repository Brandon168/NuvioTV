package com.nuvio.tv.perf

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.nuvio.tv.core.player.DolbyVisionBaseLayerPolicy
import com.nuvio.tv.core.player.DolbyVisionConversionConfig
import com.nuvio.tv.core.player.DoviBridge
import com.nuvio.tv.core.player.FrameRateUtils
import com.nuvio.tv.core.player.dvmkv.DolbyVisionCompatibility
import com.nuvio.tv.data.local.Dv7HandlingMode
import com.nuvio.tv.data.local.FrameRateMatchingMode
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.ui.screens.player.AudioOutputRouteDetector
import com.nuvio.tv.ui.screens.player.DvDecisionSnapshot
import com.nuvio.tv.ui.screens.player.ExoPlayerHooks
import com.nuvio.tv.ui.screens.player.ExoPlayerRecipe
import com.nuvio.tv.ui.screens.player.GainAudioProcessor
import com.nuvio.tv.ui.screens.player.NightModeAudioProcessor
import com.nuvio.tv.ui.screens.player.NuvioExoPlayerPerformanceHelper
import com.nuvio.tv.ui.screens.player.NuvioLoadControlBuild
import com.nuvio.tv.ui.screens.player.NuvioTrackSelector
import com.nuvio.tv.ui.screens.player.PlayerMediaSourceFactory
import com.nuvio.tv.ui.screens.player.StartupTraceMarks
import com.nuvio.tv.ui.screens.player.Vc1VideoFormatHeuristics
import com.nuvio.tv.ui.screens.player.applyNuvioStartupParameters
import com.nuvio.tv.ui.screens.player.applyPlayerSettings
import com.nuvio.tv.ui.screens.player.autosync.AutoSyncExtractorsFactory
import com.nuvio.tv.ui.screens.player.autosync.AutoSyncPreferences
import com.nuvio.tv.ui.screens.player.buildNuvioBandwidthMeter
import com.nuvio.tv.ui.screens.player.buildNuvioExoPlayer
import com.nuvio.tv.ui.screens.player.buildNuvioExtractorsFactory
import com.nuvio.tv.ui.screens.player.buildNuvioLoadControl
import com.nuvio.tv.ui.screens.player.buildNuvioRenderersFactory
import com.nuvio.tv.ui.screens.player.releaseAssHandlerCompat
import com.nuvio.tv.ui.screens.player.resolveDeviceAudioLanguages
import com.nuvio.tv.ui.screens.player.resolvePreferredAudioLanguages
import com.nuvio.tv.ui.screens.settings.MemoryBudget
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import kotlin.math.ceil

/**
 * The floor test's bare arm: one URL played through the same Media3/ExoPlayer the stream screen
 * builds for an auto-played stream, with no addon lookup, no stream screen, no Continue Watching
 * or detail prefetch and no preload claim in the path.
 *
 * Benchmark (com.nuvio.tv.debug) build only; nothing here is compiled into a release APK.
 *
 *     am start -n com.nuvio.tv.debug/com.nuvio.tv.perf.PlayUrlBenchmarkActivity \
 *         --es url <URL> [--es title <title>] [--es afr off|start_stop]
 *
 * It emits the stream player's own `StartupTrace <step> press+<ms> init+<ms>` lines (press,
 * init_start, ready_to_build, player_built, afr_*, media_source, prepare, tracks, first_frame) so the
 * existing analyzer can read the first frame, plus one `PlayUrl start` line of its own.
 * The URL's query string carries a token and is never logged: host and path only.
 *
 * Frame Rate Matching is the family.8 Main profile's On start/stop: the stream's rate is probed
 * and the display switched while the player builds, play() waits for the switch, and the original
 * mode is restored when the activity stops. `--es afr off` runs the AFR-off arm instead (no probe,
 * no switch, an `afr_off` trace line and `afr mode=OFF` in the start log); leaving the extra out
 * keeps the start/stop arm exactly as before.
 *
 * The player assembly below mirrors two places in the app on purpose (benchmark code cannot
 * change production paths): WarmPlayerPool.build() for the build order and the player-screen
 * defaults, and WarmPlayerPool.recipeFor() for the ExoPlayerRecipe inputs. If either changes, this
 * drifts and the numbers stop being comparable — check them against the app before trusting a run.
 */
@UnstableApi
@AndroidEntryPoint
class PlayUrlBenchmarkActivity : AppCompatActivity() {

    @Inject
    lateinit var playerSettingsDataStore: PlayerSettingsDataStore

    private var playerView: PlayerView? = null
    private var player: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null
    private var mediaSourceFactory: PlayerMediaSourceFactory? = null
    private var loadControlBuild: NuvioLoadControlBuild? = null
    private var hooks: ExoPlayerHooks? = null
    private var gainAudioProcessor: GainAudioProcessor? = null
    private var nightModeAudioProcessor: NightModeAudioProcessor? = null
    private var afrJob: Job? = null

    private var launchStartedAtElapsedMs = 0L
    private var initStartedAtMs = 0L
    private var hasRenderedFirstFrame = false
    private var tracedTracks = false
    private var released = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The press this launch starts from: every trace line is relative to it.
        val press = SystemClock.elapsedRealtime()
        launchStartedAtElapsedMs = press
        StartupTraceMarks.pressElapsedMs = press

        val url = intent?.getStringExtra(EXTRA_URL).orEmpty()
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty()
        startupTrace("press")
        Log.i(TAG, "PlayUrl start ${describe(url)} title=${title.ifEmpty { "-" }}")

        // The AFR arm: no extra (or "start_stop") keeps the pinned On start/stop arm; "off" runs the
        // AFR-off arm. An unknown value plays nothing rather than silently running the wrong arm.
        val afrExtra = intent?.getStringExtra(EXTRA_AFR)?.trim()?.lowercase().orEmpty()
        val afrMode = when (afrExtra) {
            "", "start_stop" -> FrameRateMatchingMode.START_STOP
            "off" -> FrameRateMatchingMode.OFF
            else -> {
                Log.e(TAG, "PlayUrl: unknown afr extra '$afrExtra' (use off|start_stop), nothing played")
                startupTrace("bad_afr_extra")
                finish()
                return
            }
        }

        val root = PlayerView(this).apply {
            useController = false
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            keepScreenOn = true
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        playerView = root
        setContentView(root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (url.isEmpty()) {
            Log.e(TAG, "PlayUrl: no url extra (-e url), nothing to play")
            startupTrace("no_url")
            finish()
            return
        }

        lifecycleScope.launch {
            // A benchmark run must not hang on a settings store that never emits: fall back to the
            // defaults (what a fresh install plays with) after a short wait.
            val settings = withTimeoutOrNull(SETTINGS_TIMEOUT_MS) {
                runCatching { playerSettingsDataStore.playerSettings.first() }.getOrNull()
            } ?: PlayerSettings().also {
                Log.w(TAG, "PlayUrl: player settings not read within ${SETTINGS_TIMEOUT_MS}ms; using defaults")
            }
            if (released) return@launch
            Log.i(
                TAG,
                "PlayUrl settings: engine=${settings.internalPlayerEngine} audio=${
                    settings.preferredAudioLanguage
                }/secondary=${settings.secondaryPreferredAudioLanguage ?: "-"} decoderPriority=${
                    settings.decoderPriority
                } libass=${settings.useLibass} forcedSubs=${settings.subtitleStyle.useForcedSubtitles} " +
                    "buffer=${settings.bufferEngineEnabled} parallel=${settings.parallelNetworkEnabled} dv=${settings.dv7HandlingMode}"
            )
            // On start/stop, the family.8 Main profile's value. A fresh benchmark install defaults
            // to Off, so it is pinned here rather than read; -e afr off overrides it for the AFR-off
            // arm. Logged with where it came from, so a run's arm can be told from the log alone.
            Log.i(
                TAG,
                "PlayUrl afr mode=${afrMode.name} (${if (afrExtra.isEmpty()) "pinned" else "extra=$afrExtra"})" +
                    " settings=${settings.frameRateMatchingMode}"
            )
            startPlayback(url = url, settings = settings, afrMode = afrMode)
        }
    }

    private suspend fun startPlayback(url: String, settings: PlayerSettings, afrMode: FrameRateMatchingMode) {
        val filename = runCatching { Uri.parse(url).lastPathSegment }.getOrNull()
        initStartedAtMs = SystemClock.elapsedRealtime()
        startupTrace("init_start")

        // The display switch runs while the player is built and prepared; only play() waits for it.
        afrJob = lifecycleScope.launch {
            runFrameRateMatch(url = url, filename = filename, settings = settings, afrMode = afrMode)
        }

        val built = runCatching { buildPlayer(url = url, filename = filename, settings = settings) }
            .onFailure {
                Log.e(TAG, "PlayUrl: player build failed ${describe(url)} ${it.javaClass.simpleName} ${it.message}")
                startupTrace("build_failed")
            }
            .getOrNull() ?: return
        if (released) {
            releasePlayer("released_before_build_returned")
            return
        }
        playerView?.player = built
        player = built
        playerView?.onResume()
    }

    private fun buildPlayer(url: String, filename: String?, settings: PlayerSettings): ExoPlayer {
        val recipe = recipeFor(this, settings, url, filename)
        NuvioExoPlayerPerformanceHelper.updateSettings(settings, this)
        NuvioExoPlayerPerformanceHelper.enabled = settings.nuvioPerformanceModeEnabled

        val localHooks = ExoPlayerHooks()
        val gain = GainAudioProcessor()
        val nightMode = NightModeAudioProcessor().apply { setMode(settings.nightMode) }
        val selector = NuvioTrackSelector(this) { localHooks.streamMimeType() }.apply {
            applyNuvioStartupParameters(
                context = this@PlayUrlBenchmarkActivity,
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
        val loadControl = buildNuvioLoadControl(
            context = this,
            playerSettings = settings,
            parallelOverheadMb = recipe.parallelOverheadMb,
            libdoviConversionActive = recipe.libdoviConversionActive,
            host = Uri.parse(url).host.orEmpty()
        )
        val factory = PlayerMediaSourceFactory(this).apply {
            applyPlayerSettings(settings, isTorrentStream = false)
        }
        val extractors: ExtractorsFactory = buildNuvioExtractorsFactory(recipe).let {
            if (recipe.autoSync) AutoSyncExtractorsFactory(delegate = it, sourceKey = url) else it
        }
        startupTrace("ready_to_build")
        val exoPlayer = buildNuvioExoPlayer(
            context = this,
            headers = emptyMap(),
            bandwidthMeter = buildNuvioBandwidthMeter(this, isHls = recipe.isHls),
            trackSelector = selector,
            loadControl = loadControl.loadControl,
            extractorsFactory = extractors,
            renderersFactory = buildNuvioRenderersFactory(this, recipe, localHooks, gain, nightMode),
            useLibass = recipe.useLibass,
            libassRenderScale = settings.libassRenderScale.scale,
            mediaSourceFactory = factory
        )
        trackSelector = selector
        mediaSourceFactory = factory
        loadControlBuild = loadControl
        hooks = localHooks
        gainAudioProcessor = gain
        nightModeAudioProcessor = nightMode
        startupTrace("player_built")

        exoPlayer.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                if (!tracedTracks && !hasRenderedFirstFrame) {
                    tracedTracks = true
                    startupTrace("tracks")
                }
            }

            override fun onRenderedFirstFrame() {
                if (hasRenderedFirstFrame) return
                hasRenderedFirstFrame = true
                startupTrace("first_frame")
                // The screen starts playback only once the display switch is stable: an HDMI
                // resync resets the TV's audio path and would blank the first second.
                lifecycleScope.launch {
                    afrJob?.join()
                    if (released || player !== exoPlayer) return@launch
                    exoPlayer.playWhenReady = true
                    exoPlayer.play()
                    startupTrace("play")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "PlayUrl: playback error ${describe(url)} code=${error.errorCode} ${error.javaClass.simpleName}")
                startupTrace("player_error ${error.errorCode}")
            }
        })

        runCatching {
            exoPlayer.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                false
            )
            if (settings.skipSilence) exoPlayer.skipSilenceEnabled = true
            val mediaSource = factory.createMediaSource(
                context = this,
                url = url,
                headers = emptyMap(),
                filename = filename,
                audioDelayUsProvider = { localHooks.audioDelayUs() }
            )
            startupTrace("media_source")
            exoPlayer.setMediaSource(mediaSource)
            // Held false through prepare(), as the screen does; play() begins at the first frame.
            exoPlayer.playWhenReady = false
            startupTrace("prepare")
            exoPlayer.prepare()
        }.onFailure {
            Log.e(TAG, "PlayUrl: prepare failed ${describe(url)} ${it.javaClass.simpleName} ${it.message}")
            startupTrace("prepare_failed")
            throw it
        }
        return exoPlayer
    }

    /**
     * Frame Rate Matching On start: the stream's rate probed the way the player screen's AFR
     * preflight probes it (OkHttp head read, the first stage), then the display switched. The
     * AFR-off arm returns here without probing or switching.
     */
    private suspend fun runFrameRateMatch(
        url: String,
        filename: String?,
        settings: PlayerSettings,
        afrMode: FrameRateMatchingMode
    ) {
        if (afrMode == FrameRateMatchingMode.OFF) {
            startupTrace("afr_off")
            return
        }
        val detection = withContext(Dispatchers.IO) {
            val job = coroutineContext[Job]
            runCatching {
                FrameRateUtils.detectFrameRateWithOkHttpProbe(
                    context = applicationContext,
                    sourceUrl = url,
                    headers = emptyMap(),
                    mimeType = PlayerMediaSourceFactory.inferMimeType(url = url, filename = filename),
                    filename = filename,
                    isCancelled = { job?.isActive != true }
                )
            }.onFailure { Log.w(TAG, "PlayUrl afr probe failed ${it.javaClass.simpleName} ${it.message}") }
                .getOrNull()
        }
        if (detection == null) {
            startupTrace("afr_probe miss")
            return
        }
        startupTrace("afr_probe fps=${detection.snapped}")
        val targetFrameRate = FrameRateUtils.refineFrameRateForDisplay(
            activity = this,
            detectedFps = detection.snapped,
            prefer23976Near24 = detection.raw in 23.95f..23.999f
        )
        val result = runCatching {
            FrameRateUtils.matchFrameRateAndWait(
                activity = this,
                frameRate = targetFrameRate,
                videoWidth = detection.videoWidth,
                videoHeight = detection.videoHeight,
                resolutionMatchingEnabled = settings.resolutionMatchingEnabled
            )
        }.onFailure { Log.w(TAG, "PlayUrl afr switch failed ${it.javaClass.simpleName} ${it.message}") }
            .getOrNull()
        if (result == null) {
            startupTrace("afr_switch none")
            return
        }
        val mode = result.appliedMode
        startupTrace("afr_switch ${mode.physicalWidth}x${mode.physicalHeight}@${"%.3f".format(mode.refreshRate)}")
    }

    override fun onStop() {
        // On stop: the mode the TV had before the switch comes back.
        if (!isChangingConfigurations) {
            runCatching { FrameRateUtils.restoreOriginalDisplayMode(this) }
                .onSuccess { if (it) startupTrace("afr_restore") }
            releasePlayer("activity_stopped")
        }
        super.onStop()
    }

    override fun onDestroy() {
        releasePlayer("activity_destroyed")
        super.onDestroy()
    }

    private fun releasePlayer(reason: String) {
        if (released) return
        released = true
        afrJob?.cancel()
        startupTrace("release $reason")
        playerView?.player = null
        playerView?.onPause()
        player?.let { exoPlayer ->
            runCatching { exoPlayer.playWhenReady = false }
            runCatching { exoPlayer.stop() }
            runCatching { exoPlayer.clearMediaItems() }
            runCatching { exoPlayer.clearVideoSurface() }
            runCatching { exoPlayer.releaseAssHandlerCompat() }
            runCatching { exoPlayer.release() }
        }
        player = null
        trackSelector = null
        mediaSourceFactory = null
        loadControlBuild = null
        hooks = null
        gainAudioProcessor = null
        nightModeAudioProcessor = null
    }

    /** Same line shape as the stream player's own startup trace. */
    private fun startupTrace(step: String) {
        val now = SystemClock.elapsedRealtime()
        val sincePress = (now - launchStartedAtElapsedMs).coerceAtLeast(0L)
        val sinceInit = if (initStartedAtMs > 0L) now - initStartedAtMs else -1L
        Log.i(TRACE_TAG, "$step press+${sincePress}ms init+${sinceInit}ms")
    }

    /** Host and path only: the URL's query string carries the debrid token. */
    private fun describe(url: String): String {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return "host=? path=?"
        val host = uri.host ?: "?"
        val path = uri.path?.takeIf { it.isNotEmpty() } ?: "/"
        return "host=$host path=${if (path.length > 120) path.take(120) + "…" else path}"
    }

    /**
     * The recipe WarmPlayerPool.recipeFor() computes for a fresh player screen (no per-stream
     * fallbacks yet); kept in step with it by hand, benchmark code only.
     */
    private fun recipeFor(
        context: android.content.Context,
        settings: PlayerSettings,
        url: String,
        filename: String?
    ): ExoPlayerRecipe {
        val route = AudioOutputRouteDetector.detect(context)
        val tunnelingActive = settings.effectiveTunnelingEnabled &&
            !AudioOutputRouteDetector.isUsbMediaOutput(context, route)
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
        Log.i(
            TAG,
            "PlayUrl recipe: requested=${settings.dv7HandlingMode} decision=${autoResult?.decision} " +
                "effective=$effectiveDv7Mode conversionActive=$conversionActive"
        )
        DolbyVisionCompatibility.setHdr10BaseLayerModeActive(
            when (settings.dv7HandlingMode) {
                Dv7HandlingMode.AUTO -> autoResult?.displayDv != true
                else -> effectiveDv7Mode == Dv7HandlingMode.HDR10_BASE_LAYER ||
                    effectiveDv7Mode == Dv7HandlingMode.STRIP_DV
            }
        )
        val parallelOverheadMb = if (settings.parallelNetworkEnabled && settings.useParallelConnections) {
            val chunkMb = ceil(settings.parallelChunkSizeKb / 1024.0)
                .toInt()
                .coerceAtMost(MemoryBudget.tierMaxChunkMb)
            MemoryBudget.parallelOverheadMb(settings.parallelConnectionCount, chunkMb)
        } else {
            0
        }
        AutoSyncPreferences.ensureLoaded(context)
        val mimeType = PlayerMediaSourceFactory.inferMimeType(url = url, filename = filename)
        val isHls = mimeType == MimeTypes.APPLICATION_M3U8
        return ExoPlayerRecipe(
            settings = settings,
            isHls = isHls,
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
            bluetoothOutput = route?.isBluetooth == true ||
                AudioOutputRouteDetector.isBluetoothMediaOutput(context),
            pcmFallback = false,
            useLibass = settings.useLibass
        )
    }

    private companion object {
        const val TAG = "PlayUrl"
        const val TRACE_TAG = "StartupTrace"
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
        const val EXTRA_AFR = "afr"
        const val SETTINGS_TIMEOUT_MS = 5_000L
    }
}
