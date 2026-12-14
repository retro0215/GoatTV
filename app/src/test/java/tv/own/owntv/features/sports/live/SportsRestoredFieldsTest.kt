package tv.own.owntv.features.sports.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.sports.live.GameCenterTestData.MLB
import tv.own.owntv.features.sports.live.GameCenterTestData.NFL
import tv.own.owntv.features.sports.live.GameCenterTestData.game

/**
 * Restored ESPN fields (owner, 14 Dec 2026): attendance, officials, venue, probable starters, scoring-play scores, box
 * score totals, full team stats and team records on cards, on BOTH paths: the backend Game Center contract
 * (sports-service `espn_gamecenter.ts` `gameInfoOf` / `probablesOf`, real captures in resources/sports/gamecenter) and
 * the device summary / scoreboard (recorded ESPN answers in resources/sports/espn). No brand logic is involved: every
 * brand runs the same code. Offline only.
 */
class SportsRestoredFieldsTest {

    private fun res(path: String): String = requireNotNull(javaClass.classLoader!!.getResource(path)) { path }.readText()
    private fun device(league: String, file: String = "sports/espn/summary_${league}_final.json") =
        GameCenterApi.toDomain(requireNotNull(EspnSummary.convert(res(file), league, "evt_1")) { file }.dto)
    private fun backend(name: String): GameCenterDetail {
        val body = res("sports/gamecenter/$name.json")
        return GameCenterApi.toDomain(requireNotNull(GameCenterApi.parse(body, JSONObject(body).getJSONObject("event").getString("id"))))
    }

    // ---- game info: attendance, officials, venue ------------------------------------------------------------

    @Test fun deviceSummaryGameInfoForEveryLeagueFromRecordings() {
        val expected = mapOf(
            "mlb" to Triple("Nationals Park", 23753, 4), "nba" to Triple("Little Caesars Arena", 19033, 3),
            "ncaab" to Triple("Fertitta Center", 7035, 3), "ncaaf" to Triple("Mercedes-Benz Stadium", 78443, 0),
            "nfl" to Triple("SoFi Stadium", 72662, 7), "nhl" to Triple("TD Garden", 17850, 4), "wnba" to Triple("Gateway Center", 3614, 3),
        )
        for ((league, e) in expected) {
            val info = requireNotNull(device(league).gameInfo) { league }
            assertEquals(league, e.first, info.venue)
            assertEquals(league, e.second, info.attendance)
            assertEquals(league, e.third, info.officials.size)
        }
        assertEquals(listOf("Jen Pawol", "James Hoye", "Sean Barber", "Austin Jones"), device("mlb").gameInfo!!.officials) // spaces tidied
    }

    @Test fun zeroOrMissingAttendanceIsNotShown() {
        val ucl = device("ucl", "sports/espn/backend/summary_ucl_post.json").gameInfo!!
        assertNull(ucl.attendance) // ESPN states 0
        assertEquals(1, ucl.officials.size)
        assertNull(device("ncaaf", "sports/espn/backend/summary_live_ncaaf.json").gameInfo!!.attendance) // not stated
        assertEquals(28587, device("mls", "sports/espn/backend/summary_mls_post.json").gameInfo!!.attendance)
        assertNull(GameCenterGameInfo.of(" ", 0, listOf("", " ")))
    }

    @Test fun backendGameInfoFromRealCaptures() {
        val nhl = backend("nhl_final").gameInfo!!
        assertEquals("Little Caesars Arena", nhl.venue)
        assertEquals(listOf("Kelly Sutherland", "Trevor Hanson", "Libor Suchanek", "Kilian McNamara"), nhl.officials)
        assertNull(nhl.attendance) // null in the capture: never shown
        val ncaaf = backend("ncaaf_live_possession").gameInfo!!
        assertEquals("Lane Stadium", ncaaf.venue)
        assertTrue(ncaaf.officials.isEmpty())
        assertNull(backend("nfl_pending").gameInfo) // pending: nothing
    }

    @Test fun backendAttendanceWhenStated() {
        val body = """{"event":{"id":"evt_00000000000000000001"},"gameCenter":{"availability":"AVAILABLE","phase":"FINAL",
            "gameInfo":{"venue":"Nationals Park","attendance":23753,"officials":["Jen Pawol",null,"  "]}}}"""
        val d = GameCenterApi.toDomain(GameCenterApi.parse(body, "evt_00000000000000000001")!!)
        assertEquals(GameCenterGameInfo("Nationals Park", 23753, listOf("Jen Pawol")), d.gameInfo)
    }

