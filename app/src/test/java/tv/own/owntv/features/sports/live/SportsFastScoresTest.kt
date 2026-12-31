package tv.own.owntv.features.sports.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Fast Sports scores: the feed's own request scheduler (one league-day per budget token, at most two on the wire,
 * fair order with no starvation, each answer stored and announced at once) and the device-only update path to the
 * screen. Virtual time (kotlinx-coroutines-test), no network.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SportsFastScoresTest {
    private val sec = 1_000L
    private val min = 60 * sec
    private val hour = 60 * min
    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()

    @After fun tearDown() = SportsDeviceFeedRemote.reset()

    /** One team game per (id, startIso, statusName, state, homeScore), ESPN scoreboard shape. */
    private fun board(vararg games: Array<String>): String = games.joinToString(",", "{\"events\":[", "]}") { (id, start, name, state, hs) ->
        """{"id":"$id","date":"$start","competitions":[{"date":"$start","status":{"type":{"name":"$name","state":"$state","completed":${state == "post"}}},""" +
            """"competitors":[{"homeAway":"home","type":"team","score":"$hs","team":{"id":"h$id","displayName":"Home $id"}},""" +
            """{"homeAway":"away","type":"team","score":"3","team":{"id":"a$id","displayName":"Away $id"}}]}]}"""
    }

    private fun liveBoard() = board(arrayOf("1", "2026-12-08T14:30Z", "STATUS_IN_PROGRESS", "in", "7"))

    /** Records each request's start time; answers after [latencyMs] of virtual time. */
    private class Recording(val clock: () -> Long, val latencyMs: Long, var code: Int = 200, val body: (String) -> String) : EspnTransport {
        val urls = mutableListOf<String>()
        val at = mutableListOf<Long>()
        var open = 0
        var maxOpen = 0
        val openUrls = mutableSetOf<String>()
        var duplicates = 0
        override suspend fun get(url: String): EspnHttpResponse {
            urls += url; at += clock()
            if (!openUrls.add(url)) duplicates++
            open++; maxOpen = maxOf(maxOpen, open)
            try {
                delay(latencyMs)
            } finally {
                open--; openUrls.remove(url)
            }
            return EspnHttpResponse(code, null, if (code == 200) body(url) else "")
        }
    }

    private fun day(url: String) = url.substringAfter("dates=").take(8)
    private fun leagueOf(url: String) = EspnScoreboard.supportedLeagueIds.first {
        EspnScoreboard.url(EspnScoreboard.pathFor(it)!!, java.time.LocalDate.of(2026, 1, 1)).substringBefore("?") == url.substringBefore("?")
    }

    private val five = setOf("ncaaf", "ncaab", "nfl", "nba", "nhl")
    private val seven = five + setOf("wnba", "mlb")

    private class Rig(val t: Recording, val access: EspnAccess, val feed: EspnSportsStatusFeed, val clock: () -> Long)

    private fun TestScope.rig(
        start: String = "2026-12-08T15:00:00Z", // 10:00 ET: yesterday, today and tomorrow in the window
        focus: () -> Set<String> = { emptySet() },
        active: Set<String>? = five,
        config: SportsFeedConfig = SportsFeedConfig.DEFAULT,
        allowed: () -> Boolean = { true },
        visible: () -> Boolean = { true },
        paused: () -> Boolean = { false },
        live: Set<String> = emptySet(),
        latencyMs: Long = 400,
        authorizedForMs: () -> Long = { Long.MAX_VALUE },
        body: (String) -> String = { board() },
    ): Rig {
        val base = ms(start)
        val clock = { base + testScheduler.currentTime }
        val t = Recording(clock, latencyMs, body = body)
        val access = EspnAccess(EspnRequestBudget(6, 3, limits = { config.perMinute to config.burst }))
        val feed = EspnSportsStatusFeed(
            t, allowed, clock, { m, v, n -> config.intervalMs(m, v, n) }, focus, visible, access = access,
            active = { active }, config = { config }, scheduled = true, paused = paused, liveHint = { live },
            dispatcher = StandardTestDispatcher(testScheduler), authorizedForMs = authorizedForMs,
        )
        return Rig(t, access, feed, clock)
    }

    private fun TestScope.start(r: Rig): Job = backgroundScope.launch { r.feed.runScheduler() }

    private suspend fun Rig.read(leagues: Set<String> = five) =
        runCatching { feed.matches(leagues, clock() - 21 * hour, clock() + 51 * hour) }.getOrDefault(emptyList())

    // ---- scheduler ---------------------------------------------------------------------------------------------

    @Test fun readingNeverWaitsOnTheNetworkInScheduledMode() = runTest {
        val r = rig()
        r.read()
        assertTrue(r.t.urls.isEmpty())
    }

    @Test fun coldStartAsksEveryActiveLeaguesTodayFirstAndAnnouncesEachAnswer() = runTest {
        val r = rig(focus = { setOf("nfl") })
        r.read() // the screen's first read records what it needs
        val t0 = r.clock()
        start(r)
        advanceTimeBy(1 * sec); runCurrent()
        assertTrue("first answers within a second: ${r.t.urls.size}", r.t.urls.size >= 2 && r.feed.revision!!.value >= 1)
        advanceTimeBy(24 * sec); runCurrent()
        val first5 = r.t.urls.take(5)
        assertEquals(List(5) { "20261208" }, first5.map(::day)) // every active league's today first
        assertEquals("nfl", leagueOf(first5.first())) // the league on screen only breaks the tie
        assertEquals(five, first5.map(::leagueOf).toSet())
        assertTrue("today complete ${r.t.at[4] - t0} ms", r.t.at[4] - t0 <= 21 * sec) // 3 at once, then 1 per 10 s
        assertTrue(r.feed.revision!!.value >= 5) // one announcement per stored answer
        // then yesterday and tomorrow, progressively
        advanceTimeBy(3 * min); runCurrent()
        assertEquals(15, r.t.urls.map { leagueOf(it) to day(it) }.toSet().size)
    }

    @Test fun leaguesWithGamesUnderWayAreAskedFirst() = runTest {
        val r = rig(focus = { setOf("nfl") }, live = setOf("nhl", "ncaab"))
        r.read()
        start(r)
        advanceTimeBy(2 * sec); runCurrent()
        assertEquals(setOf("nhl", "ncaab"), r.t.urls.take(2).map(::leagueOf).toSet())
        assertEquals("nfl", leagueOf(r.t.urls[2])) // then the league on screen
    }

    @Test fun neverMoreThanTheBurstPlusSixInAnyMinuteAndTheBudgetIsUsed() = runTest {
        val r = rig(focus = { setOf("nba") }, active = null) { liveBoard() }
        r.read(seven)
        start(r)
        advanceTimeBy(20 * min); runCurrent()
        for (s in r.t.at) assertTrue(r.t.at.count { it in s until s + 60 * sec } <= 3 + 6)
        assertTrue(r.t.at.size <= 3 + 6 * 20)
        assertTrue("budget wasted: ${r.t.at.size}", r.t.at.size >= 6 * 20 - 6)
    }

    @Test fun atMostTwoOnTheWireAndNeverTheSameLeagueDayTwice() = runTest {
        val r = rig(latencyMs = 15 * sec) { liveBoard() }
        r.read()
        start(r)
        advanceTimeBy(10 * min); runCurrent()
        assertTrue(r.t.maxOpen <= EspnSportsStatusFeed.MAX_IN_FLIGHT)
        assertEquals(0, r.t.duplicates)
        assertTrue(r.t.urls.size > 10)
    }

    @Test fun noLeagueOrDayStarvesUnderHeavyLiveLoad() = runTest {
        // every league live and on screen: their todays alone would want 14 requests a minute
        val r = rig(focus = { seven }, active = null) { url -> if (day(url) == "20261208") liveBoard() else board() }
        r.read(seven)
        start(r)
        advanceTimeBy(12 * min); runCurrent()
        val asked = r.t.urls.map { leagueOf(it) to day(it) }.toSet()
        assertEquals("every league-day asked: $asked", 21, asked.size)
        // and live todays still refresh at a steady pace
        val todays = r.t.urls.filter { day(it) == "20261208" }.groupingBy(::leagueOf).eachCount()
        for (l in seven) assertTrue("$l: $todays", todays.getValue(l) >= 4)
    }

    @Test fun liveLeaguesRefreshAndUnfocusedLeaguesAreNotStarved() = runTest {
        val r = rig(focus = { setOf("nba") }) { url ->
            val live = url.contains("basketball/nba") || url.contains("hockey/nhl") || url.contains("college-football")
            if (live && day(url) == "20261208") liveBoard() else board()
        }
        r.read()
        start(r)
        advanceTimeBy(15 * min); runCurrent()
        val perLeagueToday = r.t.urls.filter { day(it) == "20261208" }.groupingBy(::leagueOf).eachCount()
        assertTrue("$perLeagueToday", perLeagueToday.getValue("nba") >= 15 * 2 - 4) // in view: every 30 s
        assertTrue("$perLeagueToday", perLeagueToday.getValue("nhl") >= 15 / 2 - 1) // live, not in view: every 2 min
        assertTrue("$perLeagueToday", perLeagueToday.getValue("ncaaf") >= 15 / 2 - 1)
        for (l in listOf("ncaab", "nfl")) assertTrue("$l starved", perLeagueToday.getValue(l) >= 1)
        assertEquals(15, r.t.urls.map { leagueOf(it) to day(it) }.toSet().count { it.first in five })
    }

    @Test fun afterAFullScreenGameTheLiveScoreOnScreenComesBeforeTheOverdueRest() = runTest {
        var visible = true
        val all = seven + setOf("epl", "laliga", "serie-a", "bundesliga", "ligue-1", "liga-mx")
        val r = rig(focus = { setOf("nhl") }, active = null, visible = { visible }) { url -> if (url.contains("hockey/nhl") && day(url) == "20261208") liveBoard() else board() }
        r.read(all)
        start(r)
        advanceTimeBy(3 * min); runCurrent()
        visible = false // a game plays full screen: nothing is asked, everything else is overdue afterwards
        advanceTimeBy(5 * min); runCurrent()
        val before = r.t.urls.size
        visible = true
        advanceTimeBy(65 * sec); runCurrent()
        val after = r.t.urls.drop(before).map { leagueOf(it) to day(it) }
        assertTrue("$after", ("nhl" to "20261208") in after.take(2))
        assertTrue("the score goes on refreshing: $after", after.count { it == "nhl" to "20261208" } >= 2)
        assertTrue("the rest goes on too: $after", after.count { it.first != "nhl" } >= after.size / 2)
        assertTrue("never two in a row", after.zipWithNext().none { (a, b) -> a == b })
    }

    @Test fun nothingIsAskedWhileHiddenUngrantedOrInFixtureMode() = runTest {
        var visible = false; var allowed = true; var paused = false
        val r = rig(visible = { visible }, allowed = { allowed }, paused = { paused })
        r.read()
        start(r)
        advanceTimeBy(min); runCurrent(); assertTrue(r.t.urls.isEmpty())
        visible = true; paused = true
        advanceTimeBy(min); runCurrent(); assertTrue(r.t.urls.isEmpty())
        paused = false; allowed = false
        advanceTimeBy(min); runCurrent(); assertTrue(r.t.urls.isEmpty())
        allowed = true
        advanceTimeBy(5 * sec); runCurrent(); assertTrue(r.t.urls.isNotEmpty())
    }

    @Test fun anOpenGameCenterKeepsATokenOnlyAfterTodaysLeaguesAreIn() = runTest {
        val r = rig()
        r.read()
        r.access.detailWanted(r.clock()) // the preview pane wanted a summary right away
        start(r)
        advanceTimeBy(25 * sec); runCurrent()
        assertEquals(5, r.t.urls.size) // initial loading of today ignores the reservation (3 + 1 + 1)
        r.access.detailWanted(r.clock())
        val before = r.t.urls.size
        advanceTimeBy(10 * sec); runCurrent()
        assertEquals(before, r.t.urls.size) // the one token that accrued is kept for the summary
        assertTrue(r.access.budget.tryTake(r.clock())) // and the summary gets it
    }

    /** Game Stats priority (owner 14 Dec 2026): a waiting viewer-requested summary holds every scoreboard request back. */
    @Test fun theScoreboardDefersWhileAViewerRequestedSummaryWaitsThenResumes() = runTest {
        val r = rig { liveBoard() }
        r.read()
        start(r)
        advanceTimeBy(3 * min); runCurrent() // today's leagues are in; live re-polls keep coming due
        r.access.beginInteractive()
        val before = r.t.urls.size
        advanceTimeBy(min); runCurrent()
        assertEquals("no scoreboard request while the summary waits", before, r.t.urls.size)
        assertTrue(r.access.budget.tryTake(r.clock())) // the summary gets the token
        r.access.endInteractive()
        advanceTimeBy(15 * sec); runCurrent()
        assertTrue("live-score sync resumes", r.t.urls.size > before)
    }

    @Test fun onceTodaysLeaguesAreInATokenIsAlwaysLeftForASummary() = runTest {
        val r = rig { liveBoard() }
        r.read()
        start(r)
        advanceTimeBy(3 * min); runCurrent()
        val before = r.t.urls.size
        repeat(40) {
            advanceTimeBy(7 * sec); runCurrent()
            assertEquals("a token is waiting for a summary", 0L, r.access.budget.millisUntilToken(r.clock()))
        }
        assertTrue("the scoreboard still polls: ${r.t.urls.size - before}", r.t.urls.size - before >= 20)
    }

    @Test fun refusalStopsEverythingAndDropsEveryAnswer() = runTest {
        val r = rig { liveBoard() }
        r.read()
        start(r)
        advanceTimeBy(5 * sec); runCurrent()
        assertTrue(r.read().isNotEmpty())
        r.t.code = 403
        advanceTimeBy(30 * sec); runCurrent()
        val asked = r.t.urls.size
        assertTrue(r.feed.refused)
        assertTrue(r.read().isEmpty()) // nothing device-derived left
        advanceTimeBy(10 * min); runCurrent()
        assertEquals(asked, r.t.urls.size) // no further request
    }

    @Test fun retryAfterIsHonoured() = runTest {
        val r = rig()
        r.read()
        r.t.code = 429
        start(r)
        advanceTimeBy(2 * sec); runCurrent()
        val asked = r.t.urls.size
        advanceTimeBy(4 * min); runCurrent() // the back-off is at least 5 minutes
        assertEquals(asked, r.t.urls.size)
        r.t.code = 200
        advanceTimeBy(2 * min); runCurrent()
        assertTrue(r.t.urls.size > asked)
    }

    @Test fun finishedDaysAreNotAskedAgainBeforeTheQuietInterval() = runTest {
        val r = rig(active = setOf("nfl")) { board(arrayOf("1", "2026-12-08T01:00Z", "STATUS_FINAL", "post", "21")) }
        r.read(setOf("nfl"))
        start(r)
        advanceTimeBy(50 * min); runCurrent()
        assertEquals(3, r.t.urls.size) // yesterday/today/tomorrow once each: finals only -> hourly correction check
        advanceTimeBy(15 * min); runCurrent()
        assertEquals(6, r.t.urls.size)
    }

    @Test fun anAnswerCancelledWhenSportsLeavesIsAskedAgainNextTime() = runTest {
        val r = rig(active = setOf("nfl"), latencyMs = 5 * sec)
        r.read(setOf("nfl"))
        val job = start(r)
        advanceTimeBy(1 * sec); runCurrent()
        val first = r.t.urls.toList()
        assertTrue(first.isNotEmpty())
        job.cancel() // Sports left the screen while the answers were on the wire
        advanceTimeBy(10 * sec); runCurrent()
        start(r)
        // today at once; the other day when the next token frees (Game Stats priority keeps one token in the bucket
        // once today is in)
        advanceTimeBy(12 * sec); runCurrent()
        assertTrue(r.t.urls.drop(first.size).containsAll(first.take(2)))
    }

    @Test fun remoteSettingsShapeTheOrderAndTheDays() = runTest {
        val c = SportsFeedConfig(leaguePriority = listOf("nhl", "ncaab"), includeTomorrow = false, includeYesterday = false)
        val r = rig(config = c)
        r.read()
        start(r)
        advanceTimeBy(5 * min); runCurrent()
        assertEquals(listOf("nhl", "ncaab"), r.t.urls.take(2).map(::leagueOf))
        assertEquals(setOf("20261208"), r.t.urls.map(::day).toSet())
    }

    @Test fun aLoweredRemoteRateSlowsTheScheduler() = runTest {
        val r = rig(config = SportsFeedConfig(perMinute = 2, burst = 1), active = null) { liveBoard() }
        r.read(seven)
        start(r)
        advanceTimeBy(10 * min); runCurrent()
        assertTrue("${r.t.urls.size}", r.t.urls.size <= 1 + 2 * 10)
    }

    // ---- device-only updates reach the screen ------------------------------------------------------------------

    private val t0 = ms("2026-12-08T15:00:00Z")

    private fun event(id: String, start: Long, updated: Long = t0 - 86_400_000L) = SportsEvent(
        id = id, leagueId = "nba", title = null, away = SportsTeam("a", "Away 1", null, null, null, null),
        home = SportsTeam("h", "Home 1", null, null, null, null), startTimeMs = start, status = SportsEventStatus.SCHEDULED,
        statusDetail = null, venueName = null, priority = 50, broadcasts = emptyList(), updatedAtMs = updated,
    )

    private class Api(val events: List<SportsEvent>) : SportsApi {
        var calls = 0
        val leagues = listOf(SportsLeague("nba", "NBA", "NBA", 1, "basketball", "team"))
        override suspend fun home(): SportsApiResult<SportsHomePayload> { calls++; return SportsApiResult.Success(SportsHomePayload(0, "c0", leagues, emptyList(), events)) }
        override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> { calls++; return SportsApiResult.Success(SportsEventsPayload("c1", emptyList())) }
        override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> { calls++; return SportsApiResult.Success(SportsEventsPayload("c0", emptyList())) }
    }

    /** A scheduled feed under test control: [result] changes with each "answer". */
    private class ScheduledFeed : SportsStatusFeed {
        var result: List<NativeSportsMatch>? = emptyList()
        val rev = kotlinx.coroutines.flow.MutableStateFlow(0L)
        override val revision get() = rev
        override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long) = result ?: throw java.io.IOException("dropped")
        fun answer(r: List<NativeSportsMatch>?) { result = r; rev.value++ }
    }

    private fun live(score: String, at: Long) = NativeSportsMatch(
        "1", "nba", t0 - 30 * min, NativeMatchState.IN, "Q2 1:00",
        NativeCompetitor("Home 1", null, null, score), NativeCompetitor("Away 1", null, null, "3"), updatedAtMs = at,
    )

    @Test fun aStoredAnswerReachesTheScreenAtOnceWithoutABackendRequest() = runBlocking {
        val api = Api(listOf(event("evt_1", t0 - 30 * min)))
        val feed = ScheduledFeed()
        var enabled = true
        var applied = 0
        val store = SportsLiveStore(
            api.withStatusOverlay(feed, enabled = { enabled }, clock = { t0 }, discover = { false }),
            onDeviceApplied = { applied += it }, clock = { t0 },
        )
        store.refresh()
        val calls = api.calls
        val cursor = (store.state.value as SportsLiveState.Content).slate.cursor
        feed.answer(listOf(live("14", t0)))
        assertFalse(store.applyDeviceUpdate())
        val e = (store.state.value as SportsLiveState.Content).slate.eventsById.getValue("evt_1")
        assertEquals(SportsEventStatus.LIVE, e.status); assertEquals("14", e.home!!.score)
        assertEquals(1, applied)
        assertEquals(calls, api.calls) // no backend request
        assertEquals(cursor, (store.state.value as SportsLiveState.Content).slate.cursor)
        // the next answer replaces it in place
        feed.answer(listOf(live("16", t0 + 1)))
        store.applyDeviceUpdate()
        assertEquals("16", (store.state.value as SportsLiveState.Content).slate.eventsById.getValue("evt_1").home!!.score)
        // an unchanged answer applies nothing (no recomposition)
        val before = store.state.value
        feed.answer(listOf(live("16", t0 + 1)))
        store.applyDeviceUpdate()
        assertTrue(before === store.state.value)
        // everything dropped (refusal): device data must leave the screen -> refresh now, the delta reloads /home
        feed.answer(null)
        assertTrue(store.applyDeviceUpdate())
        assertEquals(0L, store.millisUntilDue())
        // switched off remotely: the same
        feed.answer(listOf(live("18", t0 + 2))); store.refresh(); store.applyDeviceUpdate()
        enabled = false
        assertTrue(store.applyDeviceUpdate())
    }

    @Test fun aNewDeviceOnlyGameIsShownAtOnceWithoutABackendRequest() = runBlocking {
        val api = Api(listOf(event("evt_1", t0 - 30 * min)))
        val feed = ScheduledFeed()
        val store = SportsLiveStore(
            api.withStatusOverlay(feed, enabled = { true }, clock = { t0 }, discover = { true }),
            clock = { t0 },
        )
        store.refresh()
        val calls = api.calls
        val before = (store.state.value as SportsLiveState.Content).slate.eventsById.size
        val other = NativeSportsMatch(
            "2", "nba", t0 + 3 * hour, NativeMatchState.PRE, null,
            NativeCompetitor("Home 2", null, null, null), NativeCompetitor("Away 2", null, null, null), updatedAtMs = t0,
        )
        feed.answer(listOf(live("14", t0), other))
        assertFalse(store.applyDeviceUpdate())
        val after = (store.state.value as SportsLiveState.Content).slate.eventsById
        assertEquals(before + 1, after.size) // the game the backend lacks is on screen now
        assertTrue(after.values.any { it.home?.name == "Home 2" })
        assertEquals(calls, api.calls) // no backend request (no channel link yet)
    }

    @Test fun aGrantLapsingWithTheBackendUnreachableClearsTheScreenLocally() = runBlocking {
        val api = Api(listOf(event("evt_1", t0 - 30 * min)))
        val feed = ScheduledFeed()
        var granted = true
        val store = SportsLiveStore(
            api.withStatusOverlay(feed, enabled = { granted }, clock = { t0 }, discover = { true }),
            clock = { t0 },
        )
        store.refresh()
        val other = NativeSportsMatch(
            "2", "nba", t0 + 3 * hour, NativeMatchState.PRE, null,
            NativeCompetitor("Home 2", null, null, null), NativeCompetitor("Away 2", null, null, null), updatedAtMs = t0,
        )
        feed.answer(listOf(live("14", t0), other))
        store.applyDeviceUpdate()
        val shown = (store.state.value as SportsLiveState.Content).slate.eventsById
        assertEquals(SportsEventStatus.LIVE, shown.getValue("evt_1").status)
        assertTrue(shown.values.any { it.home?.name == "Home 2" })
        val calls = api.calls
        granted = false // lapsed; the backend cannot be reached
        feed.answer(null) // the feed dropped everything and announced it
        assertTrue(store.applyDeviceUpdate()) // refresh asked for too
        val after = (store.state.value as SportsLiveState.Content).slate.eventsById
        assertEquals(SportsEventStatus.SCHEDULED, after.getValue("evt_1").status) // the backend's own version
        assertEquals(null, after.getValue("evt_1").home!!.score)
        assertFalse(after.values.any { it.home?.name == "Home 2" }) // device-only game gone
        assertEquals(calls, api.calls) // done without the backend
        assertEquals(0L, store.millisUntilDue())
    }

    @Test fun theSchedulerDropsEverythingTheMomentTheGrantLapses() = runTest {
        val base = ms("2026-12-08T15:00:00Z")
        val until = base + 30 * sec // a grant that lapses at +30 s (no backend answer renews it)
        val now = { base + testScheduler.currentTime }
        val r = rig(allowed = { now() < until }, authorizedForMs = { until - now() }) { liveBoard() }
        r.read()
        start(r)
        advanceTimeBy(5 * sec); runCurrent()
        assertTrue(r.read().isNotEmpty())
        val rev = r.feed.revision!!.value
        advanceTimeBy(25 * sec + 10); runCurrent() // just past the lapse
        assertTrue(r.feed.revision!!.value > rev) // the screen is told at once
        assertTrue(r.read().isEmpty()) // and nothing ESPN-derived is served
        val asked = r.t.urls.size
        advanceTimeBy(5 * min); runCurrent()
        assertEquals(asked, r.t.urls.size)
    }

    @Test fun anAnswerInFlightWhenAuthorizationIsWithdrawnIsDiscarded() = runTest {
        var allowed = true
        val r = rig(allowed = { allowed }, latencyMs = 5 * sec) { liveBoard() }
        r.read()
        start(r)
        advanceTimeBy(1 * sec); runCurrent()
        assertTrue(r.t.open > 0) // requests on the wire
        allowed = false
        advanceTimeBy(10 * sec); runCurrent()
        val asked = r.t.urls.size
        allowed = true
        assertTrue(r.read().isEmpty()) // nothing that arrived after withdrawal was kept
        allowed = false
        advanceTimeBy(5 * min); runCurrent()
        assertEquals(asked, r.t.urls.size) // and nothing more is asked
    }

    // ---- wiring (source) -----------------------------------------------------------------------------------------

    private fun src(rel: String) = listOf(File("src/main/java/tv/own/owntv/$rel"), File("app/src/main/java/tv/own/owntv/$rel")).first { it.exists() }.readText()

    @Test fun theSchedulerRunsOnlyWhileSportsIsVisibleAndOffTheMainThread() {
        // 4.6.7: the screen's loop is the app-wide SportsLoader's one engine (Sports visible, or the background first fill).
        val vm = src("features/sports/live/SportsEventsViewModel.kt")
        assertTrue(vm.substringAfter("suspend fun runWhileVisible()").substringBefore("} finally {").contains("loader.runForeground()"))
        val loader = src("features/sports/live/SportsLoader.kt")
        val engine = loader.substringAfter("private suspend fun runEngine()").substringBefore("suspend fun retryNow()")
        assertTrue(engine.contains("launch { runScheduler() }"))
        assertTrue(loader.contains("private val runScheduler: suspend () -> Unit = SportsFeedWiring::runScheduler,"))
        // 4.6.6 MATCH-LATENCY: score answers and channel-match answers share one paced apply (never two passes at once).
        assertTrue(loader.contains("{ merge(SportsFeedWiring.revisions(), SportsFeedWiring.matchRevisions()) }"))
        assertTrue(engine.contains(".collectPaced(DEVICE_APPLY_MIN_SPACING_MS) { if (store.applyDeviceUpdate()) wake.trySend(Unit) }"))
        // The matching queue runs only while Sports is loading too, off the main thread.
        assertTrue(engine.contains("launch(start = CoroutineStart.UNDISPATCHED) { runMatcher() }"))
        assertTrue(src("features/sports/live/SportsMatchQueue.kt").contains("withContext(Dispatchers.Default) {"))
        val flags = src("features/sports/live/SportsFeedFlags.kt")
        assertTrue(flags.contains("scheduled = true"))
        assertTrue(flags.contains("paused = SportsFeedFlags::fixtures"))
        assertTrue(flags.contains("liveHint = { SportsFeedFocus.liveLeagues }"))
        val feed = src("features/sports/live/EspnSportsStatusFeed.kt")
        assertTrue(feed.contains("private val dispatcher: CoroutineDispatcher = Dispatchers.Default"))
        assertTrue(feed.contains("withContext(dispatcher) {"))
        assertFalse(flags.contains("dispatcher ="))
    }
}
