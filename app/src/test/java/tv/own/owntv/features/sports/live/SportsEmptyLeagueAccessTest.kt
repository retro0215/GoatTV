package tv.own.owntv.features.sports.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Empty-league access (owner-approved fix, 14 Dec 2026). On the onn, 14 enabled leagues without games were never
 * visible: their rows had nothing focusable, so focus-driven scrolling never brought them on screen. Now:
 *  - every enabled league keeps a row (after the rows with games), with its league badge;
 *  - the row holds one focusable status card (reachable by D-pad, scrolled into view, OK does nothing, the sticky
 *    preview is untouched);
 *  - "No games scheduled" is shown only when the data is believed current; a failed refresh or a league whose
 *    backend data is UNAVAILABLE (failed / stale synchronization) says so instead.
 * Pure rules plus source checks of the row (the same in every brand).
 */
class SportsEmptyLeagueAccessTest {
    private val now = 1_800_000_000_000L
    private val h = 3_600_000L

    private fun league(id: String, short: String, order: Int, sport: String, state: SportsLeagueDataState = SportsLeagueDataState.UNKNOWN) =
        SportsLeague(id, short, short, order, sport, "team", dataState = state)

    private val nfl = league("nfl", "NFL", 1, "football", SportsLeagueDataState.OK)
    private val nba = league("nba", "NBA", 2, "basketball", SportsLeagueDataState.OK)
    private val wnba = league("wnba", "WNBA", 3, "basketball", SportsLeagueDataState.OK)
    private val mlb = league("mlb", "MLB", 4, "baseball", SportsLeagueDataState.UNAVAILABLE)
    private val ncaaf = league("college-football", "NCAAF", 5, "football")
    private val epl = league("eng.1", "EPL", 10, "soccer", SportsLeagueDataState.OK)
    private val mls = league("usa.1", "MLS", 11, "soccer", SportsLeagueDataState.UNAVAILABLE)

    private fun game(id: String, league: String) = SportsEvent(
        id = id, leagueId = league, title = null,
        home = SportsTeam(null, "Home $id", null, "H", null, null), away = SportsTeam(null, "Away $id", null, "A", null, null),
        status = SportsEventStatus.SCHEDULED, startTimeMs = now + h, updatedAtMs = now - 60_000L,
        statusDetail = null, venueName = null, priority = 0, broadcasts = emptyList(),
    )

    private fun slate(leagues: List<SportsLeague>, vararg events: SportsEvent) =
        SportsSlate(leagues, emptyList(), events.associateBy { it.id }, "c", now, now)

    private fun rows(s: SportsSlate) =
        SportsSlateLogic.sections(s, "", "Popular", mapOf("soccer" to "Soccer"), nowMs = now, includeEmptyLeagues = true)

    // ---- every enabled league stays accessible ------------------------------------------------------------------

    @Test fun everyEnabledLeagueHasARowWithItsBadgeAndEmptyRowsFollowPopulatedOnes() {
        val r = rows(slate(listOf(nfl, nba, wnba, mlb, ncaaf, epl, mls), game("g1", "nba")))
        // Populated first; then every other enabled league (in the screen's existing preferred order), none dropped.
        assertEquals("league:nba", r.first().key)
        assertEquals(setOf("league:nfl", "league:wnba", "league:mlb", "league:college-football", "sport:soccer"), r.drop(1).map { it.key }.toSet())
        assertEquals(6, r.size)
        assertFalse(r.first().isEmptyLeague)
        assertTrue(r.drop(1).all { it.isEmptyLeague })
        // Single-league rows carry their league (the header draws its badge); the sport group lists its competitions.
        r.filter { it.key.startsWith("league:") }.forEach { assertNotNull(it.key, it.league) }
        assertEquals(listOf("eng.1", "usa.1"), r.single { it.key == "sport:soccer" }.competitions.map { it.id })
    }

    @Test fun whenNoLeagueHasGamesEveryLeagueStillHasARow() {
        val r = rows(slate(listOf(nfl, nba, epl)))
        assertEquals(listOf("league:nfl", "league:nba", "sport:soccer"), r.map { it.key })
        assertTrue(r.all { it.isEmptyLeague })
    }

    // ---- empty vs unavailable -----------------------------------------------------------------------------------

    @Test fun noGamesScheduledOnlyWhenTheDataIsBelievedCurrent() {
        val r = rows(slate(listOf(nfl, wnba, mlb, ncaaf, epl, mls), game("g1", "nfl"))).associateBy { it.key }
        assertEquals(SportsEmptyReason.NO_GAMES, SportsSlateLogic.emptyReason(r.getValue("league:wnba"), appStale = false))
        // Backend data failed / stale for this league: never "No games scheduled".
        assertEquals(SportsEmptyReason.UNAVAILABLE, SportsSlateLogic.emptyReason(r.getValue("league:mlb"), appStale = false))
        // Not reported (older backend / no monitor verdict) is not evidence of a failure.
        assertEquals(SportsEmptyReason.NO_GAMES, SportsSlateLogic.emptyReason(r.getValue("league:college-football"), appStale = false))
        // Soccer: EPL current, MLS unavailable → partly unavailable.
        assertEquals(SportsEmptyReason.PARTLY_UNAVAILABLE, SportsSlateLogic.emptyReason(r.getValue("sport:soccer"), appStale = false))
    }