    @Test fun venueFallsBackToGameInfoOnlyWhenTheEventHasNone() {
        val e = game(status = SportsEventStatus.FINAL)
        val d = GameCenterDetail("evt_1", GameCenterAvailability.AVAILABLE, gameInfo = GameCenterGameInfo("SoFi Stadium", null, emptyList()))
        assertEquals("AT&T Stadium", GameCenterPresentation.venue(e, d))
        assertEquals("SoFi Stadium", GameCenterPresentation.venue(e.copy(venueName = null), d))
        assertNull(GameCenterPresentation.venue(e.copy(venueName = null), d.copy(eventId = "evt_other"))) // another game's detail
        assertEquals("A, B", GameCenterPresentation.officialsLine(GameCenterGameInfo(null, null, listOf("A", "B"))))
        assertNull(GameCenterPresentation.officialsLine(null))
    }

    // ---- probable starters ----------------------------------------------------------------------------------

    @Test fun deviceMlbPregameSummaryProbablePitcher() {
        val c = EspnSummary.convert(res("sports/espn/backend/summary_mlb_pre.json"), "mlb", "evt_1")!!
        assertEquals(EspnSummary.Phase.PREGAME, c.phase)
        val d = GameCenterApi.toDomain(c.dto)
        assertEquals(listOf(GameCenterProbable(GameCenterSide.HOME, GameCenterProbable.PITCHER, "Parker Messick", null)), d.probables)
        assertEquals("Progressive Field", d.gameInfo!!.venue)
        // The final summary also lists them, but they are not tonight's facts once the game is played (backend rule).
        assertTrue(device("mlb").probables.isEmpty())
    }

    @Test fun scoreboardProbablesWithStatedStatLines() {
        val mlb = EspnScoreboard.parse(res("sports/espn/scoreboard_mlb_final.json"), EspnScoreboard.pathFor("mlb")!!, 0L).single()
        assertEquals(listOf(NativeProbable(GameCenterProbable.PITCHER, "Tyler Mahle", "0-0, 1.29")), mlb.home.probables)
        assertEquals(listOf(NativeProbable(GameCenterProbable.PITCHER, "Cristopher Sanchez", "0-0, 4.05")), mlb.away.probables)
        val nyi = EspnScoreboard.parse(res("sports/espn/board_nhl_20261207.json"), EspnScoreboard.pathFor("nhl")!!, 0L)
            .single { it.home.abbreviation == "NYI" }
        assertEquals(listOf(NativeProbable(GameCenterProbable.GOALIE, "Ilya Sorokin", null)), nyi.home.probables) // empty line: none
        assertEquals("Scott Wedgewood", nyi.away.probables.single().name)
    }

    private fun ref(state: NativeMatchState, away: List<NativeProbable> = emptyList(), home: List<NativeProbable> = emptyList()) =
        SportsEspnRefs.Ref("mlb", "1", state, 0L, awayProbables = away, homeProbables = home)

    @Test fun scoreboardProbablesFillOrCompleteAPregameDetailOnly() {
        val sp = GameCenterProbable.PITCHER
        val pre = GameCenterDetail("evt_1", GameCenterAvailability.AVAILABLE, phase = GameCenterPhase.UPCOMING)
        val board = ref(NativeMatchState.PRE, away = listOf(NativeProbable(sp, "Sean Manaea", "0-0, 4.05")), home = listOf(NativeProbable(sp, "DJ Herz", null)))
        assertEquals(
            listOf(GameCenterProbable(GameCenterSide.AWAY, sp, "Sean Manaea", "0-0, 4.05"), GameCenterProbable(GameCenterSide.HOME, sp, "DJ Herz", null)),
            GameCenterProbables.withScoreboard(pre, board),
        )
        // The detail's own list stays; only the same player's stated line is added.
        val own = pre.copy(probables = listOf(GameCenterProbable(GameCenterSide.AWAY, sp, "Sean Manaea")))
        assertEquals(listOf(GameCenterProbable(GameCenterSide.AWAY, sp, "Sean Manaea", "0-0, 4.05")), GameCenterProbables.withScoreboard(own, board))
        // Once play has started: never.
        assertTrue(GameCenterProbables.withScoreboard(pre, board.copy(state = NativeMatchState.IN)).isEmpty())
        assertTrue(GameCenterProbables.withScoreboard(pre.copy(phase = GameCenterPhase.LIVE), board).isEmpty())
    }

