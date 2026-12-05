package tv.own.owntv.features.sports.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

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

    @Test fun urlCarriesOnlyLeagueAndEasternDates() {
        val from = Instant.parse("2026-12-06T03:00:00Z").toEpochMilli() // 5 Dec, 22:00 ET
        val to = Instant.parse("2026-12-08T05:00:00Z").toEpochMilli()   // 8 Dec, 00:00 ET
        assertEquals(
            "https://site.api.espn.com/apis/site/v2/sports/basketball/mens-college-basketball/scoreboard?dates=20261205-20261208&limit=500&groups=50",
            EspnScoreboard.url(ncaab, from, to),
        )
        assertEquals(
            "https://site.api.espn.com/apis/site/v2/sports/football/college-football/scoreboard?dates=20261205-20261208&limit=500&groups=80",
            EspnScoreboard.url(EspnScoreboard.pathFor("ncaaf")!!, from, to),
        )
        assertNull(EspnScoreboard.pathFor("epl")) // soccer and fights are not part of the layer
        assertEquals(NativeLeagueMap.supportedLeagueIds, EspnScoreboard.supportedLeagueIds)
        for (id in EspnScoreboard.supportedLeagueIds) assertEquals(id, NativeLeagueMap.goatLeagueId(EspnScoreboard.pathFor(id)!!.leagueSlug))
    }
}
