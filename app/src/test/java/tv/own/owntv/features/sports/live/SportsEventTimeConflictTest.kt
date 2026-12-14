package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CURRENT-BEHAVIOUR fixtures (14 Dec 2026 event-time investigation; no behaviour change). They document what the device
 * layer does when the backend's start time for a game disagrees with the device feed's start time:
 *
 *  - [SportsHybridDiscovery.discover] drops a feed game when ANY backend event of the league (catalog games included) has
 *    the same two teams within [SportsHybridDiscovery.DEDUPE_WINDOW_MS] (12 h);
 *  - [SportsStatusOverlay.pair] pairs feed status to a backend event only within [SportsStatusOverlay.START_TOLERANCE_MS]
 *    (3 h), and never to a TV-listings (catalog) game.
 *
 * So a backend start that is more than 3 h but at most 12 h away from the feed's start hides the live game: no device game
 * is added and the backend card is not overlaid. If one of these tests fails after a deliberate fix, update it together
 * with the fix (these are not desired-behaviour specs).
 *
 * Times are the real 13 Dec 2026 values from local evidence: Bills @ Packers SNF 8:20 PM ET = 2026-12-14T01:20Z
 * (GoatTV-local-backups/.../evidence/trace_match2.mjs line 13; provider slot "NFL Game Pass 14: ... @ Dec 13 08:20 PM ET");
 * the device test backend served its synthetic Bills @ Packers 5 h later (server2.log: 2026-12-14T06:20:27Z, SCHEDULED).
 * Blue Jackets @ Rangers: catalog listing 2026-12-13T22:30Z (Disney+ Events 117/118 "05:30 PM ET"); independent schedule
 * 2026-12-13T23:00Z (trace_match2.mjs line 18). Offline fixtures only: no network, no provider requests.
 */
class SportsEventTimeConflictTest {

    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()
    private val minute = 60_000L
    private val hour = 3_600_000L

    // ---- Bills @ Packers ------------------------------------------------------------------------------------------

    private val kickoff = ms("2026-12-14T01:20:00Z")
    /** On-device observation time: the game is live (about 50 min in). */
    private val now = kickoff + 50 * minute

    private val bills = SportsTeam("nfl.buf", "Buffalo Bills", "Bills", "BUF", logoUrl = null, score = null)
    private val packers = SportsTeam("nfl.gb", "Green Bay Packers", "Packers", "GB", logoUrl = null, score = null)

    private fun backendBillsPackers(
        start: Long,
        id: String = "evt_3f5bb18dc4ef522f3c24",
        status: SportsEventStatus = SportsEventStatus.SCHEDULED,
        source: String? = null,
    ) = SportsEvent(
        id = id, leagueId = "nfl", title = null, away = bills, home = packers, startTimeMs = start, status = status,
        statusDetail = null, venueName = null, priority = 60,
        broadcasts = if (source == null) listOf(SportsBroadcast("NBC", "TV", "NATIONAL", "nbc")) else emptyList(),
        updatedAtMs = now - 2 * hour, source = source,
        sourceNote = if (source == SportsEvent.SOURCE_CATALOG) "Schedule from TV listings" else null,
    )

    private fun feedBillsPackers(
        start: Long = kickoff,
        state: NativeMatchState = NativeMatchState.IN,
        detail: String? = "2nd 5:00",
    ) = NativeSportsMatch(
        providerEventId = "401772900", leagueSlug = "nfl", startTimeMs = start, state = state, detail = detail,
        home = NativeCompetitor("Green Bay Packers", "Packers", "GB", if (state == NativeMatchState.PRE) null else "7"),
        away = NativeCompetitor("Buffalo Bills", "Bills", "BUF", if (state == NativeMatchState.PRE) null else "10"),
        updatedAtMs = now,
    )

    private val nflWindow = mapOf("nfl" to (now - 24 * hour)..(now + 48 * hour))

    private fun discovered(backend: List<SportsEvent>, feed: List<NativeSportsMatch>) =
        SportsHybridDiscovery.discover(backend, feed, nflWindow, nowMs = null)

