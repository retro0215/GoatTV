package tv.own.owntv.core.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.player.PlaybackFact
import tv.own.owntv.player.PlaybackReadout
import tv.own.owntv.player.StreamInfoValue

class DeviceFixTest {
    private val facts = DiagnosticTestFacts.healthy
    private fun <T> v(x: T) = Measured.Value(x)
    private val none = Measured.Unavailable(WhyNot.NOT_REPORTED)
    private val good = PlaybackFact(
        live = false, startedAgoMs = 700_000, endedAgoMs = null, playing = true, buffering = false, playedMs = 600_000,
        recentRebuffers = 0, totalRebuffers = 0, recentReconnects = 0, totalReconnects = 0, droppedFrames = 3,
        failure = null, failed = false, readout = PlaybackReadout(video = StreamInfoValue.Video("H.264", 1920, 1080, 60.0)),
    )
    private val healthy = DeviceCheck(
        app = facts.app, device = v(facts.device!!), memory = v(MemoryFact(2L shl 30, 4L shl 30, false, 0)), imageCache = none,
        internet = v(facts.internet!!), wifiDbm = v(-50), speed = none, service = v(facts.service!!), playlist = v(facts.playlist!!),
        playlistSync = v(SyncOutcome.SUCCEEDED), guide = v(facts.epg!!), guideSync = v(SyncOutcome.SUCCEEDED),
        player = v(facts.player!!), playback = v(good),
    )
    private var clock = 0L
    private val log = FixLog { clock }

    private fun plan(vararg f: CheckFinding, live: Boolean = false, on: Boolean = true, player: Boolean = true, tracks: Int = 2, screen: Boolean = true) =
        DeviceFixRules.plan(f.toList(), healthy.copy(playback = v(good.copy(live = live))), log, on, player, tracks, screen)

    @Test
    fun whatInterruptsOrChangesSomethingAsksFirst() {
        assertEquals(setOf(DeviceFix.RETRY_PLAYBACK, DeviceFix.OTHER_AUDIO_TRACK, DeviceFix.SWITCH_PLAYER), DeviceFix.entries.filter { it.confirm }.toSet())
    }

    @Test
    fun offersFollowTheFindingAndWhatIsPossibleHere() {
        assertEquals(listOf(DeviceFix.OTHER_AUDIO_TRACK, DeviceFix.RETRY_PLAYBACK, DeviceFix.SWITCH_PLAYER), plan(CheckFinding.PLAYBACK_AUDIO_FAILED).offers)
        assertEquals("one track", listOf(DeviceFix.RETRY_PLAYBACK, DeviceFix.SWITCH_PLAYER), plan(CheckFinding.PLAYBACK_AUDIO_FAILED, tracks = 1).offers)
        assertEquals("no video on screen", listOf(DeviceFix.SWITCH_PLAYER), plan(CheckFinding.PLAYBACK_AUDIO_FAILED, player = false).offers)
        assertEquals("the switch is for films and series", listOf(DeviceFix.RETRY_PLAYBACK), plan(CheckFinding.PLAYBACK_VIDEO_FAILED, live = true, screen = false).offers)
        assertEquals(listOf(DeviceFix.OPEN_PLAYER_SETTINGS, DeviceFix.RETRY_PLAYBACK), plan(CheckFinding.PLAYBACK_VIDEO_FAILED, live = true).offers)
        assertEquals("app control off for the brand", emptyList<DeviceFix>(), plan(CheckFinding.GUIDE_OLD, on = false).offers)
        assertEquals("a cable or a router is not ours to fix", FixPlan(emptyList(), false), plan(CheckFinding.NO_INTERNET))
        assertEquals("nothing wrong, nothing offered", FixPlan(emptyList(), false), plan())
    }

    @Test
    fun whatOnlySupportCanSolveGoesThereAtOnce() {
        for (f in listOf(CheckFinding.ACCOUNT_REJECTED, CheckFinding.SERVICE_UNREACHABLE, CheckFinding.PLAYBACK_REFUSED)) assertTrue(f.name, plan(f).contactSupport)
        assertFalse(plan(CheckFinding.GUIDE_OLD).contactSupport)
    }

    @Test
    fun aStepIsNotRepeated_andAFailedOneLeadsToSupport() {
        log.started(DeviceFix.REFRESH_GUIDE, CheckFinding.GUIDE_OLD)
        assertEquals(FixPlan(emptyList(), false), plan(CheckFinding.GUIDE_OLD))
        log.judged(FixReport(DeviceFix.REFRESH_GUIDE, CheckFinding.GUIDE_OLD, FixVerdict.NOT_FIXED))
        assertEquals(FixPlan(emptyList(), true), plan(CheckFinding.GUIDE_OLD))
        clock += FixLog.KEEP_MS + 1
        assertEquals("an hour later it may be tried again", listOf(DeviceFix.REFRESH_GUIDE), plan(CheckFinding.GUIDE_OLD).offers)
    }