    @Test fun aFailedAppRefreshMakesEveryEmptyLeagueUnavailable() {
        val r = rows(slate(listOf(nfl, wnba, ncaaf, epl), game("g1", "nfl")))
        r.filter { it.isEmptyLeague }.forEach {
            assertEquals(it.key, SportsEmptyReason.UNAVAILABLE, SportsSlateLogic.emptyReason(it, appStale = true))
        }
    }

    @Test fun aSportGroupIsUnavailableOnlyWhenAllItsCompetitionsAre() {
        val allDown = rows(slate(listOf(mls, league("mex.1", "Liga MX", 12, "soccer", SportsLeagueDataState.UNAVAILABLE)))).single()
        assertEquals(SportsEmptyReason.UNAVAILABLE, SportsSlateLogic.emptyReason(allDown, appStale = false))
        val allUp = rows(slate(listOf(epl, league("esp.1", "LALIGA", 12, "soccer", SportsLeagueDataState.OK)))).single()
        assertEquals(SportsEmptyReason.NO_GAMES, SportsSlateLogic.emptyReason(allUp, appStale = false))
    }

    @Test fun theBackendDataStateIsParsedSafely() {
        val leagues = SportsApiParser.parseLeaguesPage(
            """{"leagues":[{"id":"nfl","name":"NFL","dataState":"ok"},{"id":"mlb","name":"MLB","dataState":"unavailable"},""" +
                """{"id":"nba","name":"NBA"},{"id":"nhl","name":"NHL","dataState":"something-new"},{"id":"wnba","name":"WNBA","dataState":" OK "}]}""",
        )!!.associateBy { it.id }
        assertEquals(SportsLeagueDataState.OK, leagues.getValue("nfl").dataState)
        assertEquals(SportsLeagueDataState.UNAVAILABLE, leagues.getValue("mlb").dataState)
        assertEquals(SportsLeagueDataState.UNKNOWN, leagues.getValue("nba").dataState)
        assertEquals(SportsLeagueDataState.UNKNOWN, leagues.getValue("nhl").dataState)
        assertEquals(SportsLeagueDataState.OK, leagues.getValue("wnba").dataState)
    }

    // ---- the row: reachable, accurate, never disturbs preview / playback -----------------------------------------

    private val ui = java.io.File("src/main/java/tv/own/owntv/features/sports/live/SportsEventUi.kt").readText()
    private val row = ui.substringAfter("fun SportsEmptyLeagueRow(").substringBefore("\n}\n")
    private val screen = java.io.File("src/main/java/tv/own/owntv/features/sports/SportsScreen.kt").readText()

    @Test fun theEmptyRowIsOneFullWidthFocusableCardThatDoesNothingOnOk() {
        assertEquals(1, Regex("FocusableSurface\\(").findAll(row).count())
        assertTrue("OK is a no-op", row.contains("onClick = {},"))
        assertTrue("full width keeps it in the D-pad beam from every column", row.contains(".fillMaxWidth()"))
        assertTrue("focus reports to the screen", row.contains("onFocusChanged { if (it.isFocused) onFocused() }"))
        assertTrue("league badge header kept", row.contains("SportsRowHeader(") && row.contains("league = section.league"))
        // The sticky preview and playback are untouched: the row never names an event, a channel or playback.
        listOf("onEventFocused", "onChannelFocused", "openEvent", "onOpenChannel", "previewEngine", "Multiscreen").forEach {
            assertFalse(it, row.contains(it))
        }
    }

    @Test fun theMessageFollowsTheReason() {
        assertTrue(row.contains("SportsEmptyReason.NO_GAMES -> R.string.sports_league_no_games"))
        assertTrue(row.contains("SportsEmptyReason.UNAVAILABLE -> R.string.sports_league_unavailable"))
        assertTrue(row.contains("SportsEmptyReason.PARTLY_UNAVAILABLE -> R.string.sports_league_partly_unavailable"))
        val strings = java.io.File("src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("<string name=\"sports_league_unavailable\">Schedule temporarily unavailable. Retrying automatically.</string>"))
        assertTrue(strings.contains("<string name=\"sports_league_partly_unavailable\">"))
        // The screen derives the reason from the app's own staleness, and still omits empty rows while searching.
        // 4.6.5: plus the device feed's per-league progress (Loading / stale), see SportsLoadingImprovementsTest.
        assertTrue(screen.contains("SportsSlateLogic.emptyReason(it, appStale = state.stale, feed = feedStatus)"))
        assertTrue(row.contains("SportsEmptyReason.LOADING -> R.string.sports_events_loading"))
        // 4.6.6: the rows are built by SportsSectionsPipeline (the view model, off the main thread), same call.
        assertTrue(java.io.File("src/main/java/tv/own/owntv/features/sports/live/SportsSectionsPipeline.kt").readText().contains("includeEmptyLeagues = query.isBlank()"))
    }
}