    @Test fun backendProbablesPregameOnly() {
        fun body(phase: String) = """{"event":{"id":"evt_00000000000000000001"},"gameCenter":{"availability":"AVAILABLE","phase":"$phase",
            "probables":[{"side":"home","label":"Probable Starting Pitcher","player":{"id":"ply_1","name":"Parker Messick"},"summary":null},
                         {"side":"nowhere","label":"Probable Starting Pitcher","player":{"name":"X"}}]}}"""
        val pre = GameCenterApi.toDomain(GameCenterApi.parse(body("PREGAME"), "evt_00000000000000000001")!!)
        assertEquals(listOf(GameCenterProbable(GameCenterSide.HOME, GameCenterProbable.PITCHER, "Parker Messick")), pre.probables)
        val live = GameCenterApi.toDomain(GameCenterApi.parse(body("LIVE"), "evt_00000000000000000001")!!)
        assertTrue(live.probables.isEmpty())
    }

    @Test fun previewShowsProbablesForUpcomingGamesOnly() {
        val p = listOf(GameCenterProbable(GameCenterSide.HOME, GameCenterProbable.PITCHER, "DJ Herz"), GameCenterProbable(GameCenterSide.AWAY, GameCenterProbable.PITCHER, "Sean Manaea"))
        val d = GameCenterDetail("evt_1", GameCenterAvailability.AVAILABLE, phase = GameCenterPhase.UPCOMING, probables = p)
        val upcoming = GameCenterPresentation.preview(game(league = "mlb", status = SportsEventStatus.SCHEDULED, awayScore = null, homeScore = null), MLB, GameCenterDetailState.Ready("evt_1", d))
        assertEquals(p, upcoming.probables)
        // Grouped by role, away first.
        assertEquals(listOf(GameCenterProbable.PITCHER to listOf(p[1], p[0])), GameCenterPresentation.probablesByRole(upcoming.probables))
        val live = GameCenterPresentation.preview(game(league = "mlb"), MLB, GameCenterDetailState.Ready("evt_1", d))
        assertTrue(live.probables.isEmpty())
    }

    // ---- scoring plays, box score totals, team stats --------------------------------------------------------

    @Test fun scoringPlaysCarryTheStatedRunningScore() {
        val nfl = device("nfl").scoring
        assertEquals("3" to "0", nfl.first().awayScore to nfl.first().homeScore)
        assertTrue(nfl.all { it.awayScore != null && it.homeScore != null })
        val nhl = device("nhl").scoring
        assertEquals("1" to "0", nhl.first().awayScore to nhl.first().homeScore)
        assertTrue(device("mlb").scoring.all { it.awayScore != null })
        // Soccer goals state no running score: none shown.
        assertTrue(device("epl", "sports/espn/backend/summary_epl_post.json").scoring.all { it.awayScore == null && it.homeScore == null })
        // Backend capture.
        val b = backend("nhl_final").scoring.first()
        assertEquals("1" to "0", b.awayScore to b.homeScore)
        assertEquals("0" to "7", backend("ncaaf_live_possession").scoring.first().let { it.awayScore to it.homeScore })
    }

    @Test fun boxScoreTotalsAsStated() {
        val passing = device("nfl").playerGroups.filter { it.label == "Passing" }
        assertEquals(listOf("28/43", "315", "7.3", "0", "2", "0-0", "--", "67.5"), passing.single { it.side == GameCenterSide.AWAY }.totals)
        assertEquals("14/22", passing.single { it.side == GameCenterSide.HOME }.totals!!.first())
        // Hockey skater groups state no totals: none.
        assertTrue(device("nhl").playerGroups.all { it.totals == null })
        // Backend: totals that do not line up with the columns are dropped.
        val body = """{"event":{"id":"evt_00000000000000000001"},"gameCenter":{"availability":"AVAILABLE","phase":"FINAL","boxScore":{
            "away":{"groups":[{"label":"Passing","columns":[{"key":"a","label":"C/ATT"},{"key":"b","label":"YDS"}],
              "rows":[{"player":{"name":"P"},"values":["1/2","10"]}],"totals":["1/2","10"]}]},
            "home":{"groups":[{"label":"Passing","columns":[{"key":"a","label":"C/ATT"},{"key":"b","label":"YDS"}],
              "rows":[{"player":{"name":"Q"},"values":["3/4","20"]}],"totals":["3/4"]}]}}}}"""
        val groups = GameCenterApi.toDomain(GameCenterApi.parse(body, "evt_00000000000000000001")!!).playerGroups
        assertEquals(listOf("1/2", "10"), groups.single { it.side == GameCenterSide.AWAY }.totals)
        assertNull(groups.single { it.side == GameCenterSide.HOME }.totals)
    }

    @Test fun fullTeamStatsMakeGameStatsAvailable() {
        val nfl = device("nfl")
        assertTrue(GameCenterPresentation.fullTeamStats(nfl.teamStats).size > GameCenterPresentation.MAX_TEAM_STATS)
        val statsOnly = GameCenterDetail("evt_1", GameCenterAvailability.AVAILABLE, teamStats = listOf(GameCenterTeamStat("shots", "Shots", "10", null)))
        assertTrue(GameCenterPresentation.hasGameStats(statsOnly)) // one stated side is still a stated value
        assertFalse(GameCenterPresentation.hasGameStats(statsOnly.copy(teamStats = listOf(GameCenterTeamStat("shots", "Shots", null, " ")))))
        assertFalse(GameCenterPresentation.hasGameStats(statsOnly.copy(availability = GameCenterAvailability.PENDING)))
    }

