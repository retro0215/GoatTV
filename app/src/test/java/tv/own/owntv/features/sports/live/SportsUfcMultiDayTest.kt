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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * UFC multi-day retrieval (owner 14 Dec 2026). The device feed asked mma/ufc only for the current ESPN day (UFC is an
 * "extra" league, widened only when the backend lists its games, it is on screen or today lists games), so on the
 * Sunday after a Saturday card the card's finals were gone long before their keep (start + 7 h + 24 h = 31 h), and
 * upcoming cards never showed. ESPN's UFC scoreboard lists its cards (`leagues[0].calendar`): the feed now asks exactly
 * the days that hold cards. Recorded ESPN answers only (sports/espn/backend), no network.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SportsUfcMultiDayTest {
    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()
    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun res(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/$name")) { name }.readText()

    private val finalCard = res("backend/espn_ufc_final.json") // Rosas Jr. vs. Barcelos, 2026-09-26T21:00Z, final, + calendar
    private val scheduledCard = res("backend/espn_scoreboard_ufc.json") // UFC 332, 2026-10-03T20:00Z, scheduled
    /** A day without a card: no events, the same calendar (ESPN sends the season's card list with every day). */
    private val noCard = JSONObject(finalCard).put("events", JSONArray()).toString()

    private val cardStart = ms("2026-09-26T21:00:00Z")

    /** Answers UFC days with [body]; any other league with an empty board. Records the UFC days asked. */
    private class Board(val body: (String) -> String) : EspnTransport {
        val days = mutableListOf<String>()
        var others = 0
        override suspend fun get(url: String): EspnHttpResponse {
            if ("/mma/ufc/" !in url) { others++; return EspnHttpResponse(200, null, "{\"events\":[]}") }
            val d = url.substringAfter("dates=").take(8)
            days += d
            return EspnHttpResponse(200, null, body(d))
        }
    }

    private fun recorded(d: String) = when (d) {
        "20260926" -> finalCard
        "20261003" -> scheduledCard
        else -> noCard
    }

    /** The overlay's window for UFC: completed games 31 h back, cards 13 days ahead. */
    private fun window(now: Long) = (now - SportsSlateLogic.DEVICE_FINAL_LOOKBACK_MS - SportsStatusOverlay.START_TOLERANCE_MS) to
        (now + SportsSlateLogic.EXTENDED_WINDOWS.getValue("mma") + SportsStatusOverlay.START_TOLERANCE_MS)

    /** No backend UFC games (the backend is down), UFC not on screen: the case that lost the finals. */
    private fun feed(t: EspnTransport, now: () -> Long) =
        EspnSportsStatusFeed(t, { true }, now, active = { emptySet() })

    @Test fun theCalendarListsTheCardDays() {
        val days = EspnScoreboard.eventDaysOf(JSONObject(finalCard))!!
        assertEquals(9, days.size)
        assertTrue(LocalDate.parse("2026-09-26") in days) // startDate 2026-09-27T00:00Z = 26 Sep 8 PM US/Eastern
        assertTrue(LocalDate.parse("2026-09-29") in days) // Contender Series, 30 Sep 02:00Z
        assertTrue(LocalDate.parse("2026-10-03") in days) // UFC 332
        // Season / week calendars and day calendars are not event lists.
        assertNull(EspnScoreboard.eventDaysOf(JSONObject(res("board_nfl_20261207.json"))))
        assertNull(EspnScoreboard.eventDaysOf(JSONObject(res("board_ncaaf_20261205.json"))))
        assertNull(EspnScoreboard.eventDaysOf(JSONObject(res("board_nba_20261205.json"))))
        assertNull(EspnScoreboard.eventDaysOf(JSONObject(res("backend/soccer_concacaf_pens.json"))))
        assertNull(EspnScoreboard.eventDaysOf(JSONObject(scheduledCard))) // no calendar in this recording
    }

    @Test fun sundayAfterASaturdayCard_theFinalsAndTheNextCardsAreAsked() = runBlocking {
        val now = ms("2026-09-27T19:00:00Z") // Sunday 3 PM ET, 22 h after the card started
        val t = Board(::recorded)
        val f = feed(t) { now }
        val (from, to) = window(now)
        f.matches(setOf("ufc"), from, to)
        assertEquals("before the calendar is known only today is asked", listOf("20260927"), t.days)
        val games = f.matches(setOf("ufc"), from, to)
        assertTrue("the card day is asked: ${t.days}", "20260926" in t.days)
        assertTrue("the next cards are asked: ${t.days}", "20260929" in t.days && "20261003" in t.days)
        assertFalse("never more than the next two card days ahead: ${t.days}", "20261006" in t.days || "20261010" in t.days)
        assertTrue("days without a card are not asked: ${t.days}", "20260928" !in t.days && "20260925" !in t.days)

        val card = games.single { it.providerEventId == "600061266" }
        assertEquals(NativeMatchState.POST, card.state)
        assertEquals(cardStart, card.startTimeMs)
        // every fight detail already ported stays: bouts, records, flags, weight classes, rounds, clocks, methods
        val fight = requireNotNull(card.fight)
        assertEquals(12, fight.bouts.size)
        val main = requireNotNull(fight.mainEvent)
        assertEquals(5, main.scheduledRounds)
        assertEquals(5, main.round)
        assertEquals("1:38", main.clock)
        assertTrue(main.method != null && main.winner != null && main.weightClass != null)
        assertTrue(fight.bouts.all { b -> b.fighters.all { it.record != null } })

        val upcoming = games.single { it.providerEventId == "600061182" }
        assertEquals(NativeMatchState.PRE, upcoming.state)
        assertEquals("UFC 332: Silva vs. Wang", upcoming.title)
    }

    @Test fun theCardsFinalsStayForTheFull31HoursThenItsDayIsDropped() = runBlocking {
        assertEquals(31 * hour, SportsSlateLogic.finalKeepMs("mma"))
        var now = ms("2026-09-27T19:00:00Z")
        val t = Board(::recorded)
        val f = feed(t) { now }
        repeat(2) { window(now).let { (a, b) -> f.matches(setOf("ufc"), a, b) } }
        // Sunday 11:30 PM ET, 30.5 h after the start: the final is still served (asked again at its quiet interval).
        now = cardStart + 30 * hour + 30 * 60_000L
        val late = window(now).let { (a, b) -> f.matches(setOf("ufc"), a, b) }
        assertTrue(late.any { it.providerEventId == "600061266" && it.state == NativeMatchState.POST })
        // Two days later the card day is outside the window: neither asked nor kept.
        now = cardStart + 3 * day
        val asked = t.days.size
        val after = window(now).let { (a, b) -> f.matches(setOf("ufc"), a, b) }
        assertTrue(after.none { it.providerEventId == "600061266" })
        assertTrue(t.days.drop(asked).none { it == "20260926" })
    }

    @Test fun scheduledFeed_asksTheCardDaysAtLowPriorityWithinTheBudget() = runTest {
        val base = ms("2026-09-27T19:00:00Z")
        val clock = { base + testScheduler.currentTime }
        val t = Board(::recorded)
        val access = EspnAccess(EspnRequestBudget(6, 3))
        val f = EspnSportsStatusFeed(
            t, { true }, clock, { m, v, n -> SportsFeedConfig.DEFAULT.intervalMs(m, v, n) }, { emptySet() }, { true }, access = access,
            active = { setOf("nba") }, scheduled = true, dispatcher = StandardTestDispatcher(testScheduler),
        )
        val leagues = setOf("ufc", "nba")
        suspend fun read() = window(clock()).let { (a, b) -> runCatching { f.matches(leagues, a, b) }.getOrDefault(emptyList()) }
        read()
        backgroundScope.launch { f.runScheduler() }
        advanceTimeBy(3 * 60_000L); runCurrent()
        val games = read()
        assertTrue("card day asked: ${t.days}", "20260926" in t.days)
        assertTrue(games.any { it.providerEventId == "600061266" && it.fight != null })
        assertTrue(games.any { it.providerEventId == "600061182" })
        assertTrue("never above the budget: ${t.days.size + t.others}", t.days.size + t.others <= 3 + 3 * 6)
    }

    @Test fun oneOddCalendarEntryNeverCostsTheOtherCardsTheirDays() {
        val root = JSONObject(finalCard)
        val calendar = root.getJSONArray("leagues").getJSONObject(0).getJSONArray("calendar")
        // a multi-day series, a backwards span and a non-object entry, as a December calendar may carry
        calendar.put(JSONObject().put("label", "Fight Week").put("startDate", "2026-10-05T00:00Z").put("endDate", "2026-10-12T00:00Z"))
        calendar.put(JSONObject().put("label", "bad").put("startDate", "2026-10-20T00:00Z").put("endDate", "2026-10-19T00:00Z"))
        calendar.put("2026-10-25T00:00Z")
        val days = EspnScoreboard.eventDaysOf(root)!!
        assertEquals(9, days.size)
        assertTrue(LocalDate.parse("2026-10-03") in days)
        assertFalse(LocalDate.parse("2026-10-04") in days || LocalDate.parse("2026-10-19") in days)
    }

    @Test fun onlyAFightLeaguesCalendarIsReadAsCards() {
        val ufc = requireNotNull(EspnScoreboard.pathFor("ufc"))
        val nba = requireNotNull(EspnScoreboard.pathFor("nba"))
        assertEquals(9, EspnScoreboard.parseBoard(finalCard, ufc, cardStart).eventDays?.size)
        assertNull(EspnScoreboard.parseBoard(finalCard, nba, cardStart).eventDays)
    }

    /**
     * onn 14 Dec 2026 (real ESPN only, no backend games): a live NCAAB game found by the device feed in a league with no
     * backend games was re-asked only when its row was on screen, else at the inactive hourly pace. A day with a live game
     * is now re-asked at the live pace (2 min off screen) whatever the backend lists, so LIVE -> FINAL happens on time.
     */
    @Test fun aLiveGameInALeagueWithoutBackendGamesIsReaskedAtTheLivePace() = runBlocking {
        val board = JSONObject(res("board_ncaab_20261207.json"))
        val e = board.getJSONArray("events").getJSONObject(0)
        val start = ms(e.getString("date").replace("Z", ":00Z"))
        val live = JSONObject().put("id", "2").put("name", "STATUS_IN_PROGRESS").put("state", "in").put("completed", false)
            .put("description", "In Progress").put("detail", "15:10 - 1st Half").put("shortDetail", "15:10 - 1st")
        val status = JSONObject().put("clock", 910.0).put("displayClock", "15:10").put("period", 1).put("type", live)
        e.put("status", status)
        e.getJSONArray("competitions").getJSONObject(0).put("status", JSONObject(status.toString()))
        val body = board.toString()
        var asked = 0
        val t = object : EspnTransport {
            override suspend fun get(url: String): EspnHttpResponse {
                if ("/basketball/mens-college-basketball/" in url && "dates=20261207" in url) asked++
                return EspnHttpResponse(200, null, if ("dates=20261207" in url) body else "{\"events\":[]}")
            }
        }
        var now = start + 10 * 60_000L
        val f = EspnSportsStatusFeed(t, { true }, { now }, active = { emptySet() })
        val from = now - 6 * hour
        val to = now + 6 * hour
        val first = f.matches(setOf("ncaab"), from, to)
        assertTrue(first.any { it.state == NativeMatchState.IN })
        assertEquals(1, asked)
        now += EspnPollingPolicy.LIVE_MS + 1_000L
        f.matches(setOf("ncaab"), from, to)
        assertEquals("re-asked at the live pace, not the inactive hour", 2, asked)
    }
}
