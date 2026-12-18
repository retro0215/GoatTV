package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Adaptive polling of the device-side ESPN feed: policy table, device budget, feed behaviour. No network. */
class EspnPollingPolicyTest {
    private val now = 1_800_000_000_000L
    private val min = 60_000L
    private val hour = 60 * min

    private fun m(state: NativeMatchState, startMs: Long) = NativeSportsMatch(
        providerEventId = "p$startMs$state", leagueSlug = "x", startTimeMs = startMs, state = state, detail = null,
        home = NativeCompetitor("A", null, null, null), away = NativeCompetitor("B", null, null, null), updatedAtMs = now,
    )

    private fun interval(vararg ms: NativeSportsMatch, inView: Boolean) = EspnPollingPolicy.intervalMs(ms.toList(), inView, now)

    // ---- policy table ------------------------------------------------------------------------------

    @Test fun liveLeague() {
        assertEquals(30_000L, interval(m(NativeMatchState.IN, now - hour), m(NativeMatchState.POST, now - 5 * hour), inView = true))
        assertEquals(120_000L, interval(m(NativeMatchState.IN, now - hour), inView = false))
        assertEquals(30_000L, interval(m(NativeMatchState.DELAYED, now - min), inView = true))
        assertEquals(30_000L, interval(m(NativeMatchState.PRE, now - 2 * min), inView = true)) // past its start: tip-off any moment
    }

    @Test fun startingSoonLaterAndQuiet() {
        assertEquals(60_000L, interval(m(NativeMatchState.PRE, now + 20 * min), inView = true))
        assertEquals(5 * min, interval(m(NativeMatchState.PRE, now + 20 * min), inView = false))
        assertEquals(15 * min, interval(m(NativeMatchState.PRE, now + 5 * hour), inView = true))
        assertEquals(30 * min, interval(m(NativeMatchState.PRE, now + 5 * hour), inView = false))
        assertEquals(hour, interval(m(NativeMatchState.POST, now - 3 * hour), inView = true))           // finished only
        assertEquals(hour, interval(m(NativeMatchState.PRE, now + 40 * hour), inView = false))          // nothing within 24 h
        assertEquals(hour, interval(m(NativeMatchState.PRE, now - 10 * hour), inView = true))           // stale PRE is not live
        assertEquals(hour, interval(m(NativeMatchState.POSTPONED, now + hour), inView = true))
        assertEquals(hour, EspnPollingPolicy.intervalMs(emptyList(), true, now))                         // no game: discovery only
    }

    @Test fun noAnswerYet() {
        assertEquals(20_000L, EspnPollingPolicy.intervalMs(null, true, now))
        assertEquals(60_000L, EspnPollingPolicy.intervalMs(null, false, now))
    }

    // ---- device budget ------------------------------------------------------------------------------

    @Test fun budgetIsSixAMinuteWithABurstOfThree() {
        val b = EspnRequestBudget(perMinute = 6, burst = 3)
        var t = now
        assertTrue(b.tryTake(t)); assertTrue(b.tryTake(t)); assertTrue(b.tryTake(t))
        assertFalse(b.tryTake(t))
        t += 9_999; assertFalse(b.tryTake(t))
        t += 1; assertTrue(b.tryTake(t)) // one token per 10 s
        // sustained: never more than 6 in any minute after the burst
        var taken = 0
        repeat(600) { t += 1_000; if (b.tryTake(t)) taken++ }
        assertEquals(60, taken) // 10 minutes -> 60
        t += 10 * min // idle: saves at most the burst
        assertEquals(3, (1..10).count { b.tryTake(t) })
    }

    // ---- the feed with adaptive polling ---------------------------------------------------------------

    private class Counting(val body: (String) -> String) : EspnTransport {
        val urls = mutableListOf<String>()
        override suspend fun get(url: String): EspnHttpResponse { urls += url; return EspnHttpResponse(200, null, body(url)) }
    }

