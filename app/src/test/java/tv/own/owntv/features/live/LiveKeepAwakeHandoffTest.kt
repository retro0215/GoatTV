package tv.own.owntv.features.live

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.profiles.ProfileTransitionFixture
import tv.own.owntv.player.EnginePreference
import tv.own.owntv.player.LivePreviewEngine
import tv.own.owntv.player.PlaybackFailure
import tv.own.owntv.player.PlaybackKeepAwake
import tv.own.owntv.player.PlaybackKeepAwake.Activity

/**
 * PLAY-KEEPAWAKE-001 at the ViewModel: the real Live TV view model (the path Sports full screen uses too) with
 * stand-in engines that report to a real keep-awake policy the way their Koin attachments do (the engine's error
 * reaches the policy before the ViewModel reacts). An unattended ExoPlayer -> mpv fallback must never drop the flag;
 * a ladder that runs out must drop it at once. Synthetic channels only.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveKeepAwakeHandoffTest : ProfileTransitionFixture() {

    private val events = ArrayList<String>()
    private val keepAwake = PlaybackKeepAwake(now = { scope.testScheduler.currentTime }, log = { events += it })
    private fun offs() = events.count { it == "keep-awake off" }

    private val exoState = MutableStateFlow(LivePreviewEngine.State.IDLE)
    private val mpvError = MutableStateFlow<PlaybackFailure?>(null)
    private val mpvStarted = MutableStateFlow(false)
    private val mpvPicture = MutableStateFlow<String?>(null)
    private val failure = PlaybackFailure.StreamUnavailable(customUserAgentHint = false)

    override fun liveVm(): LiveViewModel = LiveViewModel(
        appContext = mockk(relaxed = true), channelDao = channelDao, categoryDao = categoryDao, favoriteDao = mockk(relaxed = true),
        historyDao = liveHistory, profileDao = profileDao, sourceDao = sourceDao, settings = settings,
        xtreamClient = mockk(relaxed = true), customize = customize, launcherIntegrationRepository = mockk(relaxed = true),
        epgDao = mockk(relaxed = true), epgSourceStore = mockk(relaxed = true), player = player, previewEngine = engine,
        forceMpvStore = enginePins, contentOrderDao = mockk(relaxed = true), customCategoryDao = mockk(relaxed = true),
        streamUrlResolver = portal, epgRepository = mockk(relaxed = true), externalPlayerLauncher = external,
        transitions = transitions, keepAwake = keepAwake,
    ).kept()

    @Before fun engines() {
        every { engine.state } returns exoState
        every { engine.error } returns MutableStateFlow(null)
        every { engine.errorInfo } returns MutableStateFlow(null)
        every { engine.play(any<String>(), any(), any(), any(), any(), any(), any()) } answers {
            started += "exo ${firstArg<String>()}"
            exoState.value = LivePreviewEngine.State.LOADING
            keepAwake.report("live", Activity.BUFFERING)
        }
        every { engine.stop() } answers { keepAwake.report("live", Activity.STOPPED) }
        every { player.error } returns mpvError
        every { player.mediaStarted } returns mpvStarted
        every { player.videoRes } returns mpvPicture
        every { player.isPlaying } returns MutableStateFlow(false)
        every {
            player.play(
                any<String>(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } answers {
            started += "mpv ${firstArg<String>()}"
            mpvError.value = null; mpvStarted.value = false; mpvPicture.value = null
            keepAwake.report("player", Activity.BUFFERING)
        }
    }

    private fun exoPlays() { exoState.value = LivePreviewEngine.State.PLAYING; keepAwake.report("live", Activity.ACTIVE); settle() }
    /** The engine's error reaches the policy first (its attachment), then the ViewModel's watcher sees ERROR. */
    private fun exoFails() {
        keepAwake.report("live", Activity.FAILED, mayHandOff = true)
        exoState.value = LivePreviewEngine.State.ERROR
        settle()
    }
    private fun mpvPlays() { mpvStarted.value = true; mpvPicture.value = "1920x1080"; keepAwake.report("player", Activity.ACTIVE); settle() }
    private fun mpvFails() { keepAwake.report("player", Activity.FAILED, mayHandOff = true); mpvError.value = failure; settle() }

    private fun tunedOnExo(): LiveViewModel {
        every { settings.liveEnginePreference } returns flowOf(EnginePreference.EXO_FIRST)
        answer(PARENT)
        val vm = liveVm()
        vm.ensurePlaying(bbc)
        elapse(1_000)
        assertEquals("exo ${bbc.streamUrl}", started.first())
        exoPlays()
        elapse(5 * 60_000L)
        assertTrue(keepAwake.keepOn.value)
        return vm
    }

    @Test fun `ExoPlayer fails mid-game and the ladder hands the channel to mpv - the flag never drops`() {
        tunedOnExo()
        exoFails()
        assertTrue(keepAwake.keepOn.value)
        elapse(2_000) // the detached handoff and the surface hand-off pause
        assertTrue("mpv took over: $started", started.any { it.startsWith("mpv ") })
        mpvPlays()
        elapse(60_000); keepAwake.progress("player"); keepAwake.tick()
        assertTrue(keepAwake.keepOn.value)
        assertEquals("no gap: $events", 0, offs())
        assertTrue(events.any { it.startsWith("keep-awake handoff started (live fallback to mpv") })
        assertTrue(events.any { it.startsWith("keep-awake handoff ended: player buffering") })
    }

    @Test fun `the ladder runs out - the error is on screen and the flag drops at once`() {
        tunedOnExo()
        exoFails()
        elapse(2_000)
        assertTrue(started.any { it.startsWith("mpv ") })
        mpvFails()
        assertFalse("released without waiting out a grace", keepAwake.keepOn.value)
        assertTrue(events.any { it.startsWith("automatic recovery gave up (live fallback ladder exhausted)") })
    }

    @Test fun `no log line names the channel or its stream`() {
        tunedOnExo()
        exoFails()
        elapse(2_000)
        mpvFails()
        assertFalse(events.any { it.contains(bbc.name) || it.contains("x.invalid") })
    }
}