    @Test fun constantsThisInvestigationDependsOn() {
        assertEquals(12 * hour, SportsHybridDiscovery.DEDUPE_WINDOW_MS)
        assertEquals(3 * hour, SportsStatusOverlay.START_TOLERANCE_MS)
    }

    /** The device case: backend start 5 h after the real kickoff. The live game appears nowhere. */
    @Test fun backendFiveHoursLate_liveFeedGameIsDroppedAndNotPaired() {
        val backend = backendBillsPackers(start = kickoff + 5 * hour)
        val feed = listOf(feedBillsPackers())

        assertTrue("12 h dedupe: the device game is treated as a duplicate", discovered(listOf(backend), feed).isEmpty())
        assertTrue("3 h tolerance: no pairing", SportsStatusOverlay.pair(listOf(backend), feed).isEmpty())
        val shown = SportsStatusOverlay.overlay(listOf(backend), feed, withSchedule = true).single()
        assertSame("the backend card is served unchanged", backend, shown)
        assertEquals(SportsEventStatus.SCHEDULED, shown.status)
        assertEquals(kickoff + 5 * hour, shown.startTimeMs)
        assertFalse(shown.showsScores)
    }

    /** Within 3 h the backend card is overlaid (live + score) and no duplicate device game is added. */
    @Test fun backendWithinTolerance_cardIsOverlaidLiveAndNoDuplicate() {
        for (offset in listOf(0L, 30 * minute, -30 * minute, 3 * hour)) {
            val backend = backendBillsPackers(start = kickoff + offset)
            val feed = listOf(feedBillsPackers())
            assertTrue("offset $offset: no device game", discovered(listOf(backend), feed).isEmpty())
            val shown = SportsStatusOverlay.overlay(listOf(backend), feed, withSchedule = true).single()
            assertEquals("offset $offset", SportsEventStatus.LIVE, shown.status)
            assertEquals("2nd 5:00", shown.statusDetail)
            assertEquals("7", shown.home!!.score); assertEquals("10", shown.away!!.score)
            // a live game keeps the backend's listed start (only a not-started game moves, withSchedule)
            assertEquals("offset $offset", kickoff + offset, shown.startTimeMs)
            assertEquals(backend.id, shown.id)
        }
    }

    /** The hidden band is (3 h, 12 h]: both edges, both directions. */
    @Test fun hiddenBandEdges() {
        val feed = listOf(feedBillsPackers())
        for (offset in listOf(3 * hour + 1, -(3 * hour + 1), 7 * hour + 20 * minute, 12 * hour, -12 * hour)) {
            val backend = backendBillsPackers(start = kickoff + offset)
            assertTrue("offset $offset: dropped as duplicate", discovered(listOf(backend), feed).isEmpty())
            assertTrue("offset $offset: not paired", SportsStatusOverlay.pair(listOf(backend), feed).isEmpty())
        }
    }

    /** Beyond 12 h both appear: the stale backend card (SCHEDULED) AND a device game (LIVE) for the same matchup. */
    @Test fun backendMoreThanTwelveHoursAway_bothCardsAppear() {
        val feed = listOf(feedBillsPackers())
        for (offset in listOf(12 * hour + 1, 13 * hour, -13 * hour)) {
            val backend = backendBillsPackers(start = kickoff + offset)
            val found = discovered(listOf(backend), feed)
            val device = found.single().event
            assertTrue(SportsHybridDiscovery.isDeviceEventId(device.id))
            assertEquals(SportsEventStatus.LIVE, device.status)
            assertEquals(kickoff, device.startTimeMs)
            assertTrue("no channels of its own until linked", device.channels.isEmpty())
            assertTrue(SportsStatusOverlay.pair(listOf(backend), feed).isEmpty())
        }
    }

