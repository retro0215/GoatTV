package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner addendum, 14 Dec 2026 (backend d8c3de6: a final is listed until start + MAX_GAME_HOURS + 24 h; finals past
 * ~18 h come with `channels: []`):
 *  1. the app keeps a FINAL exactly as long as the backend (same per-sport table), in the screen, the overlay and the
 *     device feed, never dropping it at 18 h;
 *  3. LIVE → FINAL flips by itself (overlay deviceUpdate, clock advancing), and the card re-sorts into completed with
 *     the same id (so focus follows it);
 *  4. live and upcoming come before completed in every row, in Popular and in search results.
 * (2, OK on a completed game opens Game Details, is in SportsEventDialogLifecycleTest.)
 */
class SportsCompletedGamesFlowTest {

    private val minute = 60_000L
    private val hour = 3_600_000L
    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()

    private val leagues = listOf(
        SportsLeague("nfl", "NFL", "NFL", 1, "football", "team"),
        SportsLeague("nba", "NBA", "NBA", 2, "basketball", "team"),
        SportsLeague("nhl", "NHL", "NHL", 3, "hockey", "team"),
        SportsLeague("mlb", "MLB", "MLB", 4, "baseball", "team"),
        SportsLeague("epl", "Premier League", "EPL", 5, "soccer", "team"),
        SportsLeague("ufc", "UFC", "UFC", 6, "mma", "fight"),
    )

    /** The backend's MAX_GAME_HOURS (sports-service src/core/monitoring/freshness.ts), copied as numbers. */
    private val backendMaxGameHours = mapOf("basketball" to 3.5, "hockey" to 4.0, "football" to 4.5, "baseball" to 5.0, "soccer" to 2.75, "mma" to 7.0, "boxing" to 7.0)

    private fun team(id: String, name: String, abbr: String, score: String? = null) = SportsTeam(id, name, name.substringAfterLast(' '), abbr, null, score)

    private fun game(id: String, league: String, start: Long, status: SportsEventStatus, popular: Int = 10) = SportsEvent(
        id = id, leagueId = league, title = null,
        away = team("$league.a$id", "Away Club $id", "A${id.takeLast(2)}", if (status == SportsEventStatus.SCHEDULED) null else "1"),
        home = team("$league.h$id", "Home Club $id", "H${id.takeLast(2)}", if (status == SportsEventStatus.SCHEDULED) null else "2"),
        startTimeMs = start, status = status, statusDetail = null, venueName = null, priority = popular, broadcasts = emptyList(), updatedAtMs = start,
    )

    private fun visible(events: List<SportsEvent>, now: Long, popular: List<String> = emptyList(), query: String = "") =
        SportsSlateLogic.sections(SportsSlate(leagues, popular, events.associateBy { it.id }, "c", now, now), query, "Popular", nowMs = now)

    // ---- 1. same keep rule as the backend ---------------------------------------------------------------------

    @Test fun finalKeptUntilStartPlusMaxGamePlus24h_exactlyLikeTheBackend() {
        val start = ms("2026-12-13T18:00:00Z")
        for ((sport, hours) in backendMaxGameHours) {
            val backendUntil = start + (hours * hour).toLong() + 24 * hour
            assertEquals(sport, backendUntil, start + SportsSlateLogic.finalKeepMs(sport))
        }
        for (l in leagues) {
            val g = game("evt_keep${l.id}000000001", l.id, start, SportsEventStatus.FINAL)
            val until = start + (backendMaxGameHours.getValue(l.sport!!) * hour).toLong() + 24 * hour
            for (now in listOf(start + 18 * hour + minute, start + 20 * hour, until)) {
                assertTrue("${l.id} kept at +${(now - start) / minute} min", SportsSlateLogic.prune(mapOf(g.id to g), now, leagues).containsKey(g.id))
                assertTrue("${l.id} shown at +${(now - start) / minute} min", visible(listOf(g), now).any { s -> s.events.any { it.id == g.id } })
            }
            assertFalse(l.id, SportsSlateLogic.prune(mapOf(g.id to g), until + minute, leagues).containsKey(g.id))
        }
        // the device look-back covers the longest sport (a UFC card): the backend's FINALS_PAST_MS, 31 h
        assertEquals(31 * hour, SportsSlateLogic.DEVICE_FINAL_LOOKBACK_MS)
    }

