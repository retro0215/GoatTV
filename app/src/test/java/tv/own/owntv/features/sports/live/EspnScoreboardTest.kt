package tv.own.owntv.features.sports.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

/** ESPN scoreboard parsing on SAVED responses (test resources). No network. */
class EspnScoreboardTest {

    private fun saved(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/$name.json")) { name }.readText()

    private val ncaab = EspnScoreboard.pathFor("ncaab")!!
    private val nfl = EspnScoreboard.pathFor("nfl")!!
    private val mlb = EspnScoreboard.pathFor("mlb")!!
    private val fetched = 1_771_100_000_000L

    /** A saved response with one event's status replaced (DERIVED: the saved files hold no live game). */
    private fun withStatus(name: String, index: Int, type: JSONObject): String {
        val root = JSONObject(saved(name))
        val e = root.getJSONArray("events").getJSONObject(index)
        e.getJSONObject("status").put("type", type)
        e.getJSONArray("competitions").getJSONObject(0).optJSONObject("status")?.put("type", type)
        return root.toString()
    }

    private fun type(name: String, state: String, short: String, completed: Boolean = false) =
        JSONObject().put("name", name).put("state", state).put("shortDetail", short).put("detail", short).put("completed", completed)

    @Test fun savedNcaabSlateParsesFinalsAndPostponed() {
        val ms = EspnScoreboard.parse(saved("scoreboard_ncaab_2026-02-14"), ncaab, fetched)
        assertEquals(4, ms.size)
        val osu = ms.first { it.providerEventId == "401817516" }
        assertEquals("mens-college-basketball", osu.leagueSlug)
        assertEquals(Instant.parse("2026-02-15T01:00:00Z").toEpochMilli(), osu.startTimeMs)
        assertEquals(NativeMatchState.POST, osu.state)
        assertEquals("Final", osu.detail)
        assertEquals("Ohio State Buckeyes", osu.home.displayName); assertEquals("Ohio State", osu.home.shortDisplayName)
        assertEquals("OSU", osu.home.abbreviation); assertEquals("66", osu.home.score)
        assertEquals("Virginia Cavaliers", osu.away.displayName); assertEquals("70", osu.away.score)
        assertEquals(fetched, osu.updatedAtMs)
        // STATUS_POSTPONED arrives with state "post": still POSTPONED, and its placeholder "0" scores are dropped.
        val pp = ms.first { it.providerEventId == "401828693" }
        assertEquals(NativeMatchState.POSTPONED, pp.state)
        assertNull(pp.home.score); assertNull(pp.away.score)
    }

    @Test fun savedNflScheduledHasNoScoresOrDetail() {
        val ms = EspnScoreboard.parse(saved("scoreboard_nfl_scheduled"), nfl, fetched)
        assertEquals(2, ms.size)
        assertTrue(ms.all { it.state == NativeMatchState.PRE && it.home.score == null && it.away.score == null && it.detail == null })
        assertEquals("Cleveland Browns", ms.first { it.providerEventId == "401872964" }.home.displayName)
        assertEquals("nfl", ms.first().leagueSlug)
    }

    @Test fun savedMlbFinal() {
        val m = EspnScoreboard.parse(saved("scoreboard_mlb_final"), mlb, fetched).single()
        assertEquals(NativeMatchState.POST, m.state)
        assertEquals("3", m.home.score); assertEquals("4", m.away.score)
        assertEquals("PHI", m.away.abbreviation)
    }

    @Test fun derivedLiveHalftimeAndDelayStates() {
        val live = EspnScoreboard.parse(withStatus("scoreboard_ncaab_2026-02-14", 0, type("STATUS_IN_PROGRESS", "in", "12:34 - 2nd")), ncaab, fetched)
            .first { it.providerEventId == "401817516" }
        assertEquals(NativeMatchState.IN, live.state); assertEquals("12:34 - 2nd", live.detail); assertEquals("66", live.home.score)
        fun stateFor(t: JSONObject) = EspnScoreboard.parse(withStatus("scoreboard_ncaab_2026-02-14", 0, t), ncaab, fetched)
            .first { it.providerEventId == "401817516" }.state
        assertEquals(NativeMatchState.IN, stateFor(type("STATUS_HALFTIME", "in", "Halftime")))
        assertEquals(NativeMatchState.DELAYED, stateFor(type("STATUS_RAIN_DELAY", "in", "Rain Delay")))
        assertEquals(NativeMatchState.CANCELED, stateFor(type("STATUS_CANCELED", "post", "Canceled")))
        assertEquals(NativeMatchState.POST, stateFor(type("STATUS_FINAL_OT", "post", "Final/OT", completed = true)))
        // Unknown name: coarse state decides; "post" but not completed = delayed, never a false final.
        assertEquals(NativeMatchState.DELAYED, stateFor(type("STATUS_SOMETHING_NEW", "post", "Susp", completed = false)))
        assertEquals(NativeMatchState.IN, stateFor(type("STATUS_SOMETHING_NEW", "in", "Live")))
    }

    @Test fun scheduledTbdIsTheOnlyScheduledDetail() {
        val m = EspnScoreboard.parse(withStatus("scoreboard_nfl_scheduled", 0, type("STATUS_SCHEDULED", "pre", "TBD")), nfl, fetched)
            .first { it.providerEventId == "401872964" }
        assertEquals("TBD", m.detail)
    }

    @Test fun malformedInputIsSkippedNeverThrown() {
        assertTrue(EspnScoreboard.parse("<html>Access Denied</html>", ncaab, fetched).isEmpty())
        assertTrue(EspnScoreboard.parse("{}", ncaab, fetched).isEmpty())
        assertTrue(EspnScoreboard.parse("x".repeat(4_000_001), ncaab, fetched).isEmpty())
        val root = JSONObject(saved("scoreboard_ncaab_2026-02-14"))
        val events = root.getJSONArray("events")
        events.getJSONObject(0).getJSONArray("competitions").getJSONObject(0).getJSONArray("competitors").remove(1) // one team
        val c1 = events.getJSONObject(1).getJSONArray("competitions").getJSONObject(0).getJSONArray("competitors")
        c1.getJSONObject(1).put("team", c1.getJSONObject(0).getJSONObject("team")) // same team twice
        events.getJSONObject(2).remove("date"); events.getJSONObject(2).getJSONArray("competitions").getJSONObject(0).remove("date")
        events.getJSONObject(3).getJSONArray("competitions").getJSONObject(0).getJSONArray("competitors").getJSONObject(0).put("type", "athlete")
        assertTrue(EspnScoreboard.parse(root.toString(), ncaab, fetched).isEmpty())
    }

    @Test fun urlAsksForOneEasternDayWithOnlyDatesAndGroups() {
        // ESPN answers 400 "Failed to get events endpoint." to dates=YYYYMMDD-YYYYMMDD ranges (seen live 6 Dec 2026).
        assertEquals(
            "https://site.api.espn.com/apis/site/v2/sports/basketball/mens-college-basketball/scoreboard?dates=20261205&groups=50",
            EspnScoreboard.url(ncaab, LocalDate.of(2026, 12, 5)),
        )
        assertEquals(
            "https://site.api.espn.com/apis/site/v2/sports/football/college-football/scoreboard?dates=20261206&groups=80",
            EspnScoreboard.url(EspnScoreboard.pathFor("ncaaf")!!, LocalDate.of(2026, 12, 6)),
        )
        val nfl = EspnScoreboard.url(EspnScoreboard.pathFor("nfl")!!, LocalDate.of(2027, 1, 3))
        assertEquals("https://site.api.espn.com/apis/site/v2/sports/football/nfl/scoreboard?dates=20270103", nfl)
        for (id in EspnScoreboard.supportedLeagueIds) {
            val u = EspnScoreboard.url(EspnScoreboard.pathFor(id)!!, LocalDate.of(2026, 12, 6))
            assertTrue(u, Regex("""scoreboard\?dates=\d{8}(&groups=\d+)?$""").containsMatchIn(u))
            assertFalse(u, u.contains("-2026") || u.contains("limit="))
        }
        assertNull(EspnScoreboard.pathFor("ncaaw")) // WAS "epl": soccer and UFC are on the device feed since 14 Dec 2026
        assertEquals("soccer/eng.1", EspnScoreboard.pathFor("epl")?.sportPath)
        assertEquals(NativeLeagueMap.supportedLeagueIds, EspnScoreboard.supportedLeagueIds)
        for (id in EspnScoreboard.supportedLeagueIds) assertEquals(id, NativeLeagueMap.goatLeagueId(EspnScoreboard.pathFor(id)!!.leagueSlug))
    }

    // ---- ESPN days: US/Eastern, midnight rollover, daylight saving ---------------------------------

    private fun ms(iso: String) = Instant.parse(iso).toEpochMilli()
    private val wide = 7 * 86_400_000L

    @Test fun daysAreTodayYesterdayTomorrowInEasternTime() {
        val now = ms("2026-12-06T09:45:00Z") // 04:45 ET, Sunday 6 Dec
        // The day before yesterday comes last, only while the window reaches into it (completed games kept 24 h after
        // they end, owner 14 Dec 2026). WAS: never asked.
        assertEquals(
            listOf(LocalDate.of(2026, 12, 6), LocalDate.of(2026, 12, 5), LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 4)),
            EspnScoreboard.daysFor(now - wide, now + wide, now),
        )
        assertEquals(3, EspnScoreboard.daysFor(now - 24 * 3_600_000L, now + wide, now).size)
        // 03:00 UTC on 7 Dec is still 6 Dec in New York.
        assertEquals(LocalDate.of(2026, 12, 6), EspnScoreboard.espnDay(ms("2026-12-07T03:00:00Z")))
        // Only days overlapping the window are asked for.
        assertEquals(listOf(LocalDate.of(2026, 12, 6)), EspnScoreboard.daysFor(now - 3_600_000L, now + 3_600_000L, now))
    }