    // ---- team records on cards ------------------------------------------------------------------------------

    private val t0 = 1_796_500_000_000L

    private fun native(state: NativeMatchState = NativeMatchState.PRE, homeRecord: String? = "14-10-5", awayRecord: String? = "20-6-2") = NativeSportsMatch(
        "401", "nhl", t0, state, null,
        home = NativeCompetitor("New York Islanders", "Islanders", "NYI", if (state == NativeMatchState.PRE) null else "2", record = homeRecord),
        away = NativeCompetitor("Colorado Avalanche", "Avalanche", "COL", if (state == NativeMatchState.PRE) null else "3", record = awayRecord),
        updatedAtMs = t0, broadcasts = listOf(NativeBroadcast("ESPN+", "N")), venue = "UBS Arena",
    )

    private fun backendEvent(venue: String? = "UBS Arena", broadcasts: List<SportsBroadcast> = listOf(SportsBroadcast("MSG", "TV", "HOME", "msg"))) = SportsEvent(
        id = "evt_00000000000000000009", leagueId = "nhl", title = null,
        away = SportsTeam("nhl.col", "Colorado Avalanche", "Avalanche", "COL", null, null),
        home = SportsTeam("nhl.nyi", "New York Islanders", "Islanders", "NYI", null, null),
        startTimeMs = t0, status = SportsEventStatus.SCHEDULED, statusDetail = null, venueName = venue, priority = 50,
        broadcasts = broadcasts, updatedAtMs = t0 + 1,
    )

    @Test fun deviceEventsCarryTheScoreboardRecords() {
        val e = SportsHybridDiscovery.toEvent(native(), "nhl")!!
        assertEquals("14-10-5" to "20-6-2", e.home!!.record to e.away!!.record)
        assertEquals("UBS Arena", e.venueName)
        assertEquals(listOf(SportsBroadcast("ESPN+", "TV", "NATIONAL", null)), e.broadcasts)
        assertNull(SportsHybridDiscovery.toEvent(native(homeRecord = null), "nhl")!!.home!!.record) // not stated: none
    }

    @Test fun pairedBackendCardsGainRecordsAndKeepTheirOwnVenueAndBroadcasts() {
        val e = backendEvent()
        val out = SportsStatusOverlay.applyPaired(e, native())!!
        assertEquals("14-10-5" to "20-6-2", out.home!!.record to out.away!!.record)
        assertEquals(e.venueName, out.venueName)
        assertEquals(e.broadcasts, out.broadcasts)
        assertEquals(SportsEventStatus.SCHEDULED, out.status)
        // Already applied: nothing changes.
        assertNull(SportsStatusOverlay.applyPaired(out, native()))
        // Nothing stated by the feed: the card is untouched.
        assertNull(SportsStatusOverlay.applyPaired(e, native(homeRecord = null, awayRecord = null).copy(broadcasts = emptyList(), venue = null)))
    }

    @Test fun pairedBackendCardsWithoutVenueOrBroadcastsGetTheFeeds() {
        val out = SportsStatusOverlay.applyPaired(backendEvent(venue = null, broadcasts = emptyList()), native())!!
        assertEquals("UBS Arena", out.venueName)
        assertEquals(listOf(SportsBroadcast("ESPN+", "TV", "NATIONAL", null)), out.broadcasts)
    }

    @Test fun gameCenterRecordFallsBackToTheCardRecord() {
        val e = game(status = SportsEventStatus.SCHEDULED, awayScore = null, homeScore = null)
            .let { it.copy(away = it.away!!.copy(record = "9-4"), home = it.home!!.copy(record = "7-6")) }
        val noDetail = GameCenterPresentation.preview(e, NFL, GameCenterDetailState.Pending(e.id))
        assertEquals("9-4" to "7-6", noDetail.awayRecord to noDetail.homeRecord)
        val withDetail = GameCenterPresentation.preview(e, NFL, GameCenterDetailState.Ready(e.id, GameCenterDetail(e.id, GameCenterAvailability.AVAILABLE, awayRecord = "10-4")))
        assertEquals("10-4" to "7-6", withDetail.awayRecord to withDetail.homeRecord)
        assertSame(null, GameCenterPresentation.record(null, null))
        assertNotNull(GameCenterPresentation.record(" ", e.home))
    }
}
