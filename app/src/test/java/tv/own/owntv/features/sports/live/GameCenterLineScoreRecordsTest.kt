package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.sports.live.GameCenterTestData.NBA
import tv.own.owntv.features.sports.live.GameCenterTestData.MLB
import tv.own.owntv.features.sports.live.GameCenterTestData.NFL
import tv.own.owntv.features.sports.live.GameCenterTestData.detail
import tv.own.owntv.features.sports.live.GameCenterTestData.game
import tv.own.owntv.features.sports.live.GameCenterTestData.ready
import tv.own.owntv.features.sports.live.GameCenterTestData.stat

/** Phase C: period-by-period scoring and team records (scoreboard, device summary, backend), and their display rules. */
class GameCenterLineScoreRecordsTest {

    private fun res(path: String): String = requireNotNull(javaClass.classLoader!!.getResource(path)) { path }.readText()
    private fun summary(league: String) = GameCenterApi.toDomain(EspnSummary.convert(res("sports/espn/summary_${league}_final.json"), league, "evt_1")!!.dto)
    private fun board(league: String, day: String) = EspnScoreboard.parse(res("sports/espn/board_${league}_$day.json"), EspnScoreboard.pathFor(league)!!, 0L)

    // ---- the scoreboard (every game, no extra request) ------------------------------------------------------

    @Test fun scoreboardRecordsAndPeriodScoresFromRealAnswers() {
        val det = board("nba", "20261205").single { it.home.abbreviation == "DET" }
        assertEquals("14-8" to "15-8", det.home.record to det.away.record)
        assertEquals(listOf("28", "31", "23", "21"), det.home.lineScores)
        assertEquals(listOf("25", "26", "38", "28"), det.away.lineScores)
        val nyi = board("nhl", "20261207").single { it.home.abbreviation == "NYI" }
        assertEquals("14-10-5", nyi.home.record) // hockey: wins-losses-OT losses
        assertTrue(nyi.home.lineScores.isEmpty()) // not played yet
        val ncaab = board("ncaab", "20261207")
        assertTrue(ncaab.any { it.away.record == null }) // a team the feed gives no record: none shown
        val uga = board("ncaaf", "20261205").single { it.home.abbreviation == "UGA" }
        assertEquals(listOf("10", "14", "0", "10"), uga.home.lineScores)
    }

    @Test fun onlyPlainRecordsAndPeriodScoresAreKept() {
        fun rec(json: String) = EspnScoreboard.recordOf(org.json.JSONArray(json))
        assertEquals("9-3", rec("""[{"type":"home","summary":"4-3"},{"type":"total","summary":"9-3"}]"""))
        assertEquals("9-3", rec("""[{"name":"overall","summary":"9-3"}]"""))
        assertNull(rec("""[{"type":"total","summary":"N/A"}]"""))
        assertNull(rec("""[{"type":"home","summary":"4-3"}]"""))
        assertNull(rec("[]"))
        val lines = EspnScoreboard.lineScoresOf(org.json.JSONArray("""[{"displayValue":"7"},{"value":3.0},{"displayValue":"X"},{}]"""))
        assertEquals(listOf("7", "3", null, null), lines)
    }

    // ---- device summaries, every sport ---------------------------------------------------------------------

    @Test fun summaryPeriodLabelsPerSport() {
        assertEquals(listOf("1", "2", "3", "4"), summary("nba").lineScore!!.labels)
        assertEquals(listOf("1", "2", "3", "4"), summary("wnba").lineScore!!.labels)
        assertEquals(listOf("1", "2"), summary("ncaab").lineScore!!.labels) // college: halves
        assertEquals(listOf("1", "2", "3", "4"), summary("nfl").lineScore!!.labels)
        assertEquals(listOf("1", "2", "3", "4"), summary("ncaaf").lineScore!!.labels)
        assertEquals(listOf("1", "2", "3"), summary("nhl").lineScore!!.labels)
        val mlb = summary("mlb").lineScore!!
        assertEquals((1..9).map { "$it" }, mlb.labels)
        assertNull(mlb.home[8]) // the home side did not bat in the 9th: blank, not 0
        assertEquals(listOf("1", "3", "0", "0", "0", "0", "0", "0", "0"), mlb.away)
        val nba = summary("nba").lineScore!!
        assertEquals(listOf("25", "26", "38", "28"), nba.away) // BOS 117
    }