    /**
     * A reschedule the backend has not seen (stale data): a game not yet started moves to the feed's time only when the
     * old time is within 3 h. An NFL flex from 1:00 PM to 8:20 PM ET (7 h 20 min) keeps the old time and hides the game.
     */
    @Test fun unseenReschedule_onlyWithinThreeHoursIsCorrected() {
        val near = backendBillsPackers(start = kickoff - 2 * hour)
        val pre = listOf(feedBillsPackers(state = NativeMatchState.PRE, detail = null))
        val moved = SportsStatusOverlay.overlay(listOf(near), pre, withSchedule = true).single()
        assertEquals("withSchedule moves a not-started game to the feed time", kickoff, moved.startTimeMs)

        val flexed = backendBillsPackers(start = kickoff - (7 * hour + 20 * minute))
        assertSame(flexed, SportsStatusOverlay.overlay(listOf(flexed), pre, withSchedule = true).single())
        assertTrue(discovered(listOf(flexed), pre).isEmpty())
        // later, while live: still hidden
        assertTrue(discovered(listOf(flexed), listOf(feedBillsPackers())).isEmpty())
        assertTrue(SportsStatusOverlay.pair(listOf(flexed), listOf(feedBillsPackers())).isEmpty())
    }

    /** Whole decorator (/home with hybrid on): the response holds only the unchanged backend card. */
    @Test fun decoratorHome_backendFiveHoursLate_servesOnlyTheScheduledCard() = runBlocking {
        val backend = backendBillsPackers(start = kickoff + 5 * hour)
        val api = OneShotApi(listOf(backend))
        val feed = ListFeed(listOf(feedBillsPackers()))
        val out = (api.withStatusOverlay(feed, enabled = { true }, clock = { now }, discover = { true }).home() as SportsApiResult.Success).value
        assertEquals(1, out.events.size)
        val shown = out.events.single()
        assertEquals(backend.id, shown.id)
        assertEquals(SportsEventStatus.SCHEDULED, shown.status)
        assertEquals(kickoff + 5 * hour, shown.startTimeMs)
        assertTrue(feed.calls > 0) // the feed WAS read: the game is known on the device, but not shown
    }

    @Test fun decoratorHome_backendWithinTolerance_servesTheCardLive() = runBlocking {
        val backend = backendBillsPackers(start = kickoff)
        val out = (OneShotApi(listOf(backend)).withStatusOverlay(ListFeed(listOf(feedBillsPackers())), enabled = { true }, clock = { now }, discover = { true })
            .home() as SportsApiResult.Success).value
        val shown = out.events.single()
        assertEquals(backend.id, shown.id)
        assertEquals(SportsEventStatus.LIVE, shown.status)
        assertTrue(shown.showsScores)
    }

    // ---- TV-listings (catalog) games ------------------------------------------------------------------------------

    private val listingStart = ms("2026-12-13T22:30:00Z") // Disney+ Events 117/118 "@ 13 Dec 05:30 PM ET"
    private val independentStart = ms("2026-12-13T23:00:00Z") // independent schedule, trace_match2.mjs line 18
    private val cbj = SportsTeam("nhl.cbj", "Columbus Blue Jackets", "Blue Jackets", "CBJ", logoUrl = null, score = null)
    private val nyr = SportsTeam("nhl.nyr", "New York Rangers", "Rangers", "NYR", logoUrl = null, score = null)

    private fun catalogCbjNyr(source: String? = SportsEvent.SOURCE_CATALOG) = SportsEvent(
        id = "evt_cat0123456789abcdef0123", leagueId = "nhl", title = null, away = cbj, home = nyr, startTimeMs = listingStart,
        // served at ~8 PM ET: past start + grace, so the backend sends the SB-070 stale shape (UNKNOWN)
        status = SportsEventStatus.UNKNOWN, statusDetail = null, venueName = null, priority = 50, broadcasts = emptyList(),
        updatedAtMs = listingStart - 4 * hour, source = source,
        sourceNote = if (source == SportsEvent.SOURCE_CATALOG) "Schedule from TV listings" else null,
        statusStale = source == SportsEvent.SOURCE_CATALOG,
    )

