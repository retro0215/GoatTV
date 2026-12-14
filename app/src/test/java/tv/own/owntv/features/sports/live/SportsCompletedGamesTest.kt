package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * Completed games (owner 14 Dec 2026): a finished game is not removed from Sports; rows are live, upcoming, completed
 * (most recently ended first); a FINAL stays listed at least 24 h after it ends (kept while its start is within 24 h +
 * the sport's maximum length); a game stuck LIVE is never shown as a final (still dropped by [SportsGameExpiry]).
 */
class SportsCompletedGamesTest {

    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()
    private val minute = 60_000L
    private val hour = 3_600_000L

    private val leagues = listOf(
        SportsLeague("nfl", "NFL", "NFL", 1, "football", "team"),
        SportsLeague("nba", "NBA", "NBA", 2, "basketball", "team"),
        SportsLeague("nhl", "NHL", "NHL", 3, "hockey", "team"),
        SportsLeague("mlb", "MLB", "MLB", 4, "baseball", "team"),
        SportsLeague("epl", "Premier League", "EPL", 5, "soccer", "team"),
    )

    private fun team(id: String, name: String) = SportsTeam(id, name, name.substringAfterLast(' '), id.substringAfter('.').uppercase(), null, null)

    private fun game(
        id: String, league: String, start: Long, status: SportsEventStatus = SportsEventStatus.FINAL, updatedAt: Long = start + 3 * hour,
    ) = SportsEvent(
        id = id, leagueId = league, title = null, away = team("$league.a", "Away Club $id").copy(score = "1"), home = team("$league.h", "Home Club $id").copy(score = "2"),
        startTimeMs = start, status = status, statusDetail = if (status == SportsEventStatus.FINAL) "Final" else null, venueName = null,
        priority = 10, broadcasts = emptyList(), updatedAtMs = updatedAt,
    )

    private fun slate(events: List<SportsEvent>, at: Long) =
        SportsSlate(leagues, emptyList(), events.associateBy { it.id }, "c", at, at)

    private fun shown(s: SportsSlate, now: Long) = SportsSlateLogic.sections(s, "", "Popular", mapOf("soccer" to "Soccer"), nowMs = now).flatMap { it.events }

    /** Typical length of a game (start to final) per league. */
    private val typical = mapOf("nfl" to 195 * minute, "nba" to 150 * minute, "nhl" to 165 * minute, "mlb" to 180 * minute, "epl" to 115 * minute)

    @Test fun finalIsKeptAtLeast24HoursAfterItEnds_thenDropped() {
        val start = ms("2026-12-13T18:00:00Z")
        for ((league, length) in typical) {
            val end = start + length
            val g = game("evt_final${league}000001", league, start)
            for (after in listOf(23 * hour, 24 * hour)) {
                val now = end + after
                assertTrue("$league kept ${after / hour} h after the end", SportsSlateLogic.prune(mapOf(g.id to g), now, leagues).containsKey(g.id))
                assertTrue("$league shown ${after / hour} h after the end", shown(slate(listOf(g), now - minute), now).any { it.id == g.id })
            }
            val late = end + 30 * hour
            assertFalse("$league dropped 30 h after the end", SportsSlateLogic.prune(mapOf(g.id to g), late, leagues).containsKey(g.id))
            assertFalse("$league not shown on a frozen slate 30 h after the end", shown(slate(listOf(g), end), late).any { it.id == g.id })
        }
    }

    @Test fun keepWindowPerSport() {
        assertEquals(28 * hour + 30 * minute, SportsSlateLogic.finalKeepMs("football"))
        assertEquals(27 * hour + 30 * minute, SportsSlateLogic.finalKeepMs("basketball"))
        assertEquals(28 * hour, SportsSlateLogic.finalKeepMs("hockey"))
        assertEquals(29 * hour, SportsSlateLogic.finalKeepMs("baseball"))
        assertEquals(26 * hour + 45 * minute, SportsSlateLogic.finalKeepMs("soccer"))
        // WAS: 29 h (baseball, the longest device sport); UFC is on the device feed now (7 h card): 31 h, the backend's FINALS_PAST_MS
        assertEquals(31 * hour, SportsSlateLogic.DEVICE_FINAL_LOOKBACK_MS)
        // extended fetches stay inside the API's 14-day range
        assertEquals(28 * hour + 30 * minute, SportsSlateLogic.extendedPastMs("football"))
        for (sport in SportsSlateLogic.EXTENDED_SPORTS) {
            assertTrue(sport, SportsSlateLogic.extendedPastMs(sport) + SportsSlateLogic.EXTENDED_WINDOWS.getValue(sport) < SportsSlateLogic.MAX_RANGE_MS)
            assertTrue(sport, SportsSlateLogic.extendedPastMs(sport) >= SportsSlateLogic.HOME_PAST_MS)
        }
    }

    /** Not finals: the 18 h window is unchanged for postponed / scheduled games. */
    @Test fun onlyFinalsGetTheLongerWindow() {
        val now = ms("2026-12-14T18:00:00Z")
        val pp = game("evt_pp00000000000001", "nfl", now - 20 * hour, SportsEventStatus.POSTPONED)
        val cx = game("evt_cx00000000000001", "nfl", now - 20 * hour, SportsEventStatus.CANCELED)
        assertTrue(SportsSlateLogic.prune(mapOf(pp.id to pp, cx.id to cx), now, leagues).isEmpty())
    }

    /** A game stuck LIVE (no change, past the sport's maximum + 2 h) is dropped, never kept or shown as a final. */
    @Test fun staleLiveIsStillDropped_neverAFinal() {
        val now = ms("2026-12-14T18:00:00Z")
        val stuck = game("evt_stuck0000000001", "nfl", now - 10 * hour, SportsEventStatus.LIVE, updatedAt = now - 6 * hour)
        assertTrue(SportsSlateLogic.prune(mapOf(stuck.id to stuck), now, leagues).isEmpty())
        assertTrue(shown(slate(listOf(stuck), now), now).isEmpty())
        // a genuine final at the same start stays
        val final = stuck.copy(id = "evt_real00000000001", status = SportsEventStatus.FINAL)
        assertEquals(listOf(final.id), shown(slate(listOf(stuck, final), now), now).map { it.id })
    }

    /** Order: live, upcoming (soonest first), completed (most recent end first). */
    @Test fun rowOrder_liveUpcomingCompletedByMostRecentEnd() {
        val now = ms("2026-12-14T20:00:00Z")
        val live = game("evt_live0000000001", "nfl", now - hour, SportsEventStatus.LIVE, updatedAt = now)
        val soon = game("evt_soon0000000001", "nfl", now + hour, SportsEventStatus.SCHEDULED, updatedAt = now)
        val later = game("evt_late0000000001", "nfl", now + 5 * hour, SportsEventStatus.SCHEDULED, updatedAt = now)
        val endedRecently = game("evt_fin10000000001", "nfl", now - 5 * hour)
        val endedYesterday = game("evt_fin20000000001", "nfl", now - 25 * hour)
        val row = SportsSlateLogic.sections(slate(listOf(endedYesterday, later, endedRecently, live, soon), now), "", "P", nowMs = now)
            .single { it.key == "league:nfl" }.events.map { it.id }
        assertEquals(listOf(live.id, soon.id, later.id, endedRecently.id, endedYesterday.id), row)
        // a mixed row orders completed games by their END: a later-starting soccer final ended before a longer game
        val order = SportsSlateLogic.rowOrder(leagues)
        val mlb = game("evt_mlbfin00000001", "mlb", now - 6 * hour) // max 5 h: ends ~ now - 1 h
        val epl = game("evt_eplfin00000001", "epl", now - 5 * hour + 30 * minute) // max 2.75 h: ends ~ now - 1 h 45
        assertEquals(listOf(mlb.id, epl.id), listOf(epl, mlb).sortedWith(order).map { it.id })
    }

    /** A /home reload keeps backend finals that started before the /home window (it cannot list them). */
    @Test fun homeReloadCarriesOverBackendFinals() {
        val now = ms("2026-12-14T20:00:00Z")
        val oldFinal = game("evt_oldfinal000001", "nba", now - 25 * hour)
        val tooOld = game("evt_tooold00000001", "nba", now - 28 * hour)
        val deviceFinal = game("dev_0123456789abcdef0123", "nba", now - 25 * hour)
        val staleScheduled = game("evt_oldsched000001", "nba", now - 25 * hour, SportsEventStatus.SCHEDULED)
        val recentFinal = game("evt_recent00000001", "nba", now - 10 * hour) // /home lists it if it still exists
        val previous = slate(listOf(oldFinal, tooOld, deviceFinal, staleScheduled, recentFinal), now - minute)
        val fresh = SportsSlateLogic.fromHome(SportsHomePayload(now, "c1", leagues, emptyList(), emptyList()), now, previous)
        assertEquals(setOf(oldFinal.id), fresh.eventsById.keys)
    }

    // ---- device feed -------------------------------------------------------------------------------------------

    /**
     * A late NBA game across Eastern midnight: tip-off 10:30 PM ET Sat 12 Dec (03:30Z Sun), final ~1:00 AM ET. At 00:30 AM
     * ET Mon 14 Dec (23.5 h after the end) it is two Eastern days back: the feed asks ESPN day -2 (lowest priority) and the
     * final is still listed (a device game, Game Center reference recorded). At midday that day is not asked any more.
     */
    @Test fun lateNightGameAcrossEasternMidnight_isStillListed() = runBlocking {
        val tip = ms("2026-12-13T03:30:00Z")
        val now = ms("2026-12-14T05:30:00Z")
        val lookback = now - SportsSlateLogic.DEVICE_FINAL_LOOKBACK_MS
        assertEquals(LocalDate.parse("2026-12-12"), EspnScoreboard.daysFor(lookback, now + 48 * hour, now).last())
        assertEquals(4, EspnScoreboard.daysFor(lookback, now + 48 * hour, now).size)
        val noon = ms("2026-12-14T17:00:00Z")
        assertFalse(LocalDate.parse("2026-12-12") in EspnScoreboard.daysFor(noon - SportsSlateLogic.DEVICE_FINAL_LOOKBACK_MS, noon + 48 * hour, noon))

        val final = NativeSportsMatch("401999001", "nba", tip, NativeMatchState.POST, "Final",
            NativeCompetitor("Los Angeles Lakers", "Lakers", "LAL", "110"), NativeCompetitor("Boston Celtics", "Celtics", "BOS", "104"), tip + 3 * hour)
        val refs = HashMap<String, NativeSportsMatch>()
        val api = OneShotApi(emptyList()).withStatusOverlay(ListFeed(listOf(final)), enabled = { true }, clock = { now }, discover = { true },
            onRef = { id, m -> refs[id] = m })
        val events = (api.home() as SportsApiResult.Success).value.events
        val shown = events.single()
        assertTrue(SportsHybridDiscovery.isDeviceEventId(shown.id))
        assertEquals(SportsEventStatus.FINAL, shown.status)
        assertEquals("401999001", refs[shown.id]?.providerEventId) // Game Center (device summary) can open it
        // the store keeps it too
        val s = SportsSlateLogic.fromHome(SportsHomePayload(now, "c", leagues, emptyList(), events), now)
        assertEquals(listOf(shown.id), shown(s, now).map { it.id })
        // ...and 30 h after the end it is not discovered any more
        val later = OneShotApi(emptyList()).withStatusOverlay(ListFeed(listOf(final)), enabled = { true }, clock = { tip + 33 * hour }, discover = { true })
        assertTrue((later.home() as SportsApiResult.Success).value.events.isEmpty())
    }

    /**
     * A backend final 20 h old is no longer in the next /home (18 h window), but the overlay still knows it: the device
     * feed's copy of the same final is not added as a second card.
     */
    @Test fun keptBackendFinal_stillHidesTheDeviceCopy() = runBlocking {
        val start = ms("2026-12-13T21:05:00Z")
        val final = SportsEvent("evt_lacatlv0000000001", "nfl", null,
            SportsTeam("nfl.lac", "Los Angeles Chargers", "Chargers", "LAC", null, "41"), SportsTeam("nfl.lv", "Las Vegas Raiders", "Raiders", "LV", null, "18"),
            start, SportsEventStatus.FINAL, "Final", null, 60, emptyList(), start + 4 * hour)
        val espn = NativeSportsMatch("401873118", "nfl", start, NativeMatchState.POST, "Final",
            NativeCompetitor("Las Vegas Raiders", "Raiders", "LV", "18"), NativeCompetitor("Los Angeles Chargers", "Chargers", "LAC", "41"), start + 4 * hour)
        var now = start + 6 * hour
        var backend = listOf(final)
        val api = object : SportsApi {
            override suspend fun home() = SportsApiResult.Success(SportsHomePayload(now, "c0", leagues, emptyList(), backend))
            override suspend fun eventsSince(cursor: String) = SportsApiResult.Success(SportsEventsPayload("c1", emptyList()))
            override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long) = SportsApiResult.Success(SportsEventsPayload("c0", emptyList()))
        }.withStatusOverlay(ListFeed(listOf(espn)), enabled = { true }, clock = { now }, discover = { true })
        assertEquals(listOf(final.id), (api.home() as SportsApiResult.Success).value.events.map { it.id })
        now = start + 20 * hour
        backend = emptyList() // outside the /home window now
        assertTrue("no device duplicate of the kept final", (api.home() as SportsApiResult.Success).value.events.isEmpty())
    }

    private class OneShotApi(val events: List<SportsEvent>) : SportsApi {
        private val leagues = listOf(SportsLeague("nba", "NBA", "NBA", 1, "basketball", "team"), SportsLeague("nfl", "NFL", "NFL", 2, "football", "team"))
        override suspend fun home(): SportsApiResult<SportsHomePayload> =
            SportsApiResult.Success(SportsHomePayload(0, "c0", leagues, events.map { it.id }, events))
        override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> =
            SportsApiResult.Success(SportsEventsPayload("c1", emptyList()))
        override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> =
            SportsApiResult.Success(SportsEventsPayload("c0", emptyList()))
    }

    private class ListFeed(val result: List<NativeSportsMatch>) : SportsStatusFeed {
        override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long): List<NativeSportsMatch> =
            result.filter { NativeLeagueMap.goatLeagueId(it.leagueSlug) in leagueIds && it.startTimeMs in fromMs..toMs }
    }
}
