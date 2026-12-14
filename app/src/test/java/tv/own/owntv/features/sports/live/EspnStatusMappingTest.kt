package tv.own.owntv.features.sports.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Task 3 (owner 14 Dec 2026): how the device feed maps ESPN `status.type` to a game state, and what the card then shows.
 * DERIVED statuses on a SAVED scoreboard (the saved files hold no live game). No network.
 */
class EspnStatusMappingTest {

    private val ncaab = EspnScoreboard.pathFor("ncaab")!!
    private val fetched = 1_771_100_000_000L

    private fun saved(): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/scoreboard_ncaab_2026-02-14.json")).readText()

    private fun parsed(name: String, state: String, short: String, completed: Boolean = false): NativeSportsMatch {
        val type = JSONObject().put("name", name).put("state", state).put("shortDetail", short).put("detail", short).put("completed", completed)
        val root = JSONObject(saved())
        val e = root.getJSONArray("events").getJSONObject(0)
        e.getJSONObject("status").put("type", type)
        e.getJSONArray("competitions").getJSONObject(0).optJSONObject("status")?.put("type", type)
        return EspnScoreboard.parse(root.toString(), ncaab, fetched).first { it.providerEventId == "401817516" }
    }

    /** The card a backend SCHEDULED game shows once paired with [m] (same teams, same start). */
    private fun card(m: NativeSportsMatch): SportsEvent {
        val e = SportsEvent(
            id = "evt_osuvirginia0000001", leagueId = "ncaab", title = null,
            away = SportsTeam(null, m.away.displayName, m.away.shortDisplayName, m.away.abbreviation, null, null),
            home = SportsTeam(null, m.home.displayName, m.home.shortDisplayName, m.home.abbreviation, null, null),
            startTimeMs = m.startTimeMs, status = SportsEventStatus.SCHEDULED, statusDetail = null, venueName = null,
            priority = 10, broadcasts = emptyList(), updatedAtMs = fetched - 60_000,
        )
        return SportsStatusOverlay.overlay(listOf(e), listOf(m), withSchedule = true).single()
    }

    @Test fun everyStatusNameMapsToTheRightState() {
        val table = listOf(
            Triple("STATUS_SCHEDULED", "pre", NativeMatchState.PRE),
            Triple("STATUS_IN_PROGRESS", "in", NativeMatchState.IN),
            Triple("STATUS_HALFTIME", "in", NativeMatchState.IN),
            Triple("STATUS_END_PERIOD", "in", NativeMatchState.IN),
            Triple("STATUS_END_OF_REGULATION", "in", NativeMatchState.IN),
            Triple("STATUS_OVERTIME", "in", NativeMatchState.IN),
            Triple("STATUS_DELAYED", "in", NativeMatchState.DELAYED),
            Triple("STATUS_RAIN_DELAY", "in", NativeMatchState.DELAYED),
            Triple("STATUS_SUSPENDED", "in", NativeMatchState.DELAYED),
            // ESPN sends STATUS_POSTPONED / STATUS_CANCELED with state "post": the name decides, never a false final.
            Triple("STATUS_POSTPONED", "post", NativeMatchState.POSTPONED),
            Triple("STATUS_CANCELED", "post", NativeMatchState.CANCELED),
            Triple("STATUS_FINAL", "post", NativeMatchState.POST),
        )
        for ((name, state, expected) in table) assertEquals(name, expected, parsed(name, state, "x", completed = state == "post").state)
    }

    /** Halftime is LIVE with the halftime label (not a final, not a delay) and keeps the score. */
    @Test fun halftimeIsLiveWithTheHalftimeLabel() {
        val m = parsed("STATUS_HALFTIME", "in", "Halftime")
        assertEquals("Halftime", m.detail)
        assertEquals("66", m.home.score)
        val shown = card(m)
        assertEquals(SportsEventStatus.LIVE, shown.status)
        assertTrue(shown.isLive)
        assertTrue(shown.showsScores)
        assertEquals(SportsEventPresentation.Status.Live(null, true), SportsEventPresentation.status(shown))
    }

    /** An intermission (NHL end of period) is LIVE and shows ESPN's text ("End of 1st"). */
    @Test fun endOfPeriodIsLiveWithItsDetail() {
        val shown = card(parsed("STATUS_END_PERIOD", "in", "End of 1st"))
        assertEquals(SportsEventStatus.LIVE, shown.status)
        assertEquals(SportsEventPresentation.Status.Live("End of 1st", false), SportsEventPresentation.status(shown))
    }

    @Test fun suspendedAndDelayedMidGameAreDelayedWithTheScore() {
        for (name in listOf("STATUS_SUSPENDED", "STATUS_DELAYED", "STATUS_RAIN_DELAY")) {
            val shown = card(parsed(name, "in", "Delayed"))
            assertEquals(name, SportsEventStatus.DELAYED, shown.status)
            assertEquals(name, SportsEventPresentation.Status.Delayed, SportsEventPresentation.status(shown))
            assertTrue(name, shown.showsScores)
        }
    }

    /** DEFECT FIXED: a delay before the first play (state "pre") showed ESPN's placeholder 0-0 as a score. */
    @Test fun preGameDelayHasNoScore() {
        val m = parsed("STATUS_DELAYED", "pre", "Delayed")
        assertEquals(NativeMatchState.DELAYED, m.state)
        assertNull(m.home.score); assertNull(m.away.score)
        val shown = card(m)
        assertEquals(SportsEventPresentation.Status.Delayed, SportsEventPresentation.status(shown))
        assertFalse(shown.showsScores)
    }

    @Test fun postponedAndCanceledShowTheirStatusWithoutScores() {
        val pp = card(parsed("STATUS_POSTPONED", "post", "Postponed"))
        assertEquals(SportsEventPresentation.Status.Postponed, SportsEventPresentation.status(pp))
        assertFalse(pp.showsScores)
        val cx = card(parsed("STATUS_CANCELED", "post", "Canceled"))
        assertEquals(SportsEventPresentation.Status.Canceled, SportsEventPresentation.status(cx))
        assertFalse(cx.showsScores)
    }
}
