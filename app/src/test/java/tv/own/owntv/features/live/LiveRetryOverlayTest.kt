package tv.own.owntv.features.live

import io.mockk.every
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.profiles.ProfileTransitionFixture
import tv.own.owntv.player.EnginePreference
import tv.own.owntv.player.LivePreviewEngine
import tv.own.owntv.player.LiveTuneFeedback
import tv.own.owntv.player.LiveTuneStatus
import tv.own.owntv.player.PlaybackFailure

/**
 * PLAYER-RETRY-OVERLAY-STUCK-001: after the fallback ladder ran out, Retry on the error card restarts the engine on
 * screen (no new tune). The connecting / "Trying another way" words must clear once that engine genuinely plays
 * again, and never before, never from an older attempt or channel, and never after leaving.
 *
 * The real Live TV view model with stand-in engines (synthetic channels only). "Retry" here is what the engine does
 * when the HUD calls `player.retry()`: a new load (error and start evidence reset), then success or another failure.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveRetryOverlayTest : ProfileTransitionFixture() {

    private val exoState = MutableStateFlow(LivePreviewEngine.State.IDLE)
    private val mpvError = MutableStateFlow<PlaybackFailure?>(null)
    private val mpvStarted = MutableStateFlow(false)
    private val mpvPicture = MutableStateFlow<String?>(null)
    private val mpvIsPlaying = MutableStateFlow(false)
    private val failure = PlaybackFailure.StreamUnavailable(customUserAgentHint = false)

    @Before fun engines() {
        every { engine.state } returns exoState
        every { engine.error } returns MutableStateFlow(null)
        every { engine.errorInfo } returns MutableStateFlow(null)
        every { engine.play(any<String>(), any(), any(), any(), any(), any(), any()) } answers {
            started += "exo ${firstArg<String>()}"
            exoState.value = LivePreviewEngine.State.LOADING
        }
        every { player.error } returns mpvError
        every { player.mediaStarted } returns mpvStarted
        every { player.videoRes } returns mpvPicture
        every { player.isPlaying } returns mpvIsPlaying
        every {
            player.play(
                any<String>(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } answers {
            started += "mpv ${firstArg<String>()}"
            mpvLoad()
        }
    }

    // ---- the engines ----

    /** mpv starts a new load: per-load state reset, as OwnTVPlayer.load does (mpv seeds isPlaying true). */
    private fun mpvLoad() { mpvError.value = null; mpvStarted.value = false; mpvPicture.value = null; mpvIsPlaying.value = true }
    private fun mpvFails() { mpvError.value = failure; mpvIsPlaying.value = false; settle() }
    private fun mpvPlays() { mpvStarted.value = true; mpvPicture.value = "1920x1080"; settle() }
    /** Retry pressed on the error card while mpv is on screen: `player.retry()` = a new mpv load. */
    private fun mpvRetry() { mpvLoad(); settle() }

    private fun exoFails() { exoState.value = LivePreviewEngine.State.ERROR; settle() }
    private fun exoRetry() { exoState.value = LivePreviewEngine.State.LOADING; settle() }
    private fun exoPlays() { exoState.value = LivePreviewEngine.State.PLAYING; settle() }

    // ---- what the full-screen HUD draws ----

    private fun LiveViewModel.words(): LiveTuneStatus { elapse(LiveTuneFeedback.TICK_MS); return tuneStatus.value }
    private fun LiveViewModel.overlayShown() = words().showsSpinner

    @Suppress("UNCHECKED_CAST")
    private fun LiveViewModel.lateOpen(): Job? {
        val f = LiveViewModel::class.java.getDeclaredField("tuneJobs").apply { isAccessible = true }
        return (f.get(this) as LiveTuneJobs<Any>).lateOpen
    }
    private fun LiveViewModel.watching() = lateOpen()?.isActive == true

    private fun tuned(preference: EnginePreference, channel: tv.own.owntv.core.database.entity.ChannelEntity = bbc): LiveViewModel {
        every { settings.liveEnginePreference } returns flowOf(preference)
        answer(PARENT)
        val vm = liveVm()
        vm.ensurePlaying(channel)
        elapse(1_000)
        return vm
    }

    /** The original N2 shape: ExoPlayer fails, the ladder hands over to mpv, mpv fails, nothing is left. */
    private fun exhaustedOnMpv(): LiveViewModel {
        val vm = tuned(EnginePreference.EXO_FIRST)
        assertEquals("exo ${bbc.streamUrl}", started.first())
        exoFails()
        elapse(2_000) // the handoff to mpv (detached job, surface hand-off pause)
        assertTrue("mpv took over: $started", started.any { it.startsWith("mpv ") })
        mpvFails()
        assertEquals(LiveTuneStatus.Stage.TRYING_ANOTHER_WAY, vm.words().stage)
        assertTrue("the late-open watcher waits", vm.watching())
        return vm
    }

    /** mpv first: mpv fails, the ladder hands over to ExoPlayer, ExoPlayer fails, nothing is left. (A fallback step is
     *  needed for words a unit test can see: the connecting stages use SystemClock, which reads 0 here.) */
    private fun exhaustedOnExo(): LiveViewModel {
        val vm = tuned(EnginePreference.MPV_FIRST)
        assertTrue(started.first().startsWith("mpv "))
        mpvFails()
        elapse(2_000)
        assertTrue("ExoPlayer took over: $started", started.any { it.startsWith("exo ") })
        exoFails()
        assertEquals(LiveTuneStatus.Stage.TRYING_ANOTHER_WAY, vm.words().stage)
        assertTrue(vm.watching())
        return vm
    }

    // ---- success after Retry ----

    @Test fun `mpv - Retry after the ladder ran out clears the words once mpv really plays (the onn N2 case)`() {
        val vm = exhaustedOnMpv()
        mpvRetry()
        assertTrue("still loading: words stay", vm.overlayShown())
        mpvPlays()
        assertEquals(LiveTuneStatus(), vm.words())
        assertFalse("the watcher ended", vm.watching())
    }

    @Test fun `mpv only - Retry clears the words on mediaStarted alone (no picture yet)`() {
        val vm = tuned(EnginePreference.MPV_ONLY)
        assertTrue(started.single().startsWith("mpv "))
        mpvFails()
        assertTrue(vm.watching())
        mpvRetry()
        mpvStarted.value = true; settle()
        assertFalse(vm.overlayShown())
    }

    @Test fun `ExoPlayer - Retry after the ladder ran out clears the words once ExoPlayer plays`() {
        val vm = exhaustedOnExo()
        exoRetry()
        assertTrue("LOADING is not playback", vm.overlayShown())
        exoPlays()
        assertEquals(LiveTuneStatus(), vm.words())
        assertFalse(vm.watching())
    }

    // ---- failed and repeated Retry, no false success ----

    @Test fun `a failed Retry never clears the words and the one watcher keeps waiting`() {
        val vm = exhaustedOnMpv()
        val watcher = vm.lateOpen()
        mpvRetry()
        mpvFails()
        assertTrue(vm.overlayShown())
        assertTrue(vm.watching())
        assertTrue("same watcher, not a new one", watcher === vm.lateOpen())
    }

    @Test fun `repeated Retry presses - several failures then success, one watcher throughout`() {
        val vm = exhaustedOnMpv()
        val watcher = vm.lateOpen()
        var jobsAfterFirst = -1
        repeat(5) {
            mpvRetry()
            elapse(3_000)
            mpvFails()
            assertTrue("attempt $it", vm.overlayShown())
            assertTrue(watcher === vm.lateOpen())
            val active = allJobs().count { j -> j.isActive }
            if (it == 0) jobsAfterFirst = active
            else assertEquals("no job piles up (attempt $it)", jobsAfterFirst, active)
        }
        mpvRetry()
        mpvPlays()
        assertFalse(vm.overlayShown())
        assertFalse(vm.watching())
    }

    @Test fun `ExoPlayer - repeated failed Retry keeps the words, a later success clears them`() {
        val vm = exhaustedOnExo()
        repeat(3) { exoRetry(); exoFails(); assertTrue(vm.overlayShown()) }
        exoRetry(); exoPlays()
        assertFalse(vm.overlayShown())
    }

    @Test fun `no false success - isPlaying seeded true, a cleared error or LOADING alone are not playback`() {
        val vm = exhaustedOnMpv()
        mpvRetry() // error cleared, isPlaying true (mpv seeds it), nothing started
        elapse(30_000)
        assertTrue(vm.overlayShown())
        assertTrue(vm.watching())
    }

    @Test fun `stale evidence - a picture left from the failed attempt does not count until the engine reset it`() {
        val vm = tuned(EnginePreference.EXO_FIRST)
        exoFails()
        elapse(2_000)
        // The failing mpv load still carries a picture value when its error lands (the error wins in the open watcher).
        mpvPicture.value = "1920x1080"
        mpvFails()
        assertTrue(vm.watching())
        assertTrue("stale picture is not a new start", vm.overlayShown())
        mpvRetry() // new load resets it
        assertTrue(vm.overlayShown())
        mpvPlays()
        assertFalse(vm.overlayShown())
    }

    // ---- leaving, zapping, background ----

    @Test fun `changing channel during recovery ends the watcher and the old engine cannot clear the new tune`() {
        val vm = exhaustedOnMpv()
        val old = vm.lateOpen()
        exoState.value = LivePreviewEngine.State.IDLE
        vm.ensurePlaying(adultCh) // same preference: ExoPlayer first
        elapse(1_000)
        assertTrue("old watcher cancelled", old!!.isCancelled)
        assertNull(vm.lateOpen())
        assertEquals("exo ${adultCh.streamUrl}", started.last())
        exoFails()
        elapse(2_000) // the new channel moves to mpv: "Trying another way" for the new tune
        assertEquals("mpv ${adultCh.streamUrl}", started.last())
        assertTrue(vm.overlayShown())
        exoPlays() // a late PLAYING from ExoPlayer, which is no longer on screen
        assertTrue("an engine not on screen cannot clear the new tune", vm.overlayShown())
        mpvPlays() // the new tune's own mpv start
        assertFalse(vm.overlayShown())
    }

    @Test fun `leaving full screen during recovery clears the words and ends the watcher, re-entry starts clean`() {
        val vm = exhaustedOnMpv()
        val old = vm.lateOpen()
        vm.onFullscreenExited()
        settle()
        assertTrue(old!!.isCancelled)
        assertEquals(LiveTuneStatus(), vm.words())
        mpvPlays() // late evidence after leaving: nothing to report into
        assertEquals(LiveTuneStatus(), vm.words())
        // Re-entry: an ordinary new tune with its own feedback.
        started.clear()
        mpvLoad(); exoState.value = LivePreviewEngine.State.IDLE
        vm.ensurePlaying(bbc)
        elapse(1_000)
        assertNull(vm.lateOpen())
        assertEquals("exo ${bbc.streamUrl}", started.first())
        exoFails(); elapse(2_000)
        assertEquals("the new tune has its own words", LiveTuneStatus.Stage.TRYING_ANOTHER_WAY, vm.words().stage)
        mpvPlays()
        assertFalse(vm.overlayShown())
    }

    @Test fun `background ends the watcher, foreground does not re-arm it and nothing stays on screen`() {
        val vm = exhaustedOnMpv()
        val old = vm.lateOpen()
        vm.onAppBackgrounded()
        settle()
        assertTrue(old!!.isCancelled)
        vm.onAppForegrounded()
        settle()
        assertNull("not re-armed: its words were cleared with the feedback", vm.lateOpen())
        assertEquals(LiveTuneStatus(), vm.words())
        mpvRetry(); mpvPlays()
        assertEquals(LiveTuneStatus(), vm.words())
    }

    @Test fun `ExoPlayer - background then foreground after the ladder ran out leaves no words and no watcher`() {
        val vm = exhaustedOnExo()
        vm.onAppBackgrounded(); settle()
        vm.onAppForegrounded(); settle()
        assertNull(vm.lateOpen())
        assertFalse(vm.overlayShown())
    }

    @Test fun `stopping live playback during recovery ends the watcher`() {
        val vm = exhaustedOnExo()
        val old = vm.lateOpen()
        vm.stopPreview()
        settle()
        assertTrue(old!!.isCancelled)
    }

    // ---- the helpers on their own ----

    @Test fun `fresh evidence - false then true counts, true on arrival needs a reset first`() {
        fun run(vararg values: Boolean): Boolean {
            val flow = MutableStateFlow(values.first())
            var done = false
            background.launch { awaitFreshPlaybackEvidence(flow); done = true }
            settle()
            values.drop(1).forEach { flow.value = it; settle() }
            return done
        }
        assertTrue(run(false, true))
        assertFalse(run(true))
        assertFalse(run(true, true))
        assertTrue(run(true, false, true))
        assertFalse(run(false))
    }

    @Test fun `every exit of LiveTuneJobs cancels the late-open watcher`() {
        fun armed() = LiveTuneJobs<String>().also { it.lateOpen = Job() }
        armed().let { it.onFullscreenExit(); assertNull(it.lateOpen) }
        armed().let { val j = it.lateOpen; it.onStop(); assertTrue(j!!.isCancelled); assertNull(it.lateOpen) }
        armed().let { val j = it.lateOpen; val s = it.onBackground(); assertTrue(j!!.isCancelled); assertFalse(s.mpvWatcher || s.exoWatcher) }
    }
}