    @Test fun overtimeAndShootoutLabels() {
        assertEquals(listOf("1", "2", "3", "4", "OT", "2OT"), EspnSummary.lineLabels("nba", 6))
        assertEquals(listOf("1", "2", "OT"), EspnSummary.lineLabels("ncaab", 3))
        assertEquals(listOf("1", "2", "3", "OT", "SO"), EspnSummary.lineLabels("nhl", 5))
        assertEquals((1..11).map { "$it" }, EspnSummary.lineLabels("mlb", 11)) // extra innings are innings
        assertNull(EspnSummary.lineLabels("epl", 2))
    }

    @Test fun summaryRecordsEveryLeague() {
        assertEquals("15-8" to "14-8", summary("nba").let { it.awayRecord to it.homeRecord })
        assertEquals("10-16-3" to "17-10-1", summary("nhl").let { it.awayRecord to it.homeRecord })
        assertEquals("74-88" to "77-85", summary("mlb").let { it.awayRecord to it.homeRecord })
        for (league in listOf("ncaaf", "ncaab", "nfl", "wnba")) {
            val d = summary(league)
            assertTrue(league, d.awayRecord!!.matches(Regex("\\d+-\\d+")) && d.homeRecord!!.matches(Regex("\\d+-\\d+")))
        }
    }

    @Test fun aPreGameSummaryHasRecordsButNoPeriods() {
        val j = JSONObject(res("sports/espn/summary_nba_final.json"))
        j.getJSONObject("header").getJSONArray("competitions").getJSONObject(0).getJSONObject("status").getJSONObject("type").put("state", "pre").put("name", "STATUS_SCHEDULED")
        val d = GameCenterApi.toDomain(EspnSummary.convert(j.toString(), "nba", "evt_1")!!.dto)
        assertNull(d.lineScore)
        assertEquals("15-8", d.awayRecord)
    }

    // ---- the backend's own line score (was not read before) ------------------------------------------------

    @Test fun backendLineScoreIsParsed() {
        fun map(name: String): GameCenterDetail {
            val body = res("sports/gamecenter/$name.json")
            return GameCenterApi.toDomain(GameCenterApi.parse(body, JSONObject(body).getJSONObject("event").getString("id"))!!)
        }
        assertEquals(GameCenterLineScore(listOf("1", "2", "3"), listOf("3", "2", "0"), listOf("0", "1", "1")), map("nhl_live").lineScore)
        assertEquals(GameCenterLineScore(listOf("1", "2"), listOf("19", "9"), listOf("14", "12")), map("wnba_live").lineScore)
        assertNull(map("nhl_pregame_season").lineScore)
        assertNull(map("nhl_final").awayRecord) // the backend contract has no records
    }

    @Test fun inconsistentTablesAreNotShown() {
        assertNull(GameCenterLineScore.of(listOf("1", "2"), listOf("1"), listOf("1", "2")))
        assertNull(GameCenterLineScore.of(emptyList(), emptyList(), emptyList()))
        assertNull(GameCenterLineScore.of(listOf("1"), listOf(null), listOf(" ")))
        assertEquals(listOf("1", null), GameCenterLineScore.of(listOf("1", "2"), listOf("1", " "), listOf("0", "0"))!!.away)
    }

    // ---- the scoreboard completes a backend snapshot --------------------------------------------------------

    private val ref = SportsEspnRefs.Ref("nba", "401909452", NativeMatchState.POST, 0L, "15-8", "14-8", listOf("25", "26", "38", "28"), listOf("28", "31", "23", "21"))

    private fun source(answer: GameCenterFetch, r: SportsEspnRefs.Ref = ref) = DeviceSummaryGameCenterSource(
        { answer }, EspnSummaryClient({ error("no ESPN request expected") }, EspnAccess(), { true }), { true }, { r },
    )

    @Test fun aKeptBackendSnapshotGetsRecordsAndThePeriodsFromTheScoreboard() = runBlocking {
        val backend = GameCenterFetch.Loaded(GameCenterDetail("evt_0123456789abcdef0123", GameCenterAvailability.AVAILABLE, phase = GameCenterPhase.FINAL))
        val d = (source(backend).fetch("evt_0123456789abcdef0123") as GameCenterFetch.Loaded).detail
        assertEquals("15-8" to "14-8", d.awayRecord to d.homeRecord)
        assertEquals(GameCenterLineScore(listOf("1", "2", "3", "4"), ref.awayLine, ref.homeLine), d.lineScore)
    }

