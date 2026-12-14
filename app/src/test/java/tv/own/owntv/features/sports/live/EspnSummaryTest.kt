package tv.own.owntv.features.sports.live

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ESPN summary → Game Center, against one real final-game summary per supported league (captured 6 Dec 2026,
 * see resources/sports/espn/README.md). Live and pre-game states are DERIVED from those files inside the tests.
 */
class EspnSummaryTest {

    private fun saved(league: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/summary_${league}_final.json")) { league }.readText()

    private val id = "evt_0123456789abcdef0123"
    private fun convert(league: String, body: String = saved(league)) = requireNotNull(EspnSummary.convert(body, league, id)) { league }
    private fun detail(league: String, body: String = saved(league)) = GameCenterApi.toDomain(convert(league, body).dto)

    /** The same summary with its header status set to [state] ("pre" / "in"), [name] for its type. */
    private fun withState(league: String, state: String, name: String): String {
        val j = JSONObject(saved(league))
        val type = j.getJSONObject("header").getJSONArray("competitions").getJSONObject(0).getJSONObject("status").getJSONObject("type")
        type.put("state", state).put("name", name).put("completed", state == "post")
        return j.toString()
    }

    private val all = listOf("ncaaf", "ncaab", "nfl", "nba", "wnba", "nhl", "mlb")

    // ---- every league, real finals --------------------------------------------------------------------------

    @Test fun everyLeaguesRealFinalConverts() {
        assertEquals(NativeLeagueMap.teamLeagueIds, all.toSet()) // WAS supportedLeagueIds; soccer: SportsEspnParityRecordingsTest
        for (league in all) {
            val c = convert(league)
            assertEquals(league, EspnSummary.Phase.FINAL, c.phase)
            assertEquals(league, "AVAILABLE", c.dto.availability)
            assertEquals(league, id, c.dto.eventId)
            assertNull(league, c.dto.refreshAfterSeconds) // a final needs no refresh
            assertNull(league, c.dto.situation) // live only
            val d = GameCenterApi.toDomain(c.dto)
            assertEquals(league, GameCenterPhase.FINAL, d.phase)
            assertTrue("$league team stats", d.teamStats.size >= 5)
            assertTrue("$league team stats have both sides", d.teamStats.all { it.away != null && it.home != null })
            assertTrue("$league game leaders", d.leaders.isNotEmpty())
            assertEquals("$league box score: both teams", setOf(GameCenterSide.AWAY, GameCenterSide.HOME), d.playerGroups.map { it.side }.toSet())
            for (g in d.playerGroups) {
                assertTrue("$league ${g.label}", g.columns.isNotEmpty() && g.rows.isNotEmpty())
                assertTrue("$league ${g.label} rows", g.rows.all { it.athleteName.isNotBlank() && (it.values.isEmpty() || it.values.size == g.columns.size) })
            }
            assertTrue("$league no provider image or id leaks", d.leaders.all { it.headshotUrl == null })
        }
    }

    @Test fun sportSpecificStatsMatchTheBackendKeys() {
        val football = detail("nfl").teamStats.map { it.key }
        assertEquals(listOf("totalYards", "passingYards", "rushingYards", "firstDowns"), football.take(4))
        val basketball = detail("nba")
        assertEquals("fieldGoals", basketball.teamStats.first().key)
        val fg = basketball.teamStats.first { it.key == "fieldGoals" }
        assertTrue("45-84" in listOf(fg.away, fg.home)) // the real box score value, unchanged
        val hockey = detail("nhl").teamStats.map { it.key }
        assertEquals(listOf("shots", "powerPlay"), hockey.take(2)) // power play inserted second, as the backend does
        val hockeyPp = detail("nhl").teamStats.first { it.key == "powerPlay" }
        assertTrue(hockeyPp.away!!.matches(Regex("\\d+/\\d+")) && hockeyPp.home!!.matches(Regex("\\d+/\\d+")))
        val baseball = detail("mlb").teamStats
        assertEquals(listOf("hits", "homeRuns", "rbi"), baseball.map { it.key }.take(3))
        // R-H-E: hits are already a team stat; errors join from the line-score extras (Errors, 0 — 1).
        val errors = baseball.single { it.key == "errors" }
        assertEquals("0" to "1", errors.away to errors.home)
        assertEquals(tv.own.owntv.R.string.sports_gc_stat_errors, errors.labelRes)
    }

    @Test fun leadersAreTheGamesOwnWithValueAndLine() {
        val nba = detail("nba").leaders.first { it.key == "points" }
        assertEquals("Points", nba.label)
        assertTrue(nba.value!!.toInt() > 0)
        assertNotNull(nba.summary) // "8/12 FG, 2/2 FT"
        val nfl = detail("nfl").leaders.first { it.key == "passingYards" }
        assertEquals("Passing", nfl.label)
        assertTrue(nfl.athleteName.isNotBlank() && nfl.value!!.toInt() > 0)
        val nhl = detail("nhl").leaders.first { it.key == "goals" }
        assertEquals("2", nhl.value) // no mainStat: the display value
        // Baseball has no leaders block: derived from the box score like the backend (batting + pitching).
        val mlb = detail("mlb").leaders.map { it.key }
        assertEquals(listOf("batting", "pitching"), mlb)
        assertTrue(detail("mlb").leaders.first { it.key == "pitching" }.value!!.endsWith(" IP"))
    }

    @Test fun scoringPlaysPerSport() {
        val nfl = detail("nfl").scoring
        assertEquals(6, nfl.size)
        assertTrue(nfl.all { it.periodLabel!!.matches(Regex("Q[1-4]|OT")) && it.side != null && it.text.isNotBlank() })
        assertEquals(9, detail("ncaaf").scoring.size)
        val nhl = detail("nhl").scoring
        assertEquals(9, nhl.size) // 6-3
        assertTrue(nhl.all { it.periodLabel!!.endsWith(" Period") || it.periodLabel == "OT" || it.periodLabel == "SO" })
        val mlb = detail("mlb").scoring
        assertTrue(mlb.isNotEmpty() && mlb.all { it.periodLabel!!.startsWith("Top ") || it.periodLabel!!.startsWith("Bottom ") })
        assertTrue(detail("nba").scoring.isEmpty()) // basketball: the line score covers it
    }

    // ---- live and pre-game (derived from the real files) ------------------------------------------------------

    @Test fun aLiveGameGetsTheLiveRefreshAndSituation() {
        for (league in all) {
            val c = convert(league, withState(league, "in", "STATUS_IN_PROGRESS"))
            assertEquals(league, EspnSummary.Phase.LIVE, c.phase)
            assertEquals(league, 30L, c.dto.refreshAfterSeconds)
            val d = GameCenterApi.toDomain(c.dto)
            assertEquals(GameCenterPhase.LIVE, d.phase)
            assertTrue(league, d.teamStats.isNotEmpty())
            when (league) {
                "nba", "wnba", "ncaab", "nhl" -> assertNotNull("$league last play", d.live?.lastPlay)
                "nfl", "ncaaf" -> assertEquals("football", c.dto.situation?.kind)
                "mlb" -> assertEquals("baseball", c.dto.situation?.kind)
            }
        }
    }

    @Test fun baseballLiveSituationOnlyWhatIsStated() {
        val j = JSONObject(withState("mlb", "in", "STATUS_IN_PROGRESS"))
        j.put("situation", JSONObject().put("balls", 2).put("strikes", 1).put("outs", 2).put("onFirst", true).put("onSecond", false)
            .put("onThird", JSONObject().put("playerId", 1)))
        val live = detail("mlb", j.toString()).live!!
        assertEquals(Triple(2, 1, 2), Triple(live.balls, live.strikes, live.outs))
        assertEquals(Triple(true, false, true), Triple(live.onFirst, live.onSecond, live.onThird))
        val none = detail("mlb", withState("mlb", "in", "STATUS_IN_PROGRESS")).live
        assertTrue(none == null || (none.outs == null && none.balls == null && none.onFirst == null))
    }

    @Test fun preGameShowsNoGameStatsAndOnlySeasonLeaders() {
        for (league in all) {
            val c = convert(league, withState(league, "pre", "STATUS_SCHEDULED"))
            assertEquals(league, EspnSummary.Phase.PREGAME, c.phase)
            assertEquals(league, 600L, c.dto.refreshAfterSeconds)
            assertTrue(league, c.dto.teamStats.isEmpty() && c.dto.boxScore.isEmpty() && c.dto.scoring.isEmpty())
            val d = GameCenterApi.toDomain(c.dto)
            assertTrue("$league: season leaders are never shown as this game's", d.leaders.isEmpty())
            assertEquals(GameCenterPhase.UPCOMING, d.phase)
        }
    }

    @Test fun postponedOrCanceledIsUnavailable() {
        val c = convert("nba", withState("nba", "post", "STATUS_POSTPONED"))
        assertEquals(EspnSummary.Phase.OTHER, c.phase)
        assertEquals(GameCenterAvailability.UNAVAILABLE, GameCenterApi.toDomain(c.dto).availability)
    }

    // ---- missing or bad data -----------------------------------------------------------------------------------

    @Test fun missingSectionsAreHiddenNotInvented() {
        val j = JSONObject(saved("nba"))
        j.remove("leaders"); j.remove("plays")
        j.getJSONObject("boxscore").remove("players")
        val d = detail("nba", j.toString())
        assertEquals(GameCenterAvailability.AVAILABLE, d.availability)
        assertTrue(d.leaders.isEmpty() && d.playerGroups.isEmpty() && d.scoring.isEmpty())
        assertTrue(d.teamStats.isNotEmpty())
        j.remove("boxscore")
        val bare = detail("nba", j.toString())
        assertTrue(bare.teamStats.isEmpty())
        // A stat one side lacks stays one-sided (the preview drops it; nothing is filled in).
        val k = JSONObject(saved("nba"))
        val stats = k.getJSONObject("boxscore").getJSONArray("teams").getJSONObject(0).getJSONArray("statistics")
        val kept = JSONArray((0 until stats.length()).map { stats.getJSONObject(it) }.filter { it.optString("name") != "assists" })
        k.getJSONObject("boxscore").getJSONArray("teams").getJSONObject(0).put("statistics", kept)
        val assists = detail("nba", k.toString()).teamStats.first { it.key == "assists" }
        assertTrue((assists.away == null) != (assists.home == null))
        assertFalse(GameCenterPresentation.visibleTeamStats(listOf(assists)).any())
    }

    @Test fun unusableBodiesAndIdsGiveNothing() {
        assertNull(EspnSummary.convert("not json", "nba", id))
        assertNull(EspnSummary.convert("{}", "nba", id))
        assertNull(EspnSummary.convert(saved("nba"), "ncaaw", id)) // WAS "epl" (14 Dec 2026: soccer is on the device feed now); an unmapped league keeps the check
        assertNull(EspnSummary.convert(saved("nba"), "ufc", id))
        assertEquals("https://site.api.espn.com/apis/site/v2/sports/basketball/nba/summary?event=401909452", EspnSummary.url("nba", "401909452"))
        assertEquals("https://site.api.espn.com/apis/site/v2/sports/basketball/mens-college-basketball/summary?event=401925704", EspnSummary.url("ncaab", "401925704"))
        assertNull(EspnSummary.url("nba", "401909452&x=1"))
        assertNull(EspnSummary.url("nba", ""))
        assertNull(EspnSummary.url("ncaaw", "1")) // WAS "epl" (soccer summaries are on the device since 14 Dec 2026)
    }

    @Test fun boxColumnsFollowTheStatedLabelsNotTheKeys() {
        // Live NFL (device check 6 Dec): passing states one key more than its labels and each player's values;
        // the whole group was dropped. Columns follow the labels; a row is kept only when its values line up.
        fun reshaped(edit: (JSONObject) -> Unit): String {
            val j = JSONObject(saved("nfl"))
            val teams = j.getJSONObject("boxscore").getJSONArray("players")
            for (t in 0 until teams.length()) {
                val stats = teams.getJSONObject(t).getJSONArray("statistics")
                for (i in 0 until stats.length()) stats.getJSONObject(i).takeIf { it.optString("name") == "passing" }?.let(edit)
            }
            return j.toString()
        }
        val extraKey = detail("nfl", reshaped { it.getJSONArray("keys").put("someNewStat") })
        val passing = extraKey.playerGroups.filter { it.label == "Passing" }
        assertEquals(2, passing.size)
        assertEquals(listOf("C/ATT", "YDS", "AVG", "TD", "INT", "SACKS", "QBR", "RTG"), passing[0].columns)
        assertTrue(passing.all { g -> GameCenterPresentation.boxRows(g).isNotEmpty() })
        // Values that do not line up with the labels: no line is shown for them (nothing shifted or guessed).
        val shortLabels = detail("nfl", reshaped { val l = it.getJSONArray("labels"); l.remove(l.length() - 1) })
        assertTrue(shortLabels.playerGroups.filter { it.label == "Passing" }.all { g -> GameCenterPresentation.boxRows(g).isEmpty() })
    }

    @Test fun missingOrPartialStatLinesAreHiddenNeverShiftedOrZeroFilled() {
        val j = JSONObject(saved("nfl"))
        val team = j.getJSONObject("boxscore").getJSONArray("players").getJSONObject(0)
        val groups = team.getJSONArray("statistics")
        val rushing = (0 until groups.length()).map { groups.getJSONObject(it) }.first { it.optString("name") == "rushing" }
        val athletes = rushing.getJSONArray("athletes")
        val n = rushing.getJSONArray("labels").length()
        val full = athletes.getJSONObject(0)
        athletes.put(JSONObject().put("athlete", JSONObject(full.getJSONObject("athlete").toString()).put("displayName", "No Stats")))
        athletes.put(JSONObject().put("athlete", JSONObject(full.getJSONObject("athlete").toString()).put("displayName", "Short Line"))
            .put("stats", JSONArray(listOf("1"))))
        athletes.put(JSONObject().put("athlete", JSONObject(full.getJSONObject("athlete").toString()).put("displayName", "All Null"))
            .put("stats", JSONArray().apply { repeat(n) { put(JSONObject.NULL) } }))
        val group = detail("nfl", j.toString()).playerGroups.first { g -> g.label == "Rushing" && g.rows.any { it.athleteName == "No Stats" } }
        val shown = GameCenterPresentation.boxRows(group)
        // No line, a short line and an all-null line: none shown, nothing shifted into other columns or zero-filled.
        assertEquals(listOf(false, false, false), listOf("No Stats", "Short Line", "All Null").map { n -> shown.any { it.athleteName == n } })
        assertTrue(shown.isNotEmpty())
        assertTrue(shown.all { r -> r.values.size == group.columns.size })
        assertEquals(group.columns.size, n)
    }
}