    private fun saved(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/$name.json")) { name }.readText()

    @Test fun nothingIsRequestedWhileSportsIsNotOnScreen() = runBlocking {
        val t = Counting { saved("scoreboard_ncaab_2026-02-14") }
        var visible = false
        val f = EspnSportsStatusFeed(t, { true }, { now }, EspnPollingPolicy::intervalMs, { emptySet() }, { visible }, EspnRequestBudget())
        runCatching { f.matches(setOf("ncaab"), now - 18 * hour, now + 48 * hour) }
        assertTrue(t.urls.isEmpty())
        visible = true
        runCatching { f.matches(setOf("ncaab"), now - 18 * hour, now + 48 * hour) }
        assertEquals(3, t.urls.size) // the burst: today, yesterday, tomorrow
    }

    @Test fun everyTodayFirstAndTheBudgetCapsEveryRefresh() = runBlocking {
        val t = Counting { "{\"events\":[]}" }
        var clock = now
        val all = setOf("ncaaf", "ncaab", "nfl", "nba", "wnba", "nhl", "mlb")
        val f = EspnSportsStatusFeed(t, { true }, { clock }, EspnPollingPolicy::intervalMs, { setOf("nhl") }, { true }, EspnRequestBudget(6, 3))
        runCatching { f.matches(all, clock - 18 * hour, clock + 48 * hour) }
        assertEquals(3, t.urls.size) // burst of 3, not 21
        val today = EspnScoreboard.espnDay(clock).toString().replace("-", "")
        assertTrue(t.urls.all { day(it) == today }) // every league's today first (4.6.4: no focus dependency)
        assertTrue(t.urls.first().contains("hockey/nhl")) // the league in view only breaks the tie
        // 10 minutes of refreshes every 30 s: <= 3 + 6/min, and quiet leagues (no games) are not re-asked within the hour
        repeat(20) { clock += 30_000; runCatching { f.matches(all, clock - 18 * hour, clock + 48 * hour) } }
        assertTrue(t.urls.size <= 3 + 6 * 10)
        assertEquals(21, t.urls.size) // each league-day once: no games -> 60-min discovery interval
    }

    // ---- one request per ESPN day (ESPN rejects date ranges) ----------------------------------------------

    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()

    /** A minimal ESPN scoreboard body: one team game per (id, startIso, statusName, state, homeScore). */
    private fun board(vararg games: Array<String>): String = games.joinToString(",", "{\"events\":[", "]}") { (id, start, name, state, hs) ->
        """{"id":"$id","date":"$start","competitions":[{"date":"$start","status":{"type":{"name":"$name","state":"$state","completed":${state == "post"}}},""" +
            """"competitors":[{"homeAway":"home","type":"team","score":"$hs","team":{"id":"h$id","displayName":"Home $id"}},""" +
            """{"homeAway":"away","type":"team","score":"3","team":{"id":"a$id","displayName":"Away $id"}}]}]}"""
    }

    private fun day(url: String) = url.substringAfter("dates=").take(8)

    @Test fun onlyTheDayWithALiveGamePollsAtTheLiveRate() = runBlocking {
        var clock = ms("2026-12-06T20:00:00Z") // 15:00 ET Sunday
        val t = Counting { url ->
            when (day(url)) {
                "20261206" -> board(arrayOf("1", "2026-12-06T18:00Z", "STATUS_IN_PROGRESS", "in", "14"))
                "20261205" -> board(arrayOf("2", "2026-12-06T01:00Z", "STATUS_FINAL", "post", "21")) // 20:00 ET 5 Dec
                else -> board() // tomorrow: nothing scheduled
            }
        }
        val f = EspnSportsStatusFeed(t, { true }, { clock }, EspnPollingPolicy::intervalMs, { setOf("nfl") }, { true }, EspnRequestBudget(6, 3))
        val window = { clock - 21 * hour to clock + 51 * hour }
        val first = f.matches(setOf("nfl"), window().first, window().second)
        assertEquals(listOf("20261206", "20261207", "20261205"), t.urls.map(::day)) // today first, then upcoming (4.6.7)
        assertEquals(setOf("1", "2"), first.map { it.providerEventId }.toSet())
        repeat(10) { clock += 30_000; f.matches(setOf("nfl"), window().first, window().second) } // 5 minutes
        val perDay = t.urls.groupingBy(::day).eachCount()
        assertEquals(11, perDay["20261206"]) // live day: every 30 s in view
        assertEquals(1, perDay["20261205"])  // finals only: hourly discovery
        assertEquals(1, perDay["20261207"])  // nothing scheduled: hourly discovery
        // the finished game from yesterday stays on screen between its (hourly) requests
        assertTrue(f.matches(setOf("nfl"), window().first, window().second).any { it.providerEventId == "2" && it.home.score == "21" })
    }

    @Test fun aGameListedOnTwoDaysIsReturnedOnce() = runBlocking {
        val now = ms("2026-12-07T04:30:00Z") // 23:30 ET 6 Dec: a late game shows on 6 and 7 Dec boards
        val t = Counting { url ->
            when (day(url)) {
                "20261206" -> board(arrayOf("9", "2026-12-07T03:00Z", "STATUS_IN_PROGRESS", "in", "70"))
                "20261207" -> board(arrayOf("9", "2026-12-07T03:00Z", "STATUS_IN_PROGRESS", "in", "70"), arrayOf("10", "2026-12-07T18:00Z", "STATUS_SCHEDULED", "pre", "0"))
                else -> board()
            }
        }
        val f = EspnSportsStatusFeed(t, { true }, { now }, EspnPollingPolicy::intervalMs, { emptySet() }, { true }, EspnRequestBudget.Unlimited)
        val out = f.matches(setOf("nba"), now - 21 * hour, now + 51 * hour)
        assertEquals(setOf("9", "10"), out.map { it.providerEventId }.toSet())
        assertEquals(1, out.count { it.providerEventId == "9" })
        assertEquals(listOf("20261206", "20261207"), t.urls.map(::day)) // 23:30 ET: the window no longer reaches 5 Dec
        assertEquals(t.urls.size, t.urls.toSet().size) // no duplicate request
    }

    @Test fun easternMidnightMovesTheDaysAsked() = runBlocking {
        var clock = ms("2026-12-07T04:59:40Z") // 23:59:40 ET, 6 Dec
        val t = Counting { board() }
        val f = EspnSportsStatusFeed(t, { true }, { clock }) // fixed 20 s interval, unlimited budget
        f.matches(setOf("nhl"), clock - 21 * hour, clock + 51 * hour)
        assertEquals(listOf("20261206", "20261207"), t.urls.map(::day))
        clock += 30_000 // 00:00:10 ET, 7 Dec: 7 Dec is today, 6 Dec yesterday, 8 Dec newly asked
        f.matches(setOf("nhl"), clock - 21 * hour, clock + 51 * hour)
        // today, then the newly needed tomorrow, then yesterday's re-poll (a never-asked day comes before a re-poll)
        assertEquals(listOf("20261207", "20261208", "20261206"), t.urls.drop(2).map(::day))
    }

    @Test fun everyDayRequestCountsAgainstTheSixPerMinuteBudget() = runBlocking {
        var clock = ms("2026-12-06T20:00:00Z")
        val t = Counting { board(arrayOf("1", "2026-12-06T19:30Z", "STATUS_IN_PROGRESS", "in", "7")) } // all days "live"
        val all = setOf("ncaaf", "ncaab", "nfl", "nba", "wnba", "nhl", "mlb")
        val f = EspnSportsStatusFeed(t, { true }, { clock }, EspnPollingPolicy::intervalMs, { setOf("nba") }, { true }, EspnRequestBudget(6, 3))
        val stamps = mutableListOf<Long>()
        repeat(120) { // 20 minutes, a refresh every 10 s
            val before = t.urls.size
            runCatching { f.matches(all, clock - 21 * hour, clock + 51 * hour) }
            repeat(t.urls.size - before) { stamps += clock }
            clock += 10_000
        }
        // any 60 s window: at most the burst plus 6
        for (s in stamps) assertTrue(stamps.count { it in s until s + 60_000 } <= 3 + 6)
        assertTrue(stamps.size <= 3 + 6 * 20)
        assertTrue(t.urls.first().contains("basketball/nba")) // league in view first
    }

    // ---- wiring (source check; build gates are off in unit-test builds) -------------------------------------

    @Test fun productionWiringUsesTheAdaptivePolicy() {
        val flags = File("src/main/java/tv/own/owntv/features/sports/live/SportsFeedFlags.kt").readText()
        assertTrue(flags.contains("interval = { m, v, now -> SportsDeviceFeedRemote.config().intervalMs(m, v, now) }"))
        // 4.6.7: Sports on screen, or the background first fill (SportsLoader) while no video plays.
        assertTrue(flags.contains("visible = SportsFeedFocus::loading,"))
        val focus = File("src/main/java/tv/own/owntv/features/sports/live/EspnPollingPolicy.kt").readText()
        assertTrue(focus.contains("fun loading(): Boolean = visible || background"))
        // The ceiling is fixed in code; the grant's settings can only lower it.
        assertTrue(flags.contains("budget = EspnRequestBudget(perMinute = 6, burst = 3, limits = ::remoteLimits)"))
        val vm = File("src/main/java/tv/own/owntv/features/sports/live/SportsEventsViewModel.kt").readText()
        assertTrue(vm.contains("SportsFeedFocus.visible = true") && vm.contains("SportsFeedFocus.visible = false"))
        assertTrue(vm.indexOf("SportsFeedFocus.visible = false") > vm.indexOf("} finally {"))
    }

    // ---- fair priority across leagues (Phase A) -------------------------------------------------------------

    private val seven = setOf("ncaaf", "ncaab", "nfl", "nba", "wnba", "nhl", "mlb")
    private fun leagueOf(url: String) = EspnScoreboard.supportedLeagueIds.first { EspnScoreboard.url(EspnScoreboard.pathFor(it)!!, java.time.LocalDate.of(2026, 1, 1)).substringBefore("?") == url.substringBefore("?") }

    @Test fun everyTodayFirstActiveBeforeInactiveThenRecentFinals() = runBlocking {
        var clock = ms("2026-12-06T10:30:00Z") // 05:30 ET: today, yesterday and tomorrow in the window
        val t = Counting { board() }
        var populating = true
        val active = setOf("ncaaf", "ncaab", "nfl", "nba", "nhl") // wnba, mlb: off season (no backend games)
        val f = EspnSportsStatusFeed(t, { true }, { clock }, EspnPollingPolicy::intervalMs, { setOf("nhl") }, { true },
            EspnRequestBudget(6, 3), active = { active }, onPopulating = { populating = it })
        val asked = mutableListOf<String>()
        repeat(8) { // a refresh every 30 s (the store's fast cadence while filling)
            val before = t.urls.size
            runCatching { f.matches(seven, clock - 21 * hour, clock + 51 * hour) }
            asked += t.urls.drop(before).map(::leagueOf)
            clock += 30_000
        }
        assertEquals("nhl", asked.first()) // the league in view breaks the tie...
        assertEquals(active, asked.take(5).toSet()) // ...every active league's today comes first...
        // ...4.6.5 (owner 14 Dec 2026): then the off-season US leagues' today (the backend may simply be down), before
        // any yesterday / tomorrow
        assertEquals(setOf("wnba", "mlb"), asked.subList(5, 7).toSet())
        assertEquals(21, asked.size) // 7 leagues x 3 days within 4 minutes (8 refreshes x 3), each once
        seven.forEach { assertEquals(it, 3, asked.count { a -> a == it }) } // yesterday, today, tomorrow: once each
        assertTrue(asked.size <= 3 + 6 * 4)
        assertFalse(populating) // every active league-day asked once
    }

    @Test fun populatingStaysOnUntilEveryActiveLeagueDayWasAsked() = runBlocking {
        val clock = ms("2026-12-06T10:30:00Z")
        val t = Counting { board() }
        var populating: Boolean? = null
        val f = EspnSportsStatusFeed(t, { true }, { clock }, EspnPollingPolicy::intervalMs, { emptySet() }, { true },
            EspnRequestBudget(6, 3), active = { setOf("nba", "nhl") }, onPopulating = { populating = it })
        runCatching { f.matches(setOf("nba", "nhl"), clock - 21 * hour, clock + 51 * hour) }
        assertEquals(3, t.urls.size)
        assertEquals(true, populating) // 3 of 6 active league-days asked
    }

    @Test fun inactiveLeaguesAreAskedAtMostHourly() = runBlocking {
        var clock = ms("2026-12-06T10:30:00Z")
        val t = Counting { board() }
        val f = EspnSportsStatusFeed(t, { true }, { clock }, EspnPollingPolicy::intervalMs, { emptySet() }, { true },
            EspnRequestBudget.Unlimited, active = { emptySet() })
        f.matches(setOf("mlb"), clock - 21 * hour, clock + 51 * hour)
        assertEquals(3, t.urls.size) // discovery: each day once
        repeat(10) { clock += 5 * min; f.matches(setOf("mlb"), clock - 21 * hour, clock + 51 * hour) } // 50 minutes
        assertEquals(3, t.urls.size)
        clock += 11 * min
        f.matches(setOf("mlb"), clock - 21 * hour, clock + 51 * hour)
        assertTrue(t.urls.size > 3)
    }

    @Test fun aNeverAskedTodayGoesBeforeALiveRePollWhichTakesTheNextToken() = runBlocking {
        var clock = ms("2026-12-06T20:00:00Z")
        val t = Counting { url ->
            if ("nba" in url && day(url) == "20261206") board(arrayOf("1", "2026-12-06T19:30Z", "STATUS_IN_PROGRESS", "in", "50")) else board()
        }
        val budget = EspnRequestBudget(6, 3)
        val f = EspnSportsStatusFeed(t, { true }, { clock }, EspnPollingPolicy::intervalMs, { emptySet() }, { true }, budget, active = { null })
        runCatching { f.matches(setOf("nba"), clock - 21 * hour, clock + 51 * hour) } // nba: 3 days, live today
        clock += 2 * min // live (not in view) is due every 2 min; a new league appears; budget refilled to 3
        repeat(2) { budget.tryTake(clock) } // only ONE token left this refresh
        val before = t.urls.size
        runCatching { f.matches(setOf("nba", "nhl"), clock - 21 * hour, clock + 51 * hour) }
        val now = t.urls.drop(before)
        assertEquals(1, now.size)
        // 4.6.4: a league whose today was never asked gets it first (one request), the live re-poll the next token
        assertTrue(now.single().contains("hockey/nhl") && day(now.single()) == "20261206")
        clock += 10_000
        runCatching { f.matches(setOf("nba", "nhl"), clock - 21 * hour, clock + 51 * hour) }
        val next = t.urls.drop(before + 1)
        assertEquals(1, next.size)
        assertTrue(next.single().contains("basketball/nba") && day(next.single()) == "20261206")
    }
}