    private fun feedCbjNyr(start: Long = independentStart) = NativeSportsMatch(
        providerEventId = "401803300", leagueSlug = "nhl", startTimeMs = start, state = NativeMatchState.IN, detail = "End of 2nd",
        home = NativeCompetitor("New York Rangers", "Rangers", "NYR", "2"),
        away = NativeCompetitor("Columbus Blue Jackets", "Blue Jackets", "CBJ", "1"),
        updatedAtMs = ms("2026-12-14T01:07:00Z"),
    )

    private val nhlWindow = mapOf("nhl" to (listingStart - 24 * hour)..(listingStart + 48 * hour))

    /**
     * A catalog game 30 min before the feed's start: never overlaid (isListingOnly) AND it still suppresses the device game
     * (discovery compares against every backend event, catalog games included). No live state is shown anywhere.
     */
    @Test fun catalogGame_blocksTheDeviceGameAndIsNeverOverlaid() {
        val catalog = catalogCbjNyr()
        val feed = listOf(feedCbjNyr())
        assertTrue(catalog.isListingOnly)
        assertTrue("12 h dedupe counts the catalog game", SportsHybridDiscovery.discover(listOf(catalog), feed, nhlWindow, nowMs = null).isEmpty())
        assertTrue("catalog games are never paired", SportsStatusOverlay.pair(listOf(catalog), feed).isEmpty())
        val shown = SportsStatusOverlay.overlay(listOf(catalog), feed, withSchedule = true).single()
        assertSame(catalog, shown)
        assertFalse(shown.isLive)
        assertEquals(listingStart, shown.startTimeMs)
    }

    /**
     * The same backend JSON read by a build that does not parse `source` (customer 4.6.3 / 4.6.5 have no isListingOnly
     * filter in pair(), see `git show v4.6.3:.../SportsStatusOverlay.kt` line 43): within 3 h it IS paired and shown live.
     */
    @Test fun sameGameWithoutSourceField_isPairedWithinTolerance() {
        val asIngested = catalogCbjNyr(source = null)
        val feed = listOf(feedCbjNyr())
        assertFalse(asIngested.isListingOnly)
        assertEquals(asIngested.id, SportsStatusOverlay.pair(listOf(asIngested), feed).keys.single())
        val shown = SportsStatusOverlay.overlay(listOf(asIngested), feed, withSchedule = true).single()
        assertEquals(SportsEventStatus.LIVE, shown.status)
        assertEquals("2", shown.home!!.score); assertEquals("1", shown.away!!.score)
        assertEquals("live game keeps the listing start", listingStart, shown.startTimeMs)
    }

    /** With no backend game of the pair, the feed game is discovered at the feed's own start. */
    @Test fun noBackendGame_feedGameIsDiscoveredAtTheFeedTime() {
        val found = SportsHybridDiscovery.discover(emptyList(), listOf(feedCbjNyr()), nhlWindow, nowMs = null).single().event
        assertEquals(independentStart, found.startTimeMs)
        assertEquals(SportsEventStatus.LIVE, found.status)
        assertNull(found.source)
    }

    // ---- fakes ----------------------------------------------------------------------------------------------------

    private class OneShotApi(val events: List<SportsEvent>) : SportsApi {
        private val leagues = listOf(
            SportsLeague("nfl", "NFL", "NFL", 1, "football", "team"),
            SportsLeague("nhl", "NHL", "NHL", 2, "hockey", "team"),
        )
        override suspend fun home(): SportsApiResult<SportsHomePayload> =
            SportsApiResult.Success(SportsHomePayload(0, "c0", leagues, events.map { it.id }, events))
        override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> =
            SportsApiResult.Success(SportsEventsPayload("c1", emptyList()))
        override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> =
            SportsApiResult.Success(SportsEventsPayload("c0", emptyList()))
    }

    private class ListFeed(val result: List<NativeSportsMatch>) : SportsStatusFeed {
        var calls = 0
        override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long): List<NativeSportsMatch> {
            calls++
            return result.filter { NativeLeagueMap.goatLeagueId(it.leagueSlug) in leagueIds && it.startTimeMs in fromMs..toMs }
        }
    }
}