    @Test fun backendFinalPast18h_withNoChannels_staysThroughTheOverlayAndTheStore() = runBlocking {
        val start = ms("2026-12-13T01:00:00Z")
        val now = start + 22 * hour
        val final = game("evt_nhlfinal000000001", "nhl", start, SportsEventStatus.FINAL).copy(channels = emptyList())
        val api = object : SportsApi {
            override suspend fun home() = SportsApiResult.Success(SportsHomePayload(now, "c0", leagues, emptyList(), listOf(final)))
            override suspend fun eventsSince(cursor: String) = SportsApiResult.Success(SportsEventsPayload("c1", emptyList()))
            override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long) = SportsApiResult.Success(SportsEventsPayload("c0", emptyList()))
        }.withStatusOverlay(ListFeed { emptyList() }, enabled = { true }, clock = { now }, discover = { true })
        val events = (api.home() as SportsApiResult.Success).value.events
        assertEquals("the overlay does not prune a 22 h old final", listOf(final.id), events.map { it.id })
        val slate = SportsSlateLogic.fromHome(SportsHomePayload(now, "c", leagues, emptyList(), events), now)
        assertEquals(listOf(final.id), visible(slate.eventsById.values.toList(), now).flatMap { it.events }.map { it.id })
    }

    // ---- 3. LIVE -> FINAL by itself ---------------------------------------------------------------------------

    /** The teams and live state of the genuine live NHL recording (summary_live_nhl.json: NYR @ DET, 18:46 - 1st). */
    private fun recordedNhl(): Pair<NativeCompetitor, NativeCompetitor> {
        val body = requireNotNull(javaClass.classLoader!!.getResource("sports/espn/backend/summary_live_nhl.json")).readText()
        val comps = JSONObject(body).getJSONObject("header").getJSONArray("competitions").getJSONObject(0).getJSONArray("competitors")
        fun side(s: String) = (0 until comps.length()).map { comps.getJSONObject(it) }.first { it.getString("homeAway") == s }.let {
            val t = it.getJSONObject("team")
            NativeCompetitor(t.getString("displayName"), t.optString("shortDisplayName", t.getString("displayName").substringAfterLast(' ')), t.getString("abbreviation"), it.getString("score"))
        }
        return side("away") to side("home")
    }

    @Test fun liveGameFlipsToFinalWithoutARestart_andResortsIntoCompletedWithTheSameId() = runBlocking {
        val (nyr, det) = recordedNhl()
        assertEquals("New York Rangers", nyr.displayName)
        val start = ms("2026-10-02T23:00:00Z")
        var now = start + 15 * minute
        val backend = SportsEvent("evt_nyrdet0000000001", "nhl", null,
            SportsTeam("nhl.nyr", "New York Rangers", "Rangers", "NYR", null, null), SportsTeam("nhl.det", "Detroit Red Wings", "Red Wings", "DET", null, null),
            start, SportsEventStatus.SCHEDULED, null, null, 50, emptyList(), start - hour)
        val later = game("evt_upcoming00000001", "nhl", start + 2 * hour, SportsEventStatus.SCHEDULED)
        // recorded live state (derived only by the clock: the feed answer is "now")
        var feed = listOf(NativeSportsMatch("401802700", "nhl", start, NativeMatchState.IN, "18:46 - 1st", nyr, det, now))
        val api = object : SportsApi {
            override suspend fun home() = SportsApiResult.Success(SportsHomePayload(now, "c0", leagues, emptyList(), listOf(backend, later)))
            override suspend fun eventsSince(cursor: String) = SportsApiResult.Success(SportsEventsPayload("c1", emptyList()))
            override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long) = SportsApiResult.Success(SportsEventsPayload("c0", emptyList()))
        }.withStatusOverlay(ListFeed { feed }, enabled = { true }, clock = { now }, discover = { true })
        val first = (api.home() as SportsApiResult.Success).value.events.associateBy { it.id }
        assertEquals(SportsEventStatus.LIVE, first.getValue(backend.id).status)
        var shown = visible(first.values.toList(), now).single { it.key == "league:nhl" }.events.map { it.id }
        assertEquals("live first", listOf(backend.id, later.id), shown)

        // 2 h 40 later the feed says Final (derived from the recording: same game, final score)
        now = start + 160 * minute
        feed = listOf(feed.single().copy(state = NativeMatchState.POST, detail = "Final", away = nyr.copy(score = "3"), home = det.copy(score = "2"), updatedAtMs = now))
        val update = api.deviceUpdate() as SportsDeviceUpdate.Events
        val flipped = update.events.single { it.id == backend.id }
        assertEquals(SportsEventStatus.FINAL, flipped.status)
        assertEquals("3", flipped.away?.score)
        val merged = first + (flipped.id to flipped)
        shown = visible(merged.values.toList(), now).single { it.key == "league:nhl" }.events.map { it.id }
        assertEquals("upcoming before completed; the card keeps its id", listOf(later.id, backend.id), shown)
        // and it is still there 20 h after the start (past the 18 h home window)
        now = start + 20 * hour
        assertTrue(visible(merged.values.toList(), now).flatMap { it.events }.any { it.id == backend.id })
    }

    @Test fun deviceOnlyGameFlipsToFinal_andCanStillOpenGameCenter() = runBlocking {
        val (nyr, det) = recordedNhl()
        val start = ms("2026-10-02T23:00:00Z")
        var now = start + 15 * minute
        var feed = listOf(NativeSportsMatch("401802700", "nhl", start, NativeMatchState.IN, "18:46 - 1st", nyr, det, now))
        val refs = HashMap<String, NativeSportsMatch>()
        val api = object : SportsApi {
            override suspend fun home() = SportsApiResult.Success(SportsHomePayload(now, "c0", leagues, emptyList(), emptyList()))
            override suspend fun eventsSince(cursor: String) = SportsApiResult.Success(SportsEventsPayload("c1", emptyList()))
            override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long) = SportsApiResult.Success(SportsEventsPayload("c0", emptyList()))
        }.withStatusOverlay(ListFeed { feed }, enabled = { true }, clock = { now }, discover = { true }, onRef = { id, m -> refs[id] = m })
        val dev = (api.home() as SportsApiResult.Success).value.events.single()
        assertTrue(SportsHybridDiscovery.isDeviceEventId(dev.id))
        assertEquals(SportsEventStatus.LIVE, dev.status)
        now = start + 160 * minute
        feed = listOf(feed.single().copy(state = NativeMatchState.POST, detail = "Final", away = nyr.copy(score = "3"), home = det.copy(score = "2"), updatedAtMs = now))
        val update = api.deviceUpdate() as SportsDeviceUpdate.Events
        val flipped = update.events.single { it.id == dev.id }
        assertEquals(SportsEventStatus.FINAL, flipped.status)
        assertEquals("the Game Center reference follows the final", NativeMatchState.POST, refs[dev.id]?.state)
        // 25 h after the start it is still discovered (hockey keep: 28 h)
        now = start + 25 * hour
        assertEquals(listOf(dev.id), (api.home() as SportsApiResult.Success).value.events.map { it.id })
    }

    // ---- 4. live and upcoming before completed everywhere ------------------------------------------------------

    @Test fun popularAndSearchResults_liveAndUpcomingBeforeCompleted() {
        val now = ms("2026-12-14T20:00:00Z")
        val done1 = game("evt_done000000000001", "nfl", now - 6 * hour, SportsEventStatus.FINAL, popular = 99)
        val done2 = game("evt_done000000000002", "nba", now - 3 * hour, SportsEventStatus.FINAL, popular = 98)
        val live = game("evt_live000000000003", "nhl", now - hour, SportsEventStatus.LIVE, popular = 50)
        val next = game("evt_next000000000004", "nfl", now + hour, SportsEventStatus.SCHEDULED, popular = 40)
        val all = listOf(done1, done2, live, next)
        // the backend's popularity puts the two finals first
        val popular = visible(all, now, popular = all.map { it.id }).single { it.key == SportsSlateLogic.POPULAR_KEY }.events.map { it.id }
        assertEquals(listOf(live.id, next.id, done2.id, done1.id), popular)
        // search: every result row (Popular included) keeps the order
        val results = visible(all, now, popular = all.map { it.id }, query = "Club")
        for (row in results) {
            val ranks = row.events.map { if (it.status == SportsEventStatus.FINAL) 1 else 0 }
            assertEquals(row.key, ranks.sorted(), ranks)
        }
        assertEquals(listOf(next.id, done1.id), results.single { it.key == "league:nfl" }.events.map { it.id })
    }

    private class ListFeed(val result: () -> List<NativeSportsMatch>) : SportsStatusFeed {
        override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long): List<NativeSportsMatch> =
            result().filter { NativeLeagueMap.goatLeagueId(it.leagueSlug) in leagueIds && it.startTimeMs in fromMs..toMs }
    }
}