    @Test
    fun afterFourStepsThereAreNoMore() {
        val f = CheckFinding.PLAYBACK_AUDIO_FAILED
        listOf(DeviceFix.OTHER_AUDIO_TRACK, DeviceFix.RETRY_PLAYBACK, DeviceFix.SWITCH_PLAYER).forEach { log.started(it, f) }
        log.started(DeviceFix.CLEAR_IMAGES, CheckFinding.MEMORY_LOW)
        assertEquals(FixPlan(emptyList(), true), plan(CheckFinding.GUIDE_OLD))
    }

    @Test
    fun aStepThatDidNotRunIsNotCounted() {
        log.started(DeviceFix.REFRESH_GUIDE, CheckFinding.GUIDE_OLD)
        log.notDone(DeviceFix.REFRESH_GUIDE, CheckFinding.GUIDE_OLD)
        assertEquals(listOf(DeviceFix.REFRESH_GUIDE), plan(CheckFinding.GUIDE_OLD).offers)
        assertEquals(null, log.pending())
    }

    private fun verdict(fix: DeviceFix, f: CheckFinding, c: DeviceCheck, since: Long = 5_000) = DeviceFixRules.verdict(fix, f, c, since)
    private fun played(p: PlaybackFact) = healthy.copy(playback = v(p))

    @Test
    fun aRetryIsJudgedByWhatPlaysNow() {
        val f = CheckFinding.PLAYBACK_FAILED
        assertEquals(FixVerdict.FIXED, verdict(DeviceFix.RETRY_PLAYBACK, f, healthy))
        assertEquals(FixVerdict.NOT_FIXED, verdict(DeviceFix.RETRY_PLAYBACK, f, played(good.copy(failed = true, playing = false))))
        assertEquals("still loading", FixVerdict.TOO_EARLY, verdict(DeviceFix.RETRY_PLAYBACK, f, played(good.copy(buffering = true))))
        assertEquals(FixVerdict.CANNOT_TELL, verdict(DeviceFix.RETRY_PLAYBACK, f, healthy.copy(playback = none)))
    }

    @Test
    fun loadingStopsNeedTenMinutesOfNewWatching() {
        val f = CheckFinding.UNSTABLE_STREAM
        assertEquals(FixVerdict.TOO_EARLY, verdict(DeviceFix.RETRY_PLAYBACK, f, healthy))
        assertEquals(FixVerdict.FIXED, verdict(DeviceFix.RETRY_PLAYBACK, f, healthy, DeviceFixRules.WATCH_MS))
        assertEquals("another cause is named now, the stops are the same", FixVerdict.NOT_FIXED,
            verdict(DeviceFix.RETRY_PLAYBACK, f, played(good.copy(recentRebuffers = 5)).copy(wifiDbm = v(-85)), DeviceFixRules.WATCH_MS))
    }

    @Test
    fun theOtherPlayerIsJudgedOnlyByAFilmStartedAfterTheChange() {
        val f = CheckFinding.PLAYBACK_VIDEO_FAILED
        val failed = good.copy(failed = true, playing = false, failure = tv.own.owntv.player.PlayerFailureReason.UNSUPPORTED_VIDEO)
        assertEquals("the failure from before", FixVerdict.TOO_EARLY, verdict(DeviceFix.SWITCH_PLAYER, f, played(failed), 60_000))
        assertEquals("live TV uses its own player", FixVerdict.TOO_EARLY, verdict(DeviceFix.SWITCH_PLAYER, f, played(good.copy(live = true, startedAgoMs = 1)), 60_000))
        assertEquals(FixVerdict.NOT_FIXED, verdict(DeviceFix.SWITCH_PLAYER, f, played(failed.copy(startedAgoMs = 1)), 60_000))
        assertEquals(FixVerdict.FIXED, verdict(DeviceFix.SWITCH_PLAYER, f, played(good.copy(startedAgoMs = 1)), 60_000))
        val drops = CheckFinding.PICTURE_DROPS
        assertEquals("no frame count is not a good picture", FixVerdict.CANNOT_TELL, verdict(DeviceFix.SWITCH_PLAYER, drops, played(good.copy(startedAgoMs = 1, droppedFrames = null)), 60_000))
    }

    @Test
    fun refreshesAndStorageAreJudgedByNewReadingsOnly() {
        val g = facts.epg!!
        assertEquals(FixVerdict.STILL_RUNNING, verdict(DeviceFix.REFRESH_GUIDE, CheckFinding.GUIDE_OLD, healthy.copy(guideSync = v(SyncOutcome.RUNNING))))
        assertEquals("old became failed", FixVerdict.NOT_FIXED, verdict(DeviceFix.REFRESH_GUIDE, CheckFinding.GUIDE_OLD, healthy.copy(guide = v(g.copy(lastSyncFailed = true)))))
        assertEquals(FixVerdict.FIXED, verdict(DeviceFix.REFRESH_GUIDE, CheckFinding.GUIDE_OLD, healthy))
        assertEquals(FixVerdict.CANNOT_TELL, verdict(DeviceFix.CLEAR_IMAGES, CheckFinding.STORAGE_LOW, healthy.copy(device = none)))
        assertEquals("earlier warnings still count", FixVerdict.TOO_EARLY, verdict(DeviceFix.CLEAR_IMAGES, CheckFinding.MEMORY_LOW, healthy.copy(memory = v(MemoryFact(1, 4, false, 2)))))
    }
}
