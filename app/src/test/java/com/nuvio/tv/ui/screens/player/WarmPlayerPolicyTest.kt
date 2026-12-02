package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.player.DolbyVisionConversionConfig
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
}
