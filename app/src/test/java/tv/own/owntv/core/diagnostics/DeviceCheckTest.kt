package tv.own.owntv.core.diagnostics

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.player.PlaybackFact
import tv.own.owntv.player.PlaybackReadout
import tv.own.owntv.player.PlayerFailureReason
import tv.own.owntv.player.StreamInfoValue

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceCheckTest {
    private val facts = DiagnosticTestFacts.healthy
    private val speed = SpeedTestResult(20, 80.0, 1, 1, SpeedRating.EXCELLENT)
    private val good = PlaybackFact(
        live = true, endedAgoMs = null, playing = true, buffering = false, playedMs = 600_000,
        recentRebuffers = 0, totalRebuffers = 0, recentReconnects = 0, totalReconnects = 0, droppedFrames = 3,
        failure = null, failed = false, readout = PlaybackReadout(video = StreamInfoValue.Video("H.264", 1920, 1080, 60.0)),
    )

    private fun <T> v(x: T) = Measured.Value(x)
    private val none = Measured.Unavailable(WhyNot.NOT_REPORTED)

    private val healthy = DeviceCheck(
        app = facts.app, device = v(facts.device!!), memory = v(MemoryFact(2L shl 30, 4L shl 30, false, 0)),
        imageCache = v(CacheFact(1, 2)), internet = v(facts.internet!!), wifiDbm = v(-50), speed = v(speed),
        service = v(facts.service!!), playlist = v(facts.playlist!!), playlistSync = v(SyncOutcome.SUCCEEDED),
        guide = v(facts.epg!!), guideSync = v(SyncOutcome.SUCCEEDED), player = v(facts.player!!), playback = v(good),
    )

    private fun f(c: DeviceCheck) = DeviceCheckRules.findings(c)

    @Test fun aHealthyDeviceHasNoFindings() = assertEquals(emptyList<CheckFinding>(), f(healthy))

    @Test
    fun nothingMeasuredMeansNothingRecommended() {
        val c = DeviceCheck(facts.app, none, none, none, none, none, none, none, none, none, none, none, none, none)
        assertEquals(emptyList<CheckFinding>(), f(c))
    }

    /** Taking any one measurement away never adds a finding that blames what was not measured. */
    @Test
    fun aMissingMeasurementNeverCreatesAFinding() {
        listOf(
            healthy.copy(device = none), healthy.copy(memory = none), healthy.copy(imageCache = none), healthy.copy(internet = none),
            healthy.copy(wifiDbm = none), healthy.copy(speed = none), healthy.copy(service = none), healthy.copy(playlist = none),
            healthy.copy(playlistSync = none), healthy.copy(guide = none), healthy.copy(guideSync = none), healthy.copy(player = none),
            healthy.copy(playback = none),
        ).forEach { assertEquals(emptyList<CheckFinding>(), f(it)) }
    }

    @Test
    fun noInternetDoesNotAlsoBlameTheServiceOrTheStream() {
        val c = healthy.copy(
            internet = v(InternetFact(false, NetworkTransport.WIFI)), service = v(ServiceFact.Unreachable(ServiceKind.XTREAM, true)),
            playback = v(good.copy(recentRebuffers = 9)),
        )
        assertEquals(listOf(CheckFinding.NO_INTERNET), f(c))
    }

    @Test
    fun bufferingNamesTheMeasuredCause_orSaysItIsNotKnown() {
        val shaky = healthy.copy(playback = v(good.copy(recentRebuffers = 3)))
        assertEquals(listOf(CheckFinding.UNSTABLE_STREAM), f(shaky))
        assertEquals(listOf(CheckFinding.WIFI_WEAK), f(shaky.copy(wifiDbm = v(-80))))
        assertEquals("no speed test yet", listOf(CheckFinding.UNSTABLE_CAUSE_UNKNOWN), f(shaky.copy(speed = none)))
        assertEquals("Wi-Fi strength unknown", listOf(CheckFinding.UNSTABLE_CAUSE_UNKNOWN), f(shaky.copy(wifiDbm = none)))
        assertEquals(
            "a cable needs no signal strength", listOf(CheckFinding.UNSTABLE_STREAM),
            f(shaky.copy(internet = v(InternetFact(true, NetworkTransport.ETHERNET, 20)), wifiDbm = none)),
        )
        assertEquals(listOf(CheckFinding.CONNECTION_SLOW), f(shaky.copy(speed = v(speed.copy(rating = SpeedRating.POOR)))))
    }

    @Test
    fun aViewingThatEndedLongAgoSaysNothingAboutNow() {
        val old = good.copy(playing = false, endedAgoMs = DeviceCheckRules.PLAYBACK_STILL_RELEVANT_MS + 1, recentRebuffers = 9, failed = true, failure = PlayerFailureReason.AUDIO)
        assertEquals(emptyList<CheckFinding>(), f(healthy.copy(playback = v(old))))
    }

    @Test
    fun failuresAreNamedByWhatThePlayerReported() {
        fun of(r: PlayerFailureReason?) = f(healthy.copy(playback = v(good.copy(failed = true, failure = r, playing = false))))
        assertEquals(listOf(CheckFinding.PLAYBACK_REFUSED), of(PlayerFailureReason.HTTP_403))
        assertEquals(listOf(CheckFinding.PLAYBACK_AUDIO_FAILED), of(PlayerFailureReason.AUDIO))
        assertEquals(listOf(CheckFinding.PLAYBACK_VIDEO_FAILED), of(PlayerFailureReason.UNSUPPORTED_VIDEO))
        assertEquals(listOf(CheckFinding.PLAYBACK_FAILED), of(null))
    }

    @Test
    fun droppedFramesAreJudgedAgainstWhatShouldHaveBeenShown() {
        val p = good.copy(playedMs = 60_000, droppedFrames = 180) // 3,600 frames due: 5 %
        assertTrue(DeviceCheckRules.dropsPicture(p))
        assertTrue(!DeviceCheckRules.dropsPicture(p.copy(droppedFrames = 179)))
        assertTrue("no frame rate, no judgement", !DeviceCheckRules.dropsPicture(p.copy(droppedFrames = 9_999, readout = null)))
        assertTrue("a few drops at the start", !DeviceCheckRules.dropsPicture(p.copy(playedMs = 1_000, droppedFrames = 50)))
    }

    @Test
    fun guideAndPlaylistFindings() {
        val g = facts.epg!!
        assertEquals(listOf(CheckFinding.PLAYLIST_REFRESH_FAILED), f(healthy.copy(playlistSync = v(SyncOutcome.FAILED))))
        assertEquals(listOf(CheckFinding.GUIDE_EMPTY), f(healthy.copy(guide = v(g.copy(programmes = 0)))))
        assertEquals("a refresh is running", emptyList<CheckFinding>(), f(healthy.copy(guide = v(g.copy(programmes = 0)), guideSync = v(SyncOutcome.RUNNING))))
        assertEquals(listOf(CheckFinding.GUIDE_OLD), f(healthy.copy(guide = v(g.copy(lastSyncAgeMs = DiagnosticEvaluator.STALE_EPG_MS + 1)))))
        assertEquals(SyncOutcome.FAILED, AndroidDeviceCheckSource.worstOf(listOf(SyncOutcome.SUCCEEDED, SyncOutcome.FAILED)))
        assertEquals(null, AndroidDeviceCheckSource.worstOf(emptyList()))
    }

    // --- the runner

    private open inner class Probes : DiagnosticProbes {
        override suspend fun internet(): InternetFact = facts.internet!!
        override suspend fun service(): ServiceFact = facts.service!!
        override suspend fun playlist(): PlaylistFact = facts.playlist!!
        override suspend fun epg(): EpgFact = facts.epg!!
        override suspend fun sports(): SportsFact = error("the smart check never asks Sports")
        override suspend fun player(): PlayerFact = facts.player!!
        override suspend fun device(): DeviceFact = facts.device!!
        override suspend fun update(): UpdateFact = error("the smart check never starts an update check")
    }

    private open inner class Source : DeviceCheckSource {
        override suspend fun memory(): MemoryFact? = MemoryFact(1, 2, false, 0)
        override suspend fun imageCache(): CacheFact? = CacheFact(1, 2)
        override suspend fun wifiDbm(): Int? = -50
        override suspend fun playlistSync(): SyncOutcome? = null
        override suspend fun guideSync(): SyncOutcome? = null
        override suspend fun playback(): PlaybackFact? = null
        override fun speed(): SpeedTestResult? = null
    }

    @Test
    fun missingValuesSayWhy() = runTest {
        val c = DeviceCheckRunner(facts.app, Probes(), Source()).run()
        assertEquals(Measured.Unavailable(WhyNot.NOTHING_PLAYED), c.playback)
        assertEquals(Measured.Unavailable(WhyNot.NOT_RUN), c.speed)
        assertEquals(Measured.Unavailable(WhyNot.NOT_REPORTED), c.playlistSync)
        assertEquals(-50, c.wifiDbm.orNull)
    }

    @Test
    fun aProbeThatHangsOrThrowsIsReportedAsFailed_andTheRestIsThere() = runTest {
        val c = DeviceCheckRunner(facts.app, object : Probes() {
            override suspend fun service(): ServiceFact = awaitCancellation()
            override suspend fun device(): DeviceFact = throw IllegalStateException("x")
        }, object : Source() { override suspend fun imageCache(): CacheFact? = awaitCancellation() }).run()
        assertEquals(Measured.Unavailable(WhyNot.CHECK_FAILED), c.service)
        assertEquals(Measured.Unavailable(WhyNot.CHECK_FAILED), c.device)
        assertEquals(Measured.Unavailable(WhyNot.CHECK_FAILED), c.imageCache)
        assertEquals(facts.playlist, c.playlist.orNull)
        assertTrue(currentTime <= DeviceCheckRunner.TOTAL_LIMIT_MS)
    }

    @Test
    fun onACableThereIsNoWifiStrength_andWithoutInternetTheServiceIsNotAsked() = runTest {
        val wired = DeviceCheckRunner(facts.app, object : Probes() {
            override suspend fun internet() = InternetFact(true, NetworkTransport.ETHERNET, 9)
        }, object : Source() { override suspend fun wifiDbm(): Int? = error("not asked") }).run()
        assertEquals(Measured.Unavailable(WhyNot.NOT_ON_WIFI), wired.wifiDbm)
        val down = DeviceCheckRunner(facts.app, object : Probes() {
            override suspend fun internet() = InternetFact(false, NetworkTransport.WIFI)
            override suspend fun service(): ServiceFact = error("not asked")
        }, Source()).run()
        assertEquals(listOf(CheckFinding.NO_INTERNET), DeviceCheckRules.findings(down))
    }
}
