package tv.own.owntv.features.sports.live

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * 4.6.7 Sports background initialization (owner 18 Dec 2026): [SportsLoader] starts Sports' first fill after the main
 * screen is ready, keeps one engine for the screen and the background, waits during playback without restarting,
 * and stops once the first fill is done. Virtual time; the engine's parts are fakes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SportsLoaderTest {
    private val second = 1_000L
    private val minute = 60 * second

    @Before fun setUp() = SportsFeedFocus.reset()
    @After fun tearDown() = SportsFeedFocus.reset()

    /** The engine's parts, counted. */
    private inner class Rig(scope: TestScope) {
        var playing = false
        var fillPending = true
        var matchPending = false
        var network = true
        var homeCalls = 0
        var eventsCalls = 0
        var onHome: () -> Unit = {}
        var serverDown = false
        var schedulerStarts = 0
        var schedulerStops = 0
        var matcherStarts = 0
        var flushes = 0
        val lines = mutableListOf<String>()
        private val api = object : SportsApi {
            override suspend fun home(): SportsApiResult<SportsHomePayload> {
                homeCalls++
                onHome()
                if (serverDown) return SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK)
                return SportsApiResult.Success(SportsHomePayload(0L, "c0", emptyList(), emptyList(), emptyList()))
            }
            override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> {
                eventsCalls++
                onHome()
                if (serverDown) return SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK)
                return SportsApiResult.Success(SportsEventsPayload("c1", emptyList()))
            }
            override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long) = SportsApiResult.Success(SportsEventsPayload("c0", emptyList()))
        }
        val store = SportsLiveStore(api, clock = { scope.testScheduler.currentTime })
        val loader = SportsLoader(
            store = store,
            scope = scope.backgroundScope,
            isOnline = emptyFlow(),
            playbackActive = { playing },
            clock = { scope.testScheduler.currentTime },
            network = { network },
            fixtures = { false },
            feedFillPending = { fillPending },
            matchFirstPassPending = { matchPending },
            runScheduler = { schedulerStarts++; try { awaitCancellation() } finally { schedulerStops++ } },
            runMatcher = { matcherStarts++; awaitCancellation() },
            revisions = { emptyFlow() },
            flushFeed = { flushes++ },
            log = { lines += it },
        )
    }

    @Test fun nothingRunsForAProfileWithoutSports() = runTest {
        val r = Rig(this)
        r.loader.runBackground(sportsShown = false)
        advanceTimeBy(10 * minute); runCurrent()
        assertEquals(0, r.schedulerStarts)
        assertEquals(0, r.homeCalls)
    }

    @Test fun startsAfterTheMainScreenSettles_loadsInTheBackground_thenStopsForGood() = runTest {
        val r = Rig(this)
        val job = backgroundScope.launch { r.loader.runBackground(sportsShown = true) }
        advanceTimeBy(SportsLoader.START_DELAY_MS - 1); runCurrent()
        assertEquals("nothing competes with the first screen", 0, r.schedulerStarts)
        assertEquals(0, r.homeCalls)
        advanceTimeBy(2 * second); runCurrent()
        assertEquals(1, r.schedulerStarts)
        assertEquals(1, r.matcherStarts)
        assertTrue("background loading on", SportsFeedFocus.background && SportsFeedFocus.loading())
        assertEquals("the backend slate is loaded at once", 1, r.homeCalls)
        // The first fill finishes: the engine stops and nothing polls outside Sports any more.
        advanceTimeBy(2 * minute); runCurrent()
        assertFalse(job.isCompleted)
        r.fillPending = false
        advanceTimeBy(SportsLoader.TICK_MS + SportsLoader.SETTLE_MS + second); runCurrent()
        assertTrue(job.isCompleted)
        assertTrue(r.loader.fillDone)
        assertEquals(1, r.schedulerStops)
        assertFalse(SportsFeedFocus.loading())
        // Back from the background later: no second fill in this process.
        r.loader.runBackground(sportsShown = true, startDelayMs = 0)
        assertEquals(1, r.schedulerStarts)
    }

    @Test fun channelMatchingOfTheFirstGamesIsPartOfTheFill() = runTest {
        val r = Rig(this)
        r.fillPending = false
        r.matchPending = true
        val job = backgroundScope.launch { r.loader.runBackground(sportsShown = true, startDelayMs = 0) }
        advanceTimeBy(30 * second); runCurrent()
        assertFalse(job.isCompleted)
        r.matchPending = false
        advanceTimeBy(10 * second); runCurrent()
        assertTrue(job.isCompleted)
    }

    @Test fun withoutADeviceFeedGrantOnlyTheBackendSlateIsLoaded() = runTest {
        val r = Rig(this)
        r.network = false
        val job = backgroundScope.launch { r.loader.runBackground(sportsShown = true, startDelayMs = 0) }
        advanceTimeBy(10 * second); runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(1, r.homeCalls)
        assertTrue(r.loader.fillDone)
    }

    @Test fun playbackPausesWithoutRestarting_andResumesAfterAQuietSpell() = runTest {
        val r = Rig(this)
        backgroundScope.launch { r.loader.runBackground(sportsShown = true, startDelayMs = 0) }
        advanceTimeBy(5 * second); runCurrent()
        assertTrue(SportsFeedFocus.background)
        r.playing = true
        advanceTimeBy(2 * second); runCurrent()
        assertFalse("no device request while a video plays", SportsFeedFocus.loading())
        assertEquals("unsaved answers go to disk when the pause starts", 1, r.flushes)
        val homeBefore = r.homeCalls
        advanceTimeBy(30 * minute); runCurrent()
        assertEquals("no backend refresh during playback either", homeBefore, r.homeCalls)
        assertEquals("the engine waits; it is never cancelled or restarted", 1, r.schedulerStarts)
        assertEquals(0, r.schedulerStops)
        // Playback stops: channel zapping is not quiet, so it goes on only after RESUME_QUIET_MS.
        r.playing = false
        advanceTimeBy(SportsLoader.RESUME_QUIET_MS - 2 * second); runCurrent()
        assertFalse(SportsFeedFocus.background)
        advanceTimeBy(3 * second); runCurrent()
        assertTrue(SportsFeedFocus.background)
        assertEquals(1, r.schedulerStarts)
        assertEquals(1, r.flushes)
    }

    /** onn, 18 Dec 2026: a 2-minute playback let the device-feed grant lapse; the fill must not end on that. */
    @Test fun aGrantThatLapsedDuringPlaybackDoesNotEndTheFill_theRenewingRefreshDecides() = runTest {
        val r = Rig(this)
        val job = backgroundScope.launch { r.loader.runBackground(sportsShown = true, startDelayMs = 0) }
        advanceTimeBy(5 * second); runCurrent()
        r.playing = true
        advanceTimeBy(3 * minute); runCurrent()
        r.network = false // the grant lapsed while nothing refreshed
        r.playing = false
        // The first check after the resume would see "no grant": it must wait for the refresh that renews it.
        val homeBefore = r.homeCalls
        var renewedFirst = true
        r.onHome = { if (job.isCompleted) renewedFirst = false; r.network = true }
        advanceTimeBy(SportsLoader.RESUME_QUIET_MS + 2 * second); runCurrent()
        assertFalse("no grant yet, but no refresh since the pause either: not judged", job.isCompleted)
        // The store's next refresh (here its idle schedule; in production the grant renewal makes it due at once).
        advanceTimeBy(3 * minute); runCurrent()
        assertTrue("a refresh renewed the grant", r.homeCalls > homeBefore || r.eventsCalls > 0)
        assertTrue(renewedFirst)
        assertFalse("still filling: nothing was asked during the pause", job.isCompleted)
        r.fillPending = false
        advanceTimeBy(10 * second); runCurrent()
        assertTrue(job.isCompleted)
        assertTrue(r.lines.any { it.startsWith("background end reason=done") })
    }

    @Test fun aFailedRefreshAfterPlaybackDoesNotEndTheFill() = runTest {
        val r = Rig(this)
        val job = backgroundScope.launch { r.loader.runBackground(sportsShown = true, startDelayMs = 0) }
        advanceTimeBy(5 * second); runCurrent()
        r.playing = true
        advanceTimeBy(3 * minute); runCurrent()
        r.network = false; r.serverDown = true; r.playing = false
        val before = r.homeCalls + r.eventsCalls
        advanceTimeBy(5 * minute); runCurrent()
        assertTrue("it tried", r.homeCalls + r.eventsCalls > before)
        assertFalse("a failed refresh says nothing about the grant", job.isCompleted)
        r.serverDown = false; r.network = true; r.fillPending = false
        advanceTimeBy(12 * minute); runCurrent()
        assertTrue(job.isCompleted)
    }

    @Test fun aVideoAlreadyPlayingWhenItWouldStartKeepsItWaiting() = runTest {
        val r = Rig(this)
        r.playing = true
        backgroundScope.launch { r.loader.runBackground(sportsShown = true, startDelayMs = 0) }
        advanceTimeBy(minute); runCurrent()
        assertFalse(SportsFeedFocus.loading())
        assertEquals(0, r.homeCalls)
    }

    @Test fun openingSportsCarriesTheFillOnWithOneEngine_andLeavingSportsAfterwardStopsIt() = runTest {
        val r = Rig(this)
        val bg = backgroundScope.launch { r.loader.runBackground(sportsShown = true, startDelayMs = 0) }
        advanceTimeBy(5 * second); runCurrent()
        assertEquals(1, r.schedulerStarts)
        SportsFeedFocus.visible = true
        val fg = backgroundScope.launch { r.loader.runForeground() }
        advanceTimeBy(5 * second); runCurrent()
        assertEquals("no second engine, no restart", 1, r.schedulerStarts)
        // Sports' own small preview plays: the background part waits, the screen keeps loading (live scores).
        r.playing = true
        advanceTimeBy(5 * second); runCurrent()
        assertTrue(SportsFeedFocus.loading())
        assertEquals(1, r.schedulerStarts)
        r.playing = false
        // The fill ends while Sports is on screen: the engine keeps running for the screen.
        r.fillPending = false
        advanceTimeBy(SportsLoader.RESUME_QUIET_MS + SportsLoader.SETTLE_MS + 3 * second); runCurrent()
        assertTrue(bg.isCompleted)
        assertEquals(0, r.schedulerStops)
        fg.cancel(); SportsFeedFocus.visible = false
        runCurrent()
        assertEquals(1, r.schedulerStops)
    }

    @Test fun theFillHasATimeLimitThatPlaybackPausesDoNotUse() = runTest {
        val r = Rig(this)
        val job = backgroundScope.launch { r.loader.runBackground(sportsShown = true, startDelayMs = 0) }
        advanceTimeBy(10 * minute); runCurrent()
        r.playing = true
        advanceTimeBy(60 * minute); runCurrent()
        assertFalse("an hour of playback is not loading time", job.isCompleted)
        r.playing = false
        advanceTimeBy(SportsLoader.MAX_BACKGROUND_MS - 10 * minute + SportsLoader.RESUME_QUIET_MS + SportsLoader.SETTLE_MS + 5 * second); runCurrent()
        assertTrue(job.isCompleted)
        assertTrue(r.lines.any { it.startsWith("background end reason=cap") })
        assertEquals(1, r.schedulerStops)
    }

    @Test fun theAppGoingToTheBackgroundStopsTheEngine_andAStartLaterGoesOn() = runTest {
        val r = Rig(this)
        val first = backgroundScope.launch { r.loader.runBackground(sportsShown = true, startDelayMs = 0) }
        advanceTimeBy(5 * second); runCurrent()
        first.cancel(); runCurrent() // the app stopped (the shell's repeatOnLifecycle)
        assertEquals(1, r.schedulerStops)
        assertFalse(SportsFeedFocus.loading())
        assertFalse(r.loader.fillDone)
        backgroundScope.launch { r.loader.runBackground(sportsShown = true, startDelayMs = 0) }
        advanceTimeBy(5 * second); runCurrent()
        assertEquals(2, r.schedulerStarts)
        assertTrue(SportsFeedFocus.background)
    }

    @Test fun retryFromTheScreenRefreshesOnlyAfterAFailure() = runTest {
        val r = Rig(this)
        val done = CompletableDeferred<Unit>()
        backgroundScope.launch { r.loader.retryNow(); done.complete(Unit) }
        runCurrent()
        assertTrue(done.isCompleted)
        assertEquals("nothing failed: no extra request", 0, r.homeCalls)
    }

    // ---- wiring (source checks: Android lifecycle and DI are not unit-testable here) ----

    private fun src(path: String) = File("src/main/java/tv/own/owntv/$path").let { if (it.exists()) it else File("app/" + it.path) }.readText()

    @Test fun wiring_mainScreenStartsTheFill_screenUsesTheSameEngine_playbackIsWatched() {
        val shell = src("features/shell/OwnTVShell.kt")
        val start = shell.substringAfter("val sportsShown = MainSection.SPORTS in visibleSections").substringBefore("\n    }\n")
        assertTrue(start.contains("repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED)"))
        // After the start delay, built off the main thread, then the fill: nothing of it is part of startup.
        assertTrue(start.indexOf("delay(tv.own.owntv.features.sports.live.SportsLoader.START_DELAY_MS)") in 0 until start.indexOf("withContext(kotlinx.coroutines.Dispatchers.Default)"))
        assertTrue(start.contains("sportsLoader.runBackground(sportsShown = true, startDelayMs = 0)"))
        val di = src("di/DataModule.kt")
        assertTrue(di.contains("playbackActive = tv.own.owntv.player.PlaybackActivity::activeNow,"))
        assertTrue(src("features/sports/live/SportsEventsViewModel.kt").contains("loader.runForeground()"))
        // Every video source outside the app-wide engines holds playback while it runs.
        assertTrue(src("features/multiscreen/MultiscreenScreen.kt").contains("tv.own.owntv.player.PlaybackActivityHold()"))
        assertTrue(src("ui/components/TrailerPlayerScreen.kt").contains("tv.own.owntv.player.PlaybackActivityHold()"))
        assertTrue(src("features/home/HomeScreen.kt").contains("tv.own.owntv.player.PlaybackActivityHold()"))
        val rooms = src("features/rooms/RoomPlayback.kt")
        assertTrue(rooms.contains("activity.set(true)") && rooms.contains("activity.set(false)"))
        // The same 6 per minute, burst 3 ESPN budget for every mode.
        assertTrue(src("features/sports/live/SportsFeedFlags.kt").contains("EspnRequestBudget(perMinute = 6, burst = 3, limits = ::remoteLimits)"))
    }
}