    @Test fun theBackendsOwnLineIsKeptUnlessTheScoreboardHasMorePeriods() = runBlocking {
        val own = GameCenterLineScore(listOf("1", "2", "3", "4"), listOf("25", "26", "38", "27"), listOf("28", "31", "23", "21"))
        val backend = GameCenterFetch.Loaded(GameCenterDetail("evt_0123456789abcdef0123", GameCenterAvailability.AVAILABLE, phase = GameCenterPhase.FINAL, lineScore = own))
        assertEquals(own, (source(backend).fetch("evt_0123456789abcdef0123") as GameCenterFetch.Loaded).detail.lineScore)
        val ot = ref.copy(awayLine = ref.awayLine + "9", homeLine = ref.homeLine + "4")
        assertEquals(listOf("1", "2", "3", "4", "OT"), (source(backend, ot).fetch("evt_0123456789abcdef0123") as GameCenterFetch.Loaded).detail.lineScore!!.labels)
    }

    @Test fun aScheduledGameGetsRecordsButNoPeriods() = runBlocking {
        val pre = ref.copy(state = NativeMatchState.PRE, awayLine = emptyList(), homeLine = emptyList())
        val backend = GameCenterFetch.Loaded(GameCenterDetail("evt_0123456789abcdef0123", GameCenterAvailability.AVAILABLE, phase = GameCenterPhase.UPCOMING))
        val d = (source(backend, pre).fetch("evt_0123456789abcdef0123") as GameCenterFetch.Loaded).detail
        assertNull(d.lineScore)
        assertEquals("15-8", d.awayRecord)
    }

    // ---- presentation --------------------------------------------------------------------------------------

    private val line4 = GameCenterLineScore(listOf("1", "2", "3", "4"), listOf("7", "7", "7", "0"), listOf("3", "7", "0", "7"))

    @Test fun previewShowsRecordsAndACompactPeriodRowOnlyForPlayedGames() {
        val d = detail(stats = listOf(stat("totalYards"), stat("passingYards"), stat("rushingYards"))).copy(lineScore = line4, awayRecord = "9-3", homeRecord = "7-5")
        val live = GameCenterPresentation.preview(game(), NFL, ready(d))
        assertEquals(line4, live.lineScore)
        assertEquals(2, live.teamStats.size) // one comparison fewer beside the period row
        assertEquals("9-3" to "7-5", live.awayRecord to live.homeRecord)
        val scheduled = GameCenterPresentation.preview(game(status = SportsEventStatus.SCHEDULED, awayScore = null, homeScore = null), NFL, ready(d))
        assertNull(scheduled.lineScore)
        assertEquals("9-3", scheduled.awayRecord) // records also before the game
        val none = GameCenterPresentation.preview(game(), NFL, ready(detail(stats = listOf(stat("totalYards")))))
        assertNull(none.lineScore)
        assertNull(none.awayRecord)
        assertEquals(1, none.teamStats.size)
    }

    @Test fun baseballInningsAreNotSqueezedIntoThePreview() {
        val nine = GameCenterLineScore((1..9).map { "$it" }, List(9) { "0" }, List(9) { "1" })
        val p = GameCenterPresentation.preview(game(league = "mlb"), MLB, ready(detail(stats = listOf(stat("hits"))).copy(lineScore = nine)))
        assertNull(p.lineScore)
        assertEquals(1, p.teamStats.size)
    }

    @Test fun gameStatsIsOfferedOnlyWithSomethingToShow() {
        assertFalse(GameCenterPresentation.hasGameStats(null))
        // Restored fields (14 Dec 2026): the full team comparison has its own Game stats tab.
        assertTrue(GameCenterPresentation.hasGameStats(detail(stats = listOf(stat("a")))))
        assertFalse(GameCenterPresentation.hasGameStats(detail()))
        assertTrue(GameCenterPresentation.hasGameStats(detail().copy(lineScore = line4)))
        assertTrue(GameCenterPresentation.hasGameStats(detail().copy(scoring = listOf(GameCenterScoringPlay("Q1", "4:00", GameCenterSide.AWAY, "TD")))))
        val dnpOnly = GameCenterPlayerGroup(GameCenterSide.AWAY, "Players", listOf("MIN", "PTS"), listOf(GameCenterPlayerRow("A. Bench", emptyList())))
        assertFalse(GameCenterPresentation.hasGameStats(detail().copy(playerGroups = listOf(dnpOnly))))
        assertFalse(GameCenterPresentation.hasGameStats(GameCenterDetail("evt_1", GameCenterAvailability.PENDING, lineScore = line4)))
        assertTrue(GameCenterPresentation.hasGameStats(summary("nba")))
    }

