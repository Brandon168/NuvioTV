package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.data.local.PlayerPreference
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Family fork: the fallback is on by default, tries two further sources and covers a picked stream. */
class FamilySourceFallbackTest {
    private fun stream(
        index: Int,
        url: String? = "https://example.com/source-$index.mkv",
        infoHash: String? = null,
        filename: String? = null,
        videoSize: Long? = null,
        addon: String = "Test"
    ) = Stream(
        name = "Source $index",
        title = null,
        description = null,
        url = url,
        ytId = null,
        infoHash = infoHash,
        fileIdx = null,
        externalUrl = null,
        behaviorHints = if (filename == null && videoSize == null) null else
            StreamBehaviorHints(notWebReady = null, bingeGroup = null, countryWhitelist = null, proxyHeaders = null)
                .copy(filename = filename, videoSize = videoSize),
        addonName = addon,
        addonLogo = null
    )

    private val list = (1..5).map { stream(it) }

    private fun below(
        streams: List<Stream>,
        failed: Stream,
        tried: Set<String> = emptySet(),
        candidates: List<Stream> = streams
    ) = nextStreamBelowPick(
        streams = streams,
        candidates = candidates,
        triedKeys = tried + "url:${failed.getStreamUrl()}",
        failedUrl = failed.getStreamUrl().orEmpty(),
        failedAddonName = failed.addonName,
        failedInfoHash = failed.getEffectiveInfoHash()
    )

    @Test
    fun familyDefaultsAreOnWithTwoFurtherSources() {
        val defaults = PlayerSettings()
        assertTrue(defaults.streamAutoPlayFallbackOnFailure)
        assertEquals(2, defaults.streamAutoPlayFallbackMaxSources)
        // A picked stream falls back whatever the auto selection mode; auto selection keeps its own rule.
        assertEquals(StreamAutoPlayMode.MANUAL, defaults.streamAutoPlayMode)
        assertTrue(defaults.sourceFallbackOnFailureActive)
        assertFalse(defaults.streamAutoPlayFallbackActive)
        assertFalse(defaults.copy(streamAutoPlayFallbackOnFailure = false).sourceFallbackOnFailureActive)
        assertFalse(defaults.copy(playerPreference = PlayerPreference.EXTERNAL).sourceFallbackOnFailureActive)
    }

    @Test
    fun aFailedPickFallsToTheOneBelowIt() {
        assertEquals(list[3], below(list, failed = list[2]))
        assertEquals(list[1], below(list, failed = list[0]))
    }

    @Test
    fun theSecondFallbackGoesOnBelowTheFirst() {
        val tried = setOf(list[3].sourceFallbackKey())
        assertEquals(list[4], below(list, failed = list[2], tried = tried))
    }

    @Test
    fun theLastPickHasNothingBelowIt() {
        assertNull(below(list, failed = list[4]))
    }

    @Test
    fun aPickTheListNoLongerHoldsStartsFromTheTop() {
        val gone = stream(9, url = "https://example.com/gone.mkv")
        assertEquals(list[0], below(list, failed = gone))
    }

    @Test
    fun otherCopiesOfTheFailedReleaseAreSkipped() {
        val failed = stream(1, filename = "Movie.2020.2160p.mkv", videoSize = 20L)
        val sameFile = stream(2, filename = "movie.2020.2160p.MKV", videoSize = 20L, addon = "Other")
        val sameNameOtherSize = stream(3, filename = "Movie.2020.2160p.mkv", videoSize = 30L)
        val sameUrl = stream(4, url = failed.url)
        val other = stream(5, filename = "Movie.2020.1080p.mkv", videoSize = 8L)
        val all = listOf(failed, sameFile, sameUrl, sameNameOtherSize, other)

        val candidates = all.withoutFailedRelease(
            failedUrl = failed.url!!, failedInfoHash = null,
            failedFilename = "Movie.2020.2160p.mkv", failedVideoSize = 20L
        )

        assertEquals(listOf(sameNameOtherSize, other), candidates)
        assertEquals(sameNameOtherSize, below(all, failed = failed, candidates = candidates))
    }

    @Test
    fun theSameTorrentFromAnotherAddonIsSkipped() {
        val failed = stream(1, infoHash = "ABC")
        val copy = stream(2, infoHash = "abc", addon = "Other")
        val other = stream(3, infoHash = "def")
        val all = listOf(failed, copy, other)

        val candidates = all.withoutFailedRelease(
            failedUrl = failed.url!!, failedInfoHash = "abc", failedFilename = null, failedVideoSize = null
        )

        assertEquals(listOf(other), candidates)
        assertEquals(other, below(all, failed = failed, candidates = candidates))
    }

    @Test
    fun withNothingKnownAboutTheFailedFileOnlyItsUrlIsLeftOut() {
        val candidates = list.withoutFailedRelease(
            failedUrl = list[0].url!!, failedInfoHash = null, failedFilename = null, failedVideoSize = null
        )
        assertEquals(list.drop(1), candidates)
    }
}