    @Test fun midnightEasternRollsTheDays() {
        val before = ms("2026-12-07T04:59:59Z") // 23:59:59 ET, 6 Dec (EST = UTC-5)
        val after = ms("2026-12-07T05:00:00Z")  // 00:00:00 ET, 7 Dec
        assertEquals(LocalDate.of(2026, 12, 6), EspnScoreboard.daysFor(before - wide, before + wide, before).first())
        assertEquals(
            listOf(LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 6), LocalDate.of(2026, 12, 8), LocalDate.of(2026, 12, 5)),
            EspnScoreboard.daysFor(after - wide, after + wide, after),
        )
    }

    @Test fun daylightSavingChangesUseTheRealEasternDayBoundaries() {
        // Spring forward: 8 Mar 2026 starts 05:00Z (EST), 9 Mar starts 04:00Z (EDT).
        assertEquals(LocalDate.of(2026, 3, 8), EspnScoreboard.espnDay(ms("2026-03-09T03:59:59Z")))
        assertEquals(LocalDate.of(2026, 3, 9), EspnScoreboard.espnDay(ms("2026-03-09T04:00:00Z")))
        val spring = ms("2026-03-08T12:00:00Z")
        // A window ending 1 s before 9 Mar (EDT) starts excludes tomorrow; at the boundary it is included.
        assertEquals(
            listOf(LocalDate.of(2026, 3, 8), LocalDate.of(2026, 3, 7), LocalDate.of(2026, 3, 6)),
            EspnScoreboard.daysFor(spring - wide, ms("2026-03-09T03:59:59Z"), spring),
        )
        assertEquals(4, EspnScoreboard.daysFor(spring - wide, ms("2026-03-09T04:00:00Z"), spring).size)
        // Fall back: 1 Nov 2026 is 25 h long (04:00Z .. 05:00Z next day).
        assertEquals(LocalDate.of(2026, 11, 1), EspnScoreboard.espnDay(ms("2026-11-02T04:59:59Z")))
        assertEquals(LocalDate.of(2026, 11, 2), EspnScoreboard.espnDay(ms("2026-11-02T05:00:00Z")))
        assertEquals(LocalDate.of(2026, 10, 31), EspnScoreboard.espnDay(ms("2026-11-01T03:59:59Z")))
    }

    // ---- every supported league, real ESPN answers (6 Dec 2026, one day each, the device's own request form) ----

    private fun board(league: String, day: String) = EspnScoreboard.parse(saved("board_${league}_$day"), EspnScoreboard.pathFor(league)!!, 0L)

    @Test fun everySupportedLeagueParsesItsRealScoreboard() {
        val expected = mapOf(
            ("ncaaf" to "20261205") to 5, ("ncaab" to "20261207") to 20, ("nfl" to "20261207") to 1, ("nba" to "20261205") to 2,
            ("nhl" to "20261207") to 4, ("wnba" to "20261205") to 0, ("mlb" to "20261205") to 0,
        )
        // WAS every supported league; soccer and UFC (14 Dec 2026) are covered by SportsEspnParityRecordingsTest
        assertEquals(NativeLeagueMap.teamLeagueIds, expected.keys.map { it.first }.toSet())
        for ((k, n) in expected) {
            val ms = board(k.first, k.second)
            assertEquals("${k.first} ${k.second}", n, ms.size)
            for (m in ms) {
                assertEquals(EspnScoreboard.pathFor(k.first)!!.leagueSlug, m.leagueSlug)
                assertEquals(k.first, NativeLeagueMap.goatLeagueId(m.leagueSlug))
                assertTrue(m.providerEventId.matches(Regex("\\d+")))
                assertTrue(m.home.displayName.isNotBlank() && m.away.displayName.isNotBlank())
            }
        }
    }

    @Test fun realFinalsCarryScoresAndScheduledGamesDoNot() {
        val nba = board("nba", "20261205")
        assertTrue(nba.all { it.state == NativeMatchState.POST })
        val bos = nba.single { it.away.abbreviation == "BOS" }
        assertEquals("117" to "103", bos.away.score to bos.home.score)
        val ncaaf = board("ncaaf", "20261205")
        assertTrue(ncaaf.all { it.state == NativeMatchState.POST && it.home.score != null && it.away.score != null })
        val nhl = board("nhl", "20261207")
        assertTrue(nhl.all { it.state == NativeMatchState.PRE && it.home.score == null && it.away.score == null })
        assertTrue(board("ncaab", "20261207").all { it.broadcasts.isNotEmpty() || it.state == NativeMatchState.PRE })
    }
}