    @Test fun boxScoreColumnsFitAndKeepTheKeyOnes() {
        val nba = summary("nba").playerGroups.first()
        assertEquals(nba.columns.indices.toList(), GameCenterPresentation.boxColumns(nba.columns)) // 14 fit
        val skaters = summary("nhl").playerGroups.first { it.columns.size > GameCenterPresentation.MAX_BOX_COLUMNS }
        val shown = GameCenterPresentation.boxColumns(skaters.columns).map { skaters.columns[it] }
        assertEquals(GameCenterPresentation.MAX_BOX_COLUMNS, shown.size)
        assertTrue(shown.containsAll(listOf("G", "A", "TOI", "PIM")))
        assertEquals(shown, skaters.columns.filter { it in shown }) // original order kept
        // a did-not-play row has no stat line: not listed (nothing filled in)
        val rows = GameCenterPresentation.boxRows(GameCenterPlayerGroup(GameCenterSide.HOME, "Players", listOf("MIN"), listOf(GameCenterPlayerRow("A", listOf("12")), GameCenterPlayerRow("B", emptyList()))))
        assertEquals(listOf("A"), rows.map { it.athleteName })
        assertTrue(summary("nba").playerGroups.all { g -> GameCenterPresentation.boxRows(g).all { it.values.size == g.columns.size } })
        assertEquals(NBA.sport, "basketball")
    }

    @Test fun theStatsPanelFollowsADetailThatArrivesAfterItOpened() {
        // Device check 6 Dec: opened before the summary arrived, the panel kept "no tab" (blank table) and focus
        // fell through to the rail behind it. The tab shown is derived from the current detail, and focus moves to
        // the tabs when they appear (the line score holds it until then).
        val ui = java.io.File("src/main/java/tv/own/owntv/features/sports/live/SportsGameStatsUi.kt")
            .let { if (it.exists()) it else java.io.File("app/" + it.path) }.readText()
        assertTrue(ui.contains("chosen?.takeIf { name -> tabs.any { it.name == name } } ?: tabs.firstOrNull()?.name"))
        assertTrue(ui.contains("LaunchedEffect(hasTabs)"))
        assertTrue(ui.contains("Modifier.fillMaxWidth().focusRequester(holder).focusable()"))
        assertFalse(ui.contains("mutableStateOf(tabs.firstOrNull()"))
    }

    @Test fun gameDetailsReseatsFocusWhenItsActionsArriveAfterOpening() {
        // Device check 6 Dec: details opened with Close alone (channels still being verified); the focused Close
        // left when Watch / Select channel arrived, and focus fell to the sidebar behind the dialog.
        assertEquals(listOf(SportsEventAction.CLOSE), SportsEventPresentation.detailActions(0, true))
        assertEquals(SportsEventAction.WATCH, SportsEventPresentation.detailActions(2, true).first())
        val ui = java.io.File("src/main/java/tv/own/owntv/features/sports/live/SportsEventUi.kt")
            .let { if (it.exists()) it else java.io.File("app/" + it.path) }.readText()
        val details = ui.substring(ui.indexOf("fun SportsEventDetails("))
        assertTrue(details.contains("LaunchedEffect(actions.firstOrNull())"))
        assertTrue(details.contains("if (focusInside) return@LaunchedEffect"))
        // Five buttons do not fit one line: the action row wraps instead of squeezing Close away.
        assertTrue(details.contains("FlowRow(\n                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),"))
        assertTrue(details.contains(".trapAllFocusExit().onFocusChanged { focusInside = it.hasFocus }.focusGroup()"))
        assertFalse(details.substring(0, details.indexOf("BackHandler")).contains("LaunchedEffect(Unit) { runCatching { firstAction.requestFocus() } }"))
    }
}
