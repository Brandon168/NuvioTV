package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.player.DolbyVisionBaseLayerPolicy
import com.nuvio.tv.core.player.DolbyVisionConversionConfig
import com.nuvio.tv.data.local.Dv7HandlingMode
import com.nuvio.tv.data.local.PlayerSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WarmPlayerPolicyTest {

    private fun recipe(settings: PlayerSettings = PlayerSettings(), bluetooth: Boolean = false) = ExoPlayerRecipe(
        settings = settings,
        isHls = false,
        parallelOverheadMb = 0,
        libdoviConversionActive = false,
        tunnelingActive = false,
        dvConfig = DolbyVisionConversionConfig(active = false, preserveMapping = false, dv5Enabled = false, manualDv81 = false),
        stripDvRpu = false,
        autoSync = false,
        convertToDv81Active = false,
        mapDv7ToHevc = true,
        bluetoothOutput = bluetooth,
        pcmFallback = false,
        useLibass = true
    )

    @Test
    fun `key ignores header name case and order`() {
        assertEquals(
            WarmPlayerPolicy.key("https://h/a.mkv", mapOf("User-Agent" to "x", "Referer" to "r")),
            WarmPlayerPolicy.key("https://h/a.mkv", mapOf("referer" to "r", "user-agent" to "x"))
        )
    }

    @Test
    fun `same stream and recipe adopts`() {
        val key = WarmPlayerPolicy.key("https://h/a.mkv", emptyMap())
        assertNull(WarmPlayerPolicy.missReason(key, key, failed = false, recipeDifferences = recipe().differences(recipe())))
    }

    @Test
    fun `other stream, failure or recipe drift is a miss with its reason`() {
        val key = WarmPlayerPolicy.key("https://h/a.mkv", emptyMap())
        val other = WarmPlayerPolicy.key("https://h/b.mkv", emptyMap())
        assertEquals("other_stream", WarmPlayerPolicy.missReason(key, other, failed = false, recipeDifferences = emptyList()))
        assertEquals("warm_failed", WarmPlayerPolicy.missReason(key, key, failed = true, recipeDifferences = emptyList()))
        val drift = recipe().differences(recipe(PlayerSettings(useLibass = false), bluetooth = true))
        assertEquals(listOf("settings", "bluetooth"), drift)
        assertEquals("recipe:settings+bluetooth", WarmPlayerPolicy.missReason(key, key, failed = false, recipeDifferences = drift))
    }

    @Test
    fun `bluetooth output forces pcm, stereo and extension audio`() {
        val bt = recipe(bluetooth = true)
        assertEquals(true, bt.initialForcePcm)
        assertEquals(false, bt.forcePassthrough)
        assertEquals(androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER, bt.decoderPriority)
        assertEquals(com.nuvio.tv.data.local.AudioOutputChannels.CHANNELS_2_0, bt.audioOutputChannels)
    }

    @Test
    fun `skip reasons in priority order`() {
        assertEquals("engine", WarmPlayerPolicy.skipReason(false, true, true, false))
        assertEquals("player_open", WarmPlayerPolicy.skipReason(true, true, false, true))
        assertEquals("adaptive_stream", WarmPlayerPolicy.skipReason(true, false, true, true))
        assertEquals("not_http", WarmPlayerPolicy.skipReason(true, false, false, false))
        assertNull(WarmPlayerPolicy.skipReason(true, false, false, true))
    }

    private fun displayCaps(displayDv: Boolean) = DolbyVisionBaseLayerPolicy.resolveFromCapabilities(
        hdrCapsKnown = true, displayDv = displayDv, displayHdr10 = true, displayHdr10Plus = false,
        displayHlg = false, codecSupportsDvheDtb = false, codecSupportsDvheStn = false,
        codecSupportsDvheSt = true, isAmazonFireTv = false, isSamsung = false, isXiaomi = false,
        bridgeReady = true, apiLevel = 34
    )

    /** The DV parts of a recipe as both the pool and the player derive them from a decision. */
    private fun dvRecipe(decision: DvDecision) = recipe().copy(
        libdoviConversionActive = decision.effectiveMode == Dv7HandlingMode.DV81_LIBDOVI,
        stripDvRpu = decision.effectiveMode == Dv7HandlingMode.HDR10_BASE_LAYER,
        mapDv7ToHevc = decision.effectiveMode == Dv7HandlingMode.HDR10_BASE_LAYER,
        convertToDv81Active = decision.auto?.decision == DolbyVisionBaseLayerPolicy.Decision.CONVERT_TO_DV81 &&
            decision.effectiveMode != Dv7HandlingMode.HDR10_BASE_LAYER
    )

    @Test
    fun `pool and player share the focus-time DV decision after the display switches mode`() {
        DvDecisionSnapshot.clear()
        val url = "https://h/a.mkv"
        // At focus the TV is at its home-screen mode and reports no Dolby Vision.
        DvDecisionSnapshot.take(url, Dv7HandlingMode.AUTO, nowMs = 0L) { displayCaps(displayDv = false) }
        // EarlyAfrSwitch then moves it to 23.976p, where it reports DV: a fresh read would convert.
        val afterSwitch = { displayCaps(displayDv = true) }
        assertEquals(DolbyVisionBaseLayerPolicy.Decision.CONVERT_TO_DV81, afterSwitch().decision)

        val pool = DvDecisionSnapshot.forPlay(url, Dv7HandlingMode.AUTO, nowMs = 30_000L, resolve = afterSwitch)
        val player = DvDecisionSnapshot.forPlay(url, Dv7HandlingMode.AUTO, nowMs = 31_000L, resolve = afterSwitch)

        assertEquals(pool, player)
        assertEquals(DolbyVisionBaseLayerPolicy.Decision.STRIP_TO_HDR10, player.auto?.decision)
        assertEquals(Dv7HandlingMode.HDR10_BASE_LAYER, player.effectiveMode)
        assertEquals(emptyList<String>(), dvRecipe(pool).differences(dvRecipe(player)))
        DvDecisionSnapshot.clear()
    }
}
