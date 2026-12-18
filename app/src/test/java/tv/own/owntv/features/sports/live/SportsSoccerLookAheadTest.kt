package tv.own.owntv.features.sports.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * SOC-LOOKAHEAD-001 (onn, 15 Dec 2026): for a soccer competition with no backend games the device feed asked ESPN for
 * TODAY only, so on a day without fixtures the Soccer row stayed empty although fixtures were days away. The feed now
 * reads the competition's ESPN match-day calendar and asks the next match days within 13 days (lowest priority, inside
 * the shared budget, remotely tunable). Recorded ESPN answers only (sports/espn/backend: genuine eng.1 / por.1 /
 * fifa.friendly / concacaf.champions captures); fixtures on future days are derived from them. No network.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SportsSoccerLookAheadTest {
    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()
    private val minute = 60_000L
    private val hour = 60 * minute

    private fun res(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/$name")) { name }.readText()

    private val epl = res("backend/soccer_epl_matchday_final.json")
    private val por = res("backend/soccer_por_matchday_final.json")

    /** Tuesday 15 Dec 2026, 10 AM US/Eastern: neither eng.1 nor por.1 plays today (their calendars, captured). */
    private val now0 = ms("2026-12-15T15:00:00Z")

    /** [recorded] with its events moved to [day] (8 PM UTC kick-off, scheduled), or with no events at all. */
    private fun board(recorded: String, day: String?): String {
        val root = JSONObject(recorded)
        val src = root.getJSONArray("events")
        val events = JSONArray()
        if (day != null) for (i in 0 until src.length()) {
            val e = JSONObject(src.getJSONObject(i).toString())
            val at = "${day}T20:00Z"
            e.put("id", "9${day.replace("-", "")}$i").put("date", at)
            val c = e.getJSONArray("competitions").getJSONObject(0)
            c.put("date", at).put("status", JSONObject().put("type", JSONObject().put("name", "STATUS_SCHEDULED").put("state", "pre").put("completed", false)))
            events.put(e)
        }
        return root.put("events", events).toString()
    }

    /** ESPN stand-in: soccer days listed in [fixtures] get games, every other day none; any other league an empty board. */
    private class Espn(val recorded: Map<String, String>, val fixtures: Map<String, Set<String>>, val build: (String, String?) -> String) : EspnTransport {
        val asked = mutableListOf<String>() // "<code> <yyyyMMdd>"
        var code: (String, String) -> Int = { _, _ -> 200 }
        override suspend fun get(url: String): EspnHttpResponse {
            val league = url.substringAfter("/sports/").substringBefore("/scoreboard")
            val d = url.substringAfter("dates=").take(8)
            asked += "$league $d"
            val c = code(league, d)
            if (c != 200) return EspnHttpResponse(c, if (c == 429) 600 else null, "")
            val code = league.substringAfter("soccer/", "")
            val body = recorded[code] ?: return EspnHttpResponse(200, null, "{\"events\":[]}")
            val iso = "${d.take(4)}-${d.substring(4, 6)}-${d.substring(6)}"
            return EspnHttpResponse(200, null, build(body, iso.takeIf { it in fixtures[code].orEmpty() }))
        }
        fun days(code: String) = asked.filter { it.startsWith("soccer/$code ") }.map { it.substringAfter(' ') }
    }

    private fun espn(fixtures: Map<String, Set<String>> = mapOf("eng.1" to setOf("2026-12-19", "2026-12-26", "2026-12-27", "2026-12-29"), "por.1" to setOf("2026-12-20", "2026-12-27"))) =
        Espn(mapOf("eng.1" to epl, "por.1" to por), fixtures, ::board)

    /** The overlay's window for soccer: finals 31 h back, fixtures 13 days ahead. */
    private fun window(now: Long) = (now - SportsSlateLogic.DEVICE_FINAL_LOOKBACK_MS - SportsStatusOverlay.START_TOLERANCE_MS) to
        (now + SportsSlateLogic.EXTENDED_WINDOWS.getValue("soccer") + SportsStatusOverlay.START_TOLERANCE_MS)

    /** No backend soccer games (backend ESPN ingest down), soccer not in view: the onn case. */
    private fun feed(t: EspnTransport, now: () -> Long, cfg: SportsFeedConfig = SportsFeedConfig.DEFAULT, inView: Set<String> = emptySet()) =
        EspnSportsStatusFeed(t, { true }, now, active = { emptySet() }, config = { cfg }, inView = { inView })

    private suspend fun EspnSportsStatusFeed.read(leagues: Set<String>, now: Long) =
        window(now).let { (a, b) -> runCatching { matches(leagues, a, b) }.getOrDefault(emptyList()) }

    // ---- calendar shape ----------------------------------------------------------------------------------

    @Test fun theSoccerDayCalendarListsTheMatchDays() {
        val days = EspnScoreboard.matchDaysOf(JSONObject(epl))!!
        assertEquals(70, days.size)
        // "2026-12-19T08:00Z": the date part is the ESPN day (dates=20261219), whatever the hour offset (07:00Z / 08:00Z)
        assertTrue(LocalDate.parse("2026-12-19") in days && LocalDate.parse("2026-08-21") in days)
        assertFalse(LocalDate.parse("2026-12-15") in days || LocalDate.parse("2026-12-20") in days)
        assertEquals(LocalDate.parse("2026-12-20"), EspnScoreboard.matchDaysOf(JSONObject(por))!!.first { it.isAfter(LocalDate.parse("2026-12-15")) })
        // the captured friendly: a live day (event 2026-10-03T00:00Z = 2 Oct US/Eastern) is listed as 2 Oct
        assertTrue(LocalDate.parse("2026-10-02") in EspnScoreboard.matchDaysOf(JSONObject(res("backend/soccer_friendly_live.json")))!!)
    }

    @Test fun otherCalendarsAreNotMatchDayLists() {
        assertNull("a cup's stage calendar (list)", EspnScoreboard.matchDaysOf(JSONObject(res("backend/soccer_concacaf_pens.json"))))
        assertNull("days WITHOUT games (calendarIsWhitelist false)", EspnScoreboard.matchDaysOf(JSONObject(res("board_mlb_20261205.json"))))
        assertNull("a week calendar", EspnScoreboard.matchDaysOf(JSONObject(res("board_nfl_20261207.json"))))
        assertNull("a UFC card list", EspnScoreboard.matchDaysOf(JSONObject(res("backend/espn_ufc_final.json"))))
        assertNull("no calendar", EspnScoreboard.matchDaysOf(JSONObject(res("scoreboard_nfl_scheduled.json"))))
        // Odd entries are skipped, never fatal; a list with nothing usable is null.
        val root = JSONObject(epl)
        val cal = root.getJSONArray("leagues").getJSONObject(0)
        cal.put("calendar", JSONArray().put(3).put("garbage").put(JSONObject().put("startDate", "2026-12-30T08:00Z")).put("2026-12-31T08:00Z"))
        assertEquals(listOf(LocalDate.parse("2026-12-31")), EspnScoreboard.matchDaysOf(root))
        cal.put("calendar", JSONArray().put("nope"))
        assertNull(EspnScoreboard.matchDaysOf(root))
        cal.remove("calendarIsWhitelist")
        cal.put("calendar", JSONArray().put("2026-12-31T08:00Z"))
        assertNotNull("a missing whitelist flag counts as a match-day list", EspnScoreboard.matchDaysOf(root))
    }

    @Test fun onlyASoccerCompetitionsCalendarIsRead() {
        val nba = res("board_nba_20261205.json")
        assertNull(EspnScoreboard.parseBoard(nba, EspnScoreboard.pathFor("nba")!!, now0).matchDays) // a day calendar too
        assertEquals(70, EspnScoreboard.parseBoard(epl, EspnScoreboard.pathFor("epl")!!, now0).matchDays?.size)
        assertNull(EspnScoreboard.parseBoard(epl, EspnScoreboard.pathFor("epl")!!, now0).eventDays)
    }

    // ---- the defect and its fix ------------------------------------------------------------------------------

    @Test fun aDayWithoutFixtures_theNextMatchDaysAreAskedAndShown() = runBlocking {
        val t = espn()
        val f = feed(t, { now0 })
        f.read(setOf("liga-portugal", "epl"), now0)
        assertEquals("4.6.5: before the calendar is known only today is asked", listOf("20261215"), t.days("por.1"))
        val games = f.read(setOf("liga-portugal", "epl"), now0)
        assertEquals(listOf("20261215", "20261220", "20261227"), t.days("por.1"))
        assertEquals("the next 3 match days within 13 days", listOf("20261215", "20261219", "20261226", "20261227"), t.days("eng.1"))
        assertFalse("tomorrow (no fixtures, no backend games) is still not asked", "20261216" in t.days("por.1"))
        assertFalse("beyond the 13-day horizon", t.asked.any { it.endsWith("20261229") || it.endsWith("20270104") })
        val days = games.map { EspnScoreboard.espnDay(it.startTimeMs).toString() }.toSet()
        assertEquals(setOf("2026-12-19", "2026-12-20", "2026-12-26", "2026-12-27"), days)
        assertTrue(games.all { it.state == NativeMatchState.PRE })
        // Nothing more is asked until the hourly re-poll; the fixtures stay meanwhile.
        val n = t.asked.size
        val later = f.read(setOf("liga-portugal", "epl"), now0 + 30 * minute)
        assertEquals(n, t.asked.size)
        assertEquals(games.map { it.providerEventId }.toSet(), later.map { it.providerEventId }.toSet())
    }

    @Test fun lookAheadDaysAreReaskedHourly_everyQuarterHourInView() = runBlocking {
        for ((inView, pace) in listOf(emptySet<String>() to 60 * minute, setOf("epl") to 15 * minute)) {
            var now = now0
            val t = espn()
            val f = feed(t, { now }, inView = inView)
            repeat(2) { f.read(setOf("epl"), now) }
            fun asked19() = t.days("eng.1").count { it == "20261219" }
            assertEquals(1, asked19())
            now = now0 + pace - minute
            f.read(setOf("epl"), now)
            assertEquals("not before its pace ($pace)", 1, asked19())
            now = now0 + pace + minute
            f.read(setOf("epl"), now)
            assertEquals("re-asked at its pace ($pace)", 2, asked19())
        }
    }

    @Test fun theLookAheadIsRemotelyTunable_zeroIsTheOldBehaviour() = runBlocking {
        fun cfg(json: String) = SportsFeedConfig.parse(JSONObject("""{"version":1,$json}"""))
        for ((json, expected) in listOf(
            "\"lookAheadDays\":0" to listOf("20261215"),
            "\"lookAheadMatchDays\":0" to listOf("20261215"),
            "\"lookAheadMatchDays\":1" to listOf("20261215", "20261219"),
            "\"lookAheadDays\":7" to listOf("20261215", "20261219"),
            "\"lookAheadDays\":11,\"lookAheadMatchDays\":5" to listOf("20261215", "20261219", "20261226"),
        )) {
            val t = espn()
            val f = feed(t, { now0 }, cfg(json))
            repeat(3) { f.read(setOf("epl"), now0) }
            assertEquals(json, expected, t.days("eng.1"))
        }
        // A league switched off remotely is not asked at all, look-ahead included (unverified codes, wrong codes).
        val t = espn()
        val f = feed(t, { now0 }, cfg("\"disabledLeagues\":[\"epl\"]"))
        repeat(2) { f.read(setOf("epl", "liga-portugal"), now0) }
        assertTrue(t.days("eng.1").isEmpty())
        assertEquals(3, t.days("por.1").size)
    }

    @Test fun aUsLeagueIsNeverAskedAhead() = runBlocking {
        val t = espn()
        val f = EspnSportsStatusFeed(t, { true }, { now0 }, active = { setOf("nba") })
        repeat(3) { f.read(setOf("nba"), now0) }
        assertEquals(setOf("20261214", "20261215", "20261216"), t.asked.map { it.substringAfter(' ') }.toSet())
    }

    // ---- graceful failure ------------------------------------------------------------------------------------------

    @Test fun aFailedFutureDayNeverClearsFixturesNorBlocksToday() = runBlocking {
        for (failure in listOf(500, 429, 403)) {
            var now = now0
            val t = espn()
            val f = feed(t, { now })
            repeat(2) { f.read(setOf("epl"), now) }
            val before = f.read(setOf("epl"), now).map { it.providerEventId }.toSet()
            assertEquals(3 * JSONObject(epl).getJSONArray("events").length(), before.size) // the recorded games on each of the 3 match days
            // Every look-ahead re-poll fails from now on.
            t.code = { _, d -> if (d != "20261215") failure else 200 }
            now = now0 + 61 * minute
            val after = f.read(setOf("epl"), now)
            assertEquals("HTTP $failure on a future day: fixtures kept", before, after.map { it.providerEventId }.toSet())
            assertFalse("HTTP $failure on a future day never stops today", f.refused)
            // Today is still asked at its own pace.
            now = now0 + 3 * hour
            val todayAsked = t.days("eng.1").count { it == "20261215" }
            f.read(setOf("epl"), now)
            assertEquals("HTTP $failure: today re-asked", todayAsked + 1, t.days("eng.1").count { it == "20261215" })
            assertEquals(before, f.read(setOf("epl"), now).map { it.providerEventId }.toSet())
        }
    }

    @Test fun aRefusedOrRateLimitedFutureDayHoldsOnlyTheLookAheadBack() = runBlocking {
        var now = now0
        val t = espn()
        val f = feed(t, { now })
        t.code = { _, d -> if (d == "20261219") 429 else 200 }
        repeat(2) { f.read(setOf("epl"), now) }
        // 429 on 19 Dec: 26 / 27 Dec wait for the back-off (at least 5 min; Retry-After 10 min here).
        assertEquals(listOf("20261215", "20261219"), t.days("eng.1"))
        now += 5 * minute
        f.read(setOf("epl"), now)
        assertEquals(2, t.days("eng.1").size)
        t.code = { _, _ -> 200 }
        now = now0 + 11 * minute
        f.read(setOf("epl"), now)
        assertTrue(t.days("eng.1").containsAll(listOf("20261219", "20261226", "20261227")))

        // 403 on a future day: no look-ahead for this process, today goes on, nothing dropped.
        now = now0
        val t2 = espn()
        val f2 = feed(t2, { now })
        t2.code = { _, d -> if (d == "20261219") 403 else 200 }
        repeat(2) { f2.read(setOf("epl"), now) }
        now += 2 * hour
        repeat(2) { f2.read(setOf("epl"), now) }
        assertEquals(listOf("20261215", "20261219", "20261215"), t2.days("eng.1"))
        assertFalse(f2.refused)
        // 403 on TODAY still stops everything (fail closed, unchanged).
        val t3 = espn()
        t3.code = { _, d -> if (d == "20261215") 403 else 200 }
        val f3 = feed(t3, { now0 })
        repeat(2) { f3.read(setOf("epl"), now0) }
        assertTrue(f3.refused)
        assertEquals(listOf("20261215"), t3.days("eng.1"))
    }

    @Test fun anUnverifiedCodeEspnDoesNotKnowStopsOnlyThatLeague() = runBlocking {
        var now = now0
        val t = espn()
        t.code = { league, _ -> if (league == "soccer/por.liga_cup") 404 else 200 }
        val f = feed(t, { now })
        repeat(3) { f.read(setOf("taca-da-liga", "liga-portugal"), now) }
        assertEquals(listOf("soccer/por.liga_cup 20261215"), t.asked.filter { "liga_cup" in it })
        now += 5 * hour
        repeat(2) { f.read(setOf("taca-da-liga", "liga-portugal"), now) }
        assertEquals("not asked again for 6 h", 1, t.asked.count { "liga_cup" in it })
        assertTrue(t.days("por.1").size >= 3)
        now = now0 + 6 * hour + minute
        f.read(setOf("taca-da-liga"), now)
        assertEquals(2, t.asked.count { "liga_cup" in it })
        // A verified league answered 404 is not switched off (4.6.5 behaviour).
        val t2 = espn()
        t2.code = { league, _ -> if (league == "soccer/eng.1") 404 else 200 }
        now = now0
        val f2 = feed(t2, { now })
        f2.read(setOf("epl"), now)
        now += 2 * hour
        f2.read(setOf("epl"), now)
        assertEquals(2, t2.days("eng.1").size)
    }

    @Test fun portugueseCompetitionsAreMappedAndUnverified() {
        val expected = mapOf("liga-portugal-2" to "por.2", "taca-de-portugal" to "por.taca.portugal", "taca-da-liga" to "por.liga_cup", "supertaca-portugal" to "por.super_cup")
        for ((id, code) in expected) {
            assertEquals(code, NativeLeagueMap.SOCCER[id])
            assertEquals("soccer/$code", EspnScoreboard.pathFor(id)?.sportPath)
            assertEquals(id, NativeLeagueMap.goatLeagueId(code))
            assertTrue(id in NativeLeagueMap.UNVERIFIED)
        }
        assertEquals("por.1", NativeLeagueMap.SOCCER["liga-portugal"])
        assertFalse("liga-portugal" in NativeLeagueMap.UNVERIFIED)
        assertEquals(expected.keys, NativeLeagueMap.UNVERIFIED)
        // remotely switchable per league
        val cfg = SportsFeedConfig.parse(JSONObject("""{"version":1,"disabledLeagues":["taca-da-liga","supertaca-portugal"]}"""))
        assertFalse(cfg.allows("taca-da-liga")); assertTrue(cfg.allows("liga-portugal-2"))
    }

    @Test fun timingLinesCarryLeagueDayCodeGamesAndTheCalendar() {
        val days = listOf(LocalDate.parse("2026-12-20"), LocalDate.parse("2026-12-27"))
        assertEquals(
            "scoreboard league=taca-de-portugal day=2026-12-20 code=200 games=4 matchDays=2 ahead=1",
            SportsTiming.scoreboardLine("taca-de-portugal", "2026-12-20", 200, 4, matchDays = days, soccer = true, lookAhead = true),
        )
        assertEquals(
            "scoreboard league=liga-portugal-2 day=2026-12-15 code=404 games=-1 matchDays=none",
            SportsTiming.scoreboardLine("liga-portugal-2", "2026-12-15", 404, -1, soccer = true),
        )
        assertEquals("scoreboard league=nba day=2026-12-15 code=error games=-1", SportsTiming.scoreboardLine("nba", "2026-12-15", null, -1))
    }

    // ---- status, cache, scheduler ----------------------------------------------------------------------------------

    @Test fun lookAheadDaysNeverChangeTheRowWording() = runBlocking {
        val statuses = mutableListOf<Map<String, SportsFeedLeagueStatus>>()
        val t = espn()
        t.code = { _, d -> if (d != "20261215") 500 else 200 }
        val f = EspnSportsStatusFeed(t, { true }, { now0 }, active = { emptySet() }, onLeagueStatus = { statuses += it })
        repeat(3) { f.read(setOf("epl"), now0) }
        assertEquals(SportsFeedLeagueStatus.ANSWERED, statuses.last()["epl"])
    }

    @Test fun persistedFixturesShowAtOnceAfterARestart() = runBlocking {
        val disk = object : SportsScoreCache {
            var days: List<SportsScoreCacheDay> = emptyList()
            override fun load() = days
            override fun save(days: List<SportsScoreCacheDay>) { this.days = days }
            override fun clear() { days = emptyList() }
        }
        // Two look-ahead days as the scheduler writes them (fresh answers, persisted like any other day).
        val saved = listOf("2026-12-19", "2026-12-26").map { d ->
            val body = board(epl, d)
            SportsScoreCacheDay("epl", d, now0, EspnScoreboard.parse(body, EspnScoreboard.pathFor("epl")!!, now0))
        }
        disk.save(saved)
        // A new process, 2 h later, no network answer yet: the stored fixtures are served at once.
        val restart = now0 + 2 * hour
        val t2 = espn()
        val f = EspnSportsStatusFeed(t2, { true }, { restart }, active = { emptySet() }, persist = { true }, scoreCache = disk,
            scheduled = true, io = kotlinx.coroutines.Dispatchers.Unconfined)
        val games = f.read(setOf("epl"), restart)
        assertEquals(setOf("2026-12-19", "2026-12-26"), games.map { EspnScoreboard.espnDay(it.startTimeMs).toString() }.toSet())
        assertTrue(t2.asked.isEmpty())
        // Switched off remotely: nothing beyond tomorrow is read back.
        val off = EspnSportsStatusFeed(espn(), { true }, { restart }, active = { emptySet() }, persist = { true }, scoreCache = disk,
            scheduled = true, io = kotlinx.coroutines.Dispatchers.Unconfined, config = { SportsFeedConfig.DEFAULT.copy(lookAheadDays = 0) })
        assertTrue(off.read(setOf("epl"), restart).isEmpty())
    }

    /** 4.6.7 (owner 18 Dec 2026): each competition's NEXT match day is an upcoming fixture, asked before history. */
    @Test fun scheduledFeed_nextMatchDayBeforeHistory_laterLookAheadLast_insideTheBudget() = runTest {
        val clock = { now0 + testScheduler.currentTime }
        val t = espn()
        val access = EspnAccess(EspnRequestBudget(6, 3))
        val f = EspnSportsStatusFeed(
            t, { true }, clock, { m, v, n -> SportsFeedConfig.DEFAULT.intervalMs(m, v, n) }, { emptySet() }, { true }, access = access,
            active = { setOf("nba") }, scheduled = true, dispatcher = StandardTestDispatcher(testScheduler),
        )
        val leagues = setOf("epl", "liga-portugal", "nba")
        suspend fun read() = window(clock()).let { (a, b) -> runCatching { f.matches(leagues, a, b) }.getOrDefault(emptyList()) }
        read()
        backgroundScope.launch { f.runScheduler() }
        advanceTimeBy(4 * minute); runCurrent()
        val games = read()
        val next = setOf("soccer/eng.1 20261219", "soccer/por.1 20261220") // each competition's next match day
        val later = setOf("soccer/eng.1 20261226", "soccer/por.1 20261227")
        val at = { s: String -> t.asked.indexOf(s).also { assertTrue("$s asked: ${t.asked}", it >= 0) } }
        val today = listOf("basketball/nba 20261215", "soccer/eng.1 20261215", "soccer/por.1 20261215").map(at)
        val tomorrow = at("basketball/nba 20261216")
        val yesterday = at("basketball/nba 20261214")
        assertTrue("today first: ${t.asked}", today.all { it < next.minOf(at) })
        assertTrue("next match days before yesterday's results: ${t.asked}", next.all { at(it) < yesterday } && tomorrow < yesterday)
        assertTrue("later match days after everything else: ${t.asked}", later.all { at(it) > yesterday })
        assertTrue("never above the budget: ${t.asked.size}", t.asked.size <= 3 + 4 * 6)
        assertTrue(games.any { EspnScoreboard.espnDay(it.startTimeMs).toString() == "2026-12-27" })
    }
}
