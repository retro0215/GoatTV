package tv.own.owntv.features.sports.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ESPN parity (owner 14 Dec 2026), on genuine ESPN recordings only: the Sports backend's own test fixtures, copied
 * verbatim into `src/test/resources/sports/espn/backend/` (see the README one level up). Nothing here is fetched.
 *  - P0-b UFC fight cards from the device scoreboard, in the shape the backend sent before 2 Dec.
 *  - P0-a soccer scoreboards (status, minute, score, penalties) and soccer summaries (Game Center).
 *  - P1-b the live football / hockey summaries (situation, label-aligned box score, scoring with the clock).
 */
class SportsEspnParityRecordingsTest {

    private fun res(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/backend/$name")) { name }.readText()

    private fun board(name: String, league: String): List<NativeSportsMatch> =
        EspnScoreboard.parse(res(name), requireNotNull(EspnScoreboard.pathFor(league)) { league }, 1_000L)

    private fun summary(name: String, league: String, id: String = "evt_x"): EspnSummary.Converted =
        requireNotNull(EspnSummary.convert(res(name), league, id)) { name }

    // ---- P0-b UFC -------------------------------------------------------------------------------------------

    @Test fun ufcFinalCard_boutsFightersResultsMethodsAsTheBackendSentThem() {
        val card = board("espn_ufc_final.json", "ufc").single()
        assertEquals("ufc", NativeLeagueMap.goatLeagueId(card.leagueSlug))
        assertEquals(NativeMatchState.POST, card.state)
        assertEquals("UFC Fight Night: Rosas Jr. vs. Barcelos", card.title)
        val fight = requireNotNull(card.fight)
        assertEquals(12, fight.bouts.size)
        assertEquals((1..12).toList(), fight.bouts.map { it.order })
        assertTrue(fight.bouts.all { it.status == SportsEventStatus.FINAL })
        // main event: ESPN's featured bout (the last one), 5 rounds, ended in round 5 at 1:38 by KO/TKO
        val main = requireNotNull(fight.mainEvent)
        assertEquals(12, main.order)
        assertEquals(listOf("Raul Rosas Jr.", "Raoni Barcelos"), main.fighters.map { it.name })
        assertEquals(0, main.winner)
        assertEquals("KO/TKO", main.method)
        assertEquals(5, main.round)
        assertEquals("1:38", main.clock)
        assertEquals(5, main.scheduledRounds)
        assertEquals("Bantamweight", main.weightClass)
        assertEquals(listOf("13-1-0", "22-6-0"), main.fighters.map { it.record })
        assertEquals(listOf("Mexico", "Brazil"), main.fighters.map { it.country })
        assertTrue(main.fighters.all { it.flagUrl!!.startsWith("https://a.espncdn.com/") })
        assertEquals(1, fight.bouts.count { it.mainEvent })
        // every stated method maps; an unstated one stays null (never a guess)
        assertEquals(
            listOf("KO/TKO", "Decision", "KO/TKO", "KO/TKO", "KO/TKO", null, "Submission", "KO/TKO", null, "Submission", "Decision", "KO/TKO"),
            fight.bouts.map { it.method },
        )
        assertEquals(listOf(1, 1, 0, 0, 1, 0, 0, 1, 1, 0, 1, 0), fight.bouts.map { it.winner })
        assertEquals("W Strawweight", fight.bouts[0].weightClass)
    }

    @Test fun ufcScheduledCard_noResultsYet_andContenderTbaBoutsAreSkipped() {
        val card = board("espn_scoreboard_ufc.json", "ufc").single()
        assertEquals(NativeMatchState.PRE, card.state)
        assertEquals("UFC 332: Silva vs. Wang", card.title)
        val bouts = requireNotNull(card.fight).bouts
        assertEquals(3, bouts.size)
        assertTrue(bouts.all { it.status == SportsEventStatus.SCHEDULED && it.winner == null && it.method == null && it.round == null && it.clock == null })
        // "Opponent TBA" vs "TBA" (ESPN's blank default flag): no announced bout, so no card at all
        assertTrue(board("espn_ufc_contender_tba.json", "ufc").isEmpty())
        assertTrue(EspnScoreboard.isPlaceholderFighter("Opponent TBA"))
        assertFalse(EspnScoreboard.isPlaceholderFighter("Tbatista"))
    }

    @Test fun deviceUfcCard_becomesAFightEventSportsFightUiShowsUnchanged_neverPaired() {
        val card = board("espn_ufc_final.json", "ufc").single()
        val event = requireNotNull(SportsHybridDiscovery.toEvent(card, "ufc"))
        assertTrue(SportsHybridDiscovery.isDeviceEventId(event.id))
        assertNull(event.home); assertNull(event.away)
        assertEquals("UFC Fight Night: Rosas Jr. vs. Barcelos", event.title)
        assertEquals(SportsEventStatus.FINAL, event.status)
        assertEquals(12, event.fight!!.bouts.size)
        val ufc = SportsLeague("ufc", "UFC", "UFC", 1, "mma", "fight")
        assertTrue(SportsEventPresentation.isFightCard(event, ufc))
        // discovered on its own...
        val window = mapOf("ufc" to (card.startTimeMs - 3_600_000L)..(card.startTimeMs + 3_600_000L))
        assertEquals(listOf(event.id), SportsHybridDiscovery.discover(emptyList(), listOf(card), window).map { it.event.id })
        // ...but a backend card of the same league within 12 h already shows it, and nothing ever pairs with it
        val backendCard = event.copy(id = "evt_ufcfightnight0001", startTimeMs = card.startTimeMs + 3_600_000L, fight = null)
        assertTrue(SportsHybridDiscovery.discover(listOf(backendCard), listOf(card), window).isEmpty())
        assertTrue(SportsStatusOverlay.pair(listOf(backendCard), listOf(card)).isEmpty())
    }

    // ---- P0-a soccer scoreboards ----------------------------------------------------------------------------

    @Test fun soccerScoreboards_statusMinuteScoreAndPenalties() {
        val friendlies = board("soccer_friendly_live.json", "friendlies").associateBy { it.providerEventId }
        assertEquals("friendlies", NativeLeagueMap.goatLeagueId(friendlies.values.first().leagueSlug))
        val live = friendlies.getValue("401914141") // China 0-4 Palestine, 60'
        assertEquals(NativeMatchState.IN, live.state)
        assertEquals("60'", live.detail)
        assertEquals(setOf("0", "4"), setOf(live.home.score, live.away.score))
        val ft = friendlies.getValue("401902634")
        assertEquals(NativeMatchState.POST, ft.state)
        assertEquals("FT", ft.detail)
        assertEquals(NativeMatchState.PRE, friendlies.getValue("401918509").state)
        assertNull(friendlies.getValue("401918509").home.score)
        // a shoot-out final: level score, ESPN's "FT-Pens"
        val pens = board("soccer_concacaf_pens.json", "concacaf-cc").single()
        assertEquals(NativeMatchState.POST, pens.state)
        assertEquals("FT-Pens", pens.detail)
        assertEquals(listOf("1", "1"), listOf(pens.home.score, pens.away.score))
        // a league matchday: every final listed, and a device soccer final is a team event
        val epl = board("soccer_epl_matchday_final.json", "epl")
        assertTrue(epl.size >= 3)
        assertTrue(epl.all { it.state == NativeMatchState.POST && it.home.score != null })
        val e = requireNotNull(SportsHybridDiscovery.toEvent(epl.first(), "epl"))
        assertEquals(SportsEventStatus.FINAL, e.status)
        assertEquals("soccer", SportsGameExpiry.sportOf("epl", emptyList()))
    }

    @Test fun everySoccerLeagueHasAnEspnPath_andMapsBack() {
        for ((id, code) in NativeLeagueMap.SOCCER) {
            assertEquals(id, "soccer/$code", EspnScoreboard.pathFor(id)?.sportPath)
            assertEquals(id, NativeLeagueMap.goatLeagueId(code))
            assertTrue(id, NativeLeagueMap.isSoccer(id))
            assertNotNull(id, EspnSummary.url(id, "123"))
        }
        assertEquals("mma/ufc", EspnScoreboard.pathFor("ufc")?.sportPath)
        assertNull("no Game Center for fight cards", EspnSummary.url("ufc", "123"))
    }

    // ---- P0-a soccer summaries ------------------------------------------------------------------------------

    @Test fun soccerFinalSummary_possessionPassAccuracyPlayersAndGoals() {
        val c = summary("summary_epl_post.json", "epl")
        assertEquals(EspnSummary.Phase.FINAL, c.phase)
        val stats = c.dto.teamStats
        assertEquals("possession first", "possession", stats.first().key)
        assertEquals("54%", stats.first().away) // Liverpool 53.8
        assertEquals("46%", stats.first().home)
        assertEquals("pass accuracy last", "passAccuracy", stats.last().key)
        assertEquals("81%", stats.last().away) // 384 / 474
        assertEquals("78%", stats.last().home) // 297 / 382
        assertEquals(listOf("possession", "shots", "shotsOnTarget", "corners", "fouls", "yellowCards", "redCards", "offsides", "saves", "passAccuracy"), stats.map { it.key })
        assertEquals("12", stats.single { it.key == "shots" }.away)
        // the rosters: players who took the field, one "Players" group per side
        for (side in listOf(GameCenterSide.HOME, GameCenterSide.AWAY)) {
            val group = c.dto.boxScore.getValue(side).single()
            assertEquals("Players", group.label)
            assertEquals(listOf("G", "A", "SH", "SOT", "FC", "YC", "RC", "SV"), group.columns)
            assertEquals(12, group.rows.size)
            assertTrue(group.rows.all { it.second.size == 8 })
        }
        // the goal, with its minute; no line score for soccer
        val goal = c.dto.scoring.single()
        assertEquals("away", goal.side)
        assertEquals("57'", goal.clock)
        assertEquals("Alexander Isak Goal", goal.text)
        assertNull(c.dto.lineScore)
        assertNull(c.dto.situation)
    }

    @Test fun soccerShootoutFinal_goalsOnlyNotShootoutKicks() {
        val c = summary("summary_ucl_post.json", "ucl")
        assertEquals(EspnSummary.Phase.FINAL, c.phase)
        assertEquals(listOf("6'", "65'"), c.dto.scoring.map { it.clock })
        assertEquals(listOf("away", "home"), c.dto.scoring.map { it.side })
        for ((file, league, goals) in listOf(Triple("summary_mls_post.json", "mls", 3), Triple("summary_liga-mx_post.json", "liga-mx", 5))) {
            val s = summary(file, league)
            assertEquals(file, goals, s.dto.scoring.size)
            assertEquals(file, "possession", s.dto.teamStats.first().key)
            assertEquals(file, "passAccuracy", s.dto.teamStats.last().key)
        }
    }

    // ---- P1-b live football / hockey ------------------------------------------------------------------------

    @Test fun liveCollegeFootball_situationAndLabelAlignedBoxScore() {
        for (file in listOf("summary_live_ncaaf.json", "summary_live_ncaaf_scoring.json")) {
            val c = summary(file, "ncaaf")
            assertEquals(file, EspnSummary.Phase.LIVE, c.phase)
            assertEquals(file, "football", c.dto.situation?.kind)
            assertTrue(file, c.dto.teamStats.any { it.key == "totalYards" })
            for (groups in c.dto.boxScore.values) for (g in groups) for (row in g.rows) {
                assertTrue("$file ${g.label}", row.second.isEmpty() || row.second.size == g.columns.size)
            }
        }
        val scored = summary("summary_live_ncaaf_scoring.json", "ncaaf").dto.scoring.single()
        assertEquals("Q1", scored.period)
        assertEquals("13:44", scored.clock)
        assertEquals("home", scored.side) // Virginia Tech 7-0
        assertTrue(summary("summary_live_ncaaf.json", "ncaaf").dto.scoring.isEmpty())
    }

    @Test fun liveHockey_powerPlayGoalWithPeriodAndClock() {
        val before = summary("summary_live_nhl.json", "nhl")
        assertEquals(EspnSummary.Phase.LIVE, before.phase)
        assertEquals("hockey", before.dto.situation?.kind)
        assertTrue(before.dto.scoring.isEmpty())
        assertEquals(listOf("shots", "powerPlay"), before.dto.teamStats.take(2).map { it.key })
        val goal = summary("summary_live_nhl_goal.json", "nhl").dto.scoring.single()
        assertEquals("1st Period", goal.period)
        assertEquals("5:12", goal.clock)
        assertEquals("away", goal.side) // Rangers 1-0
        val forwards = summary("summary_live_nhl_goal.json", "nhl").dto.boxScore.values.flatten().first { it.label == "Forwards" }
        assertTrue(forwards.rows.all { it.second.isEmpty() || it.second.size == forwards.columns.size })
    }
}
