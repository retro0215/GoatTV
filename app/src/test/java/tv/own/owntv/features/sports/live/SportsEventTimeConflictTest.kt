package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Event-time conflicts between the backend and the device feed (14 Dec 2026 event-time investigation), first pinned as
 * CURRENT behaviour (commit c5a5e4c8), now flipped deliberately to the owner-approved reconciliation R3 / R4 / R5
 * (RECONCILIATION-PROPOSALS-R1-R6.md; owner rules 14 Dec 2026: ESPN, the device feed, wins for official start times,
 * live / final status, scores and clocks; a stale or listing card never hides a genuine live game). Each flipped case
 * says what it pinned before ("WAS:").
 *
 *  - [SportsStatusOverlay.pair] pairs within [SportsStatusOverlay.START_TOLERANCE_MS] (3 h), TV-listings (catalog) games
 *    included (R3), and a stale backend card within [SportsStatusOverlay.STALE_PAIR_MS] (12 h) when the feed's state is
 *    ahead of it (R5). A forward state move applies ESPN's start, state, score and clock; the backend id and channels stay.
 *  - [SportsHybridDiscovery.discover] leaves a feed game out only when a backend card shows it (R4): a pairing, an
 *    upcoming duplicate within 3 h, or a card within 3 h already live / final. Never zero cards for a live game.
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
    private val nbcChannel = SportsChannelRef("c-nbc", "9001", null, "NBC", "USA | NBC", null, "nbc", 95, "network_exact")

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
        channels = listOf(nbcChannel),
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

    /** What the screen shows: overlaid backend cards plus discovered device games (hybrid mode). */
    private fun shown(backend: List<SportsEvent>, feed: List<NativeSportsMatch>, window: Map<String, LongRange> = nflWindow) =
        SportsStatusOverlay.overlay(backend, feed, withSchedule = true) +
            SportsHybridDiscovery.discover(backend, feed, window, nowMs = null).map { it.event }

    private fun assertLiveBillsPackers(card: SportsEvent, id: String = "evt_3f5bb18dc4ef522f3c24") {
        assertEquals(id, card.id)
        assertEquals(SportsEventStatus.LIVE, card.status)
        assertEquals("ESPN's start, not the stale backend start", kickoff, card.startTimeMs)
        assertEquals("2nd 5:00", card.statusDetail)
        assertEquals("7", card.home!!.score); assertEquals("10", card.away!!.score)
        assertEquals("backend channels kept", listOf(nbcChannel), card.channels)
        assertTrue(card.showsScores)
    }

    @Test fun constantsThisInvestigationDependsOn() {
        assertEquals(12 * hour, SportsHybridDiscovery.DEDUPE_WINDOW_MS) // still the backend-link acceptance window
        assertEquals(3 * hour, SportsStatusOverlay.START_TOLERANCE_MS)
        assertEquals(12 * hour, SportsStatusOverlay.STALE_PAIR_MS)
    }

    /**
     * The device case: backend start 5 h after the real kickoff. WAS: the live game appeared nowhere (dropped by the 12 h
     * dedupe, not paired). R5: the stale SCHEDULED card pairs with the live feed game: one card, live, ESPN start + score.
     */
    @Test fun backendFiveHoursLate_isPairedLiveWithEspnStart_oneCard() {
        val backend = backendBillsPackers(start = kickoff + 5 * hour)
        val feed = listOf(feedBillsPackers())

        assertTrue("the device game is not added: the backend card shows it", discovered(listOf(backend), feed).isEmpty())
        assertEquals(backend.id, SportsStatusOverlay.pair(listOf(backend), feed).keys.single())
        val cards = shown(listOf(backend), feed)
        assertEquals(1, cards.size)
        assertLiveBillsPackers(cards.single())
    }

    /** Within 3 h the backend card is overlaid (live + score) and no duplicate device game is added. */
    @Test fun backendWithinTolerance_cardIsOverlaidLiveAndNoDuplicate() {
        for (offset in listOf(0L, 30 * minute, -30 * minute, 3 * hour)) {
            val backend = backendBillsPackers(start = kickoff + offset)
            val feed = listOf(feedBillsPackers())
            assertTrue("offset $offset: no device game", discovered(listOf(backend), feed).isEmpty())
            val cards = shown(listOf(backend), feed)
            assertEquals("offset $offset", 1, cards.size)
            // WAS: a live game kept the backend's listed start. Owner rule: ESPN's official start wins once ESPN moves the
            // game forward (SCHEDULED → LIVE).
            assertLiveBillsPackers(cards.single())
        }
    }

    /** WAS the hidden band (3 h, 12 h]: dropped AND not paired. R5: paired and shown live, both edges, both directions. */
    @Test fun formerHiddenBand_isNowPairedLive() {
        val feed = listOf(feedBillsPackers())
        for (offset in listOf(3 * hour + 1, -(3 * hour + 1), 7 * hour + 20 * minute, 12 * hour, -12 * hour)) {
            val backend = backendBillsPackers(start = kickoff + offset)
            assertTrue("offset $offset: no duplicate", discovered(listOf(backend), feed).isEmpty())
            assertEquals("offset $offset: paired", backend.id, SportsStatusOverlay.pair(listOf(backend), feed).keys.single())
            assertLiveBillsPackers(shown(listOf(backend), feed).single())
        }
    }

    /**
     * Beyond 12 h nothing pairs: the stale backend card (SCHEDULED) stays AND the live device game is shown. A duplicate is
     * allowed only because they are unpaired; the live game is always visible (unchanged by R4 / R5).
     */
    @Test fun backendMoreThanTwelveHoursAway_liveDeviceGameStaysVisible() {
        val feed = listOf(feedBillsPackers())
        for (offset in listOf(12 * hour + 1, 13 * hour, -13 * hour)) {
            val backend = backendBillsPackers(start = kickoff + offset)
            val device = discovered(listOf(backend), feed).single().event
            assertTrue(SportsHybridDiscovery.isDeviceEventId(device.id))
            assertEquals(SportsEventStatus.LIVE, device.status)
            assertEquals(kickoff, device.startTimeMs)
            assertTrue("no channels of its own until linked", device.channels.isEmpty())
            assertTrue(SportsStatusOverlay.pair(listOf(backend), feed).isEmpty())
            assertEquals(1, shown(listOf(backend), feed).count { it.isLive })
        }
    }

    /**
     * A reschedule the backend has not seen (stale data). A not-started game moves to the feed's time when within 3 h
     * (unchanged). An NFL flex from 1:00 PM to 8:20 PM ET (7 h 20 min): WAS the old time kept and the game hidden, also
     * once live; then (R4) the device game shown at the real time beside the stale card before kickoff. NOW (owner 14 Dec
     * 2026, before-kickoff correction): the unambiguous stale card takes ESPN's start before kickoff (one card); once live
     * (R5) it shows LIVE at ESPN's start (still one card).
     */
    @Test fun unseenReschedule_preTakesTheRealTime_liveStaysOneCard() {
        val near = backendBillsPackers(start = kickoff - 2 * hour)
        val pre = listOf(feedBillsPackers(state = NativeMatchState.PRE, detail = null))
        val moved = SportsStatusOverlay.overlay(listOf(near), pre, withSchedule = true).single()
        assertEquals("withSchedule moves a not-started game to the feed time", kickoff, moved.startTimeMs)

        val flexed = backendBillsPackers(start = kickoff - (7 * hour + 20 * minute))
        // WAS (R4): the stale card kept its time and the device game was shown beside it. Owner 14 Dec 2026 (before
        // kickoff): the unambiguous stale card takes ESPN's start: one card ([SportsReconciliationTasksTest]).
        val corrected = SportsStatusOverlay.overlay(listOf(flexed), pre, withSchedule = true).single()
        assertEquals(kickoff, corrected.startTimeMs)
        assertEquals(SportsEventStatus.SCHEDULED, corrected.status)
        assertTrue(discovered(listOf(flexed), pre).isEmpty())
        // later, while live: one card
        assertTrue(discovered(listOf(flexed), listOf(feedBillsPackers())).isEmpty())
        assertLiveBillsPackers(shown(listOf(flexed), listOf(feedBillsPackers())).single())
    }

    /** Whole decorator (/home with hybrid on), backend 5 h late. WAS: only the unchanged SCHEDULED card. NOW: it, live. */
    @Test fun decoratorHome_backendFiveHoursLate_servesOneLiveCard() = runBlocking {
        val backend = backendBillsPackers(start = kickoff + 5 * hour)
        val api = OneShotApi(listOf(backend))
        val feed = ListFeed(listOf(feedBillsPackers()))
        val out = (api.withStatusOverlay(feed, enabled = { true }, clock = { now }, discover = { true }).home() as SportsApiResult.Success).value
        assertEquals(1, out.events.size)
        assertLiveBillsPackers(out.events.single())
        assertTrue(feed.calls > 0)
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

    /**
     * A stale card 6 h off and the game not started: the device game is shown at the real time (R4). When ESPN says it
     * is live, a device-only update (no backend request) pairs the stale card (R5) AND removes the device copy at once:
     * never two cards for the live game, not even until the next backend refresh.
     */
    @Test fun deviceUpdate_whenTheGameGoesLive_theDeviceCopyLeavesAtOnce() = runBlocking {
        val backend = backendBillsPackers(start = kickoff + 6 * hour)
        val rev = kotlinx.coroutines.flow.MutableStateFlow(1L)
        // ESPN's time "TBD" before kickoff: not a before-kickoff correction, so two cards until the game is live.
        var games = listOf(feedBillsPackers(state = NativeMatchState.PRE, detail = "TBD"))
        val feed = object : SportsStatusFeed {
            override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long) = games
            override val revision get() = rev
        }
        val api = OneShotApi(listOf(backend)).withStatusOverlay(feed, enabled = { true }, clock = { kickoff - hour }, discover = { true })
        val home = (api.home() as SportsApiResult.Success).value.events
        assertEquals(2, home.size) // stale card + the upcoming game at its real time
        val deviceId = home.single { SportsHybridDiscovery.isDeviceEventId(it.id) }.id

        games = listOf(feedBillsPackers())
        rev.value = 2L
        val update = api.deviceUpdate() as SportsDeviceUpdate.Revert
        assertEquals(setOf(deviceId), update.remove)
        assertLiveBillsPackers(update.restore.single())
        // the next backend refresh reloads /home (one card from then on)
        assertTrue(api.eventsSince("c0") is SportsApiResult.Rejected)
        val reloaded = (api.home() as SportsApiResult.Success).value.events
        assertLiveBillsPackers(reloaded.single())
    }

    // ---- real onn cases, 13/14 Dec 2026 (owner's R5 regression list) ------------------------------------------------

    private val chargers = SportsTeam("nfl.lac", "Los Angeles Chargers", "Chargers", "LAC", logoUrl = null, score = null)
    private val raiders = SportsTeam("nfl.lv", "Las Vegas Raiders", "Raiders", "LV", logoUrl = null, score = null)
    private val realChargersRaiders = ms("2026-12-13T21:05:00Z")
    private val syntheticChargersRaiders = ms("2026-12-14T02:47:00Z") // 5 h 42 min after the real start
    private val onnNow = ms("2026-12-14T03:30:00Z")

    /**
     * (a) Backend Chargers @ Raiders LIVE 10-7 at a synthetic 02:47Z while ESPN has the real 21:05Z game FINAL. A
     * finished game must not stay live: one card, FINAL, ESPN score and start, backend id and channels. Holds even when
     * the backend's update time is newer than the feed's (ESPN wins for final status). The final score is illustrative.
     */
    @Test fun realCase_backendLiveSynthetic_espnFinal_showsFinalOneCard() {
        for (backendUpdated in listOf(onnNow - 3 * hour, onnNow - minute)) {
            val backend = SportsEvent(
                id = "evt_lacatlv0000000000001", leagueId = "nfl", title = null,
                away = chargers.copy(score = "10"), home = raiders.copy(score = "7"),
                startTimeMs = syntheticChargersRaiders, status = SportsEventStatus.LIVE, statusDetail = "2nd 3:12", venueName = null,
                priority = 60, broadcasts = emptyList(), updatedAtMs = backendUpdated, channels = listOf(nbcChannel),
            )
            val espn = NativeSportsMatch(
                providerEventId = "401772911", leagueSlug = "nfl", startTimeMs = realChargersRaiders, state = NativeMatchState.POST,
                detail = "Final", home = NativeCompetitor("Las Vegas Raiders", "Raiders", "LV", "24"),
                away = NativeCompetitor("Los Angeles Chargers", "Chargers", "LAC", "17"), updatedAtMs = onnNow - 2 * hour,
            )
            val window = mapOf("nfl" to (onnNow - 24 * hour)..(onnNow + 48 * hour))
            val cards = shown(listOf(backend), listOf(espn), window)
            assertEquals("updated $backendUpdated: one card", 1, cards.size)
            val card = cards.single()
            assertEquals(backend.id, card.id)
            assertEquals(SportsEventStatus.FINAL, card.status)
            assertFalse(card.isLive)
            assertEquals("24", card.home!!.score); assertEquals("17", card.away!!.score)
            assertEquals(realChargersRaiders, card.startTimeMs)
            assertEquals(listOf(nbcChannel), card.channels)
        }
    }

    /**
     * (b) Backend Bills @ Packers SCHEDULED at 08:57Z (3:57 AM ET) while ESPN has the real game LIVE at 01:20Z (8:20 PM
     * ET), 7 h 37 min apart: one card, LIVE, ESPN start and score.
     */
    @Test fun realCase_backendScheduledAt0857Z_espnLiveAt0120Z_showsLiveOneCard() {
        val backend = backendBillsPackers(start = ms("2026-12-14T08:57:00Z"))
        val cards = shown(listOf(backend), listOf(feedBillsPackers()))
        assertEquals(1, cards.size)
        assertLiveBillsPackers(cards.single())
    }

    /** Through the store (/home with hybrid on) for both real cases at once: two cards, one FINAL and one LIVE. */
    @Test fun realCases_throughTheDecorator() = runBlocking {
        val lacLv = SportsEvent(
            id = "evt_lacatlv0000000000001", leagueId = "nfl", title = null, away = chargers.copy(score = "10"), home = raiders.copy(score = "7"),
            startTimeMs = syntheticChargersRaiders, status = SportsEventStatus.LIVE, statusDetail = null, venueName = null,
            priority = 60, broadcasts = emptyList(), updatedAtMs = now - minute,
        )
        val bufGb = backendBillsPackers(start = ms("2026-12-14T08:57:00Z"))
        val espnFinal = NativeSportsMatch("401772911", "nfl", realChargersRaiders, NativeMatchState.POST, "Final",
            NativeCompetitor("Las Vegas Raiders", "Raiders", "LV", "24"), NativeCompetitor("Los Angeles Chargers", "Chargers", "LAC", "17"), now - hour)
        val out = (OneShotApi(listOf(lacLv, bufGb)).withStatusOverlay(ListFeed(listOf(espnFinal, feedBillsPackers())), enabled = { true }, clock = { now }, discover = { true })
            .home() as SportsApiResult.Success).value
        assertEquals(2, out.events.size)
        assertEquals(SportsEventStatus.FINAL, out.events.single { it.id == lacLv.id }.status)
        assertLiveBillsPackers(out.events.single { it.id == bufGb.id })
    }

    /** Backend LIVE vs ESPN FINAL within 3 h: FINAL too (a forward move is never refused as "older"). */
    @Test fun backendLive_espnFinal_nearStart_isFinal() {
        val backend = backendBillsPackers(start = kickoff, status = SportsEventStatus.LIVE).copy(updatedAtMs = now + minute)
        val final = feedBillsPackers(state = NativeMatchState.POST, detail = "Final")
        val card = shown(listOf(backend), listOf(final)).single()
        assertEquals(SportsEventStatus.FINAL, card.status)
        assertEquals(backend.id, card.id)
    }

    /** A feed state that is NOT ahead (both scheduled) never pairs beyond 3 h: a stale time is not "corrected" then. */
    @Test fun staleCardWithoutStateDifference_isNotPairedBeyondThreeHours() {
        val backend = backendBillsPackers(start = kickoff + 5 * hour)
        // WAS: both scheduled never paired beyond 3 h. Owner 14 Dec 2026: they do (before-kickoff correction), except when
        // ESPN's time is "TBD" or the pairing is ambiguous ([SportsReconciliationTasksTest]).
        val pre = feedBillsPackers(state = NativeMatchState.PRE, detail = "TBD")
        assertTrue(SportsStatusOverlay.pair(listOf(backend), listOf(pre)).isEmpty())
        // backend LIVE + feed LIVE 5 h apart: same state, not ahead: no pairing; the live device game stays visible
        val live = backendBillsPackers(start = kickoff + 5 * hour, status = SportsEventStatus.LIVE)
        assertTrue(SportsStatusOverlay.pair(listOf(live), listOf(feedBillsPackers())).isEmpty())
    }

    /** An ambiguous identity never pairs and never hides a live game (R4): the live device game is shown. */
    @Test fun ambiguousIdentity_neverHidesTheLiveGame() {
        // Same abbreviation and short name missing: AMBIGUOUS for both teams.
        val ambiguous = backendBillsPackers(start = kickoff).copy(
            away = SportsTeam(null, "Buffalo B.", null, "BUF", null, null), home = SportsTeam(null, "Green Bay P.", null, "GB", null, null),
        )
        val live = listOf(feedBillsPackers())
        assertTrue(SportsStatusOverlay.pair(listOf(ambiguous), live).isEmpty())
        assertEquals(SportsEventStatus.LIVE, discovered(listOf(ambiguous), live).single().event.status)
        // ...but an upcoming game with the same ambiguous card within 3 h is still not duplicated
        assertTrue(discovered(listOf(ambiguous), listOf(feedBillsPackers(state = NativeMatchState.PRE, detail = null))).isEmpty())
    }

    /** Two stale cards of the same pair: the stale pairing is not unique, so nothing pairs and the live game is shown. */
    @Test fun twoStaleCards_noUniquePairing_liveGameShown() {
        val a = backendBillsPackers(start = kickoff + 5 * hour)
        val b = backendBillsPackers(start = kickoff - 6 * hour, id = "evt_3f5bb18dc4ef522f3c25")
        val feed = listOf(feedBillsPackers())
        assertTrue(SportsStatusOverlay.pair(listOf(a, b), feed).isEmpty())
        assertEquals(1, shown(listOf(a, b), feed).count { it.isLive })
    }

    /**
     * MLB doubleheader: game 2's SCHEDULED card is near its own feed game, so it is never paired with game 1's FINAL
     * (6 h earlier); game 1, which the backend lacks, is shown as a device game.
     */
    @Test fun doubleheader_stalePassNeverStealsANearPairing() {
        val g1 = ms("2026-07-04T17:05:00Z"); val g2 = ms("2026-07-04T23:05:00Z"); val t = ms("2026-07-04T23:00:00Z")
        val yankees = SportsTeam("mlb.nyy", "New York Yankees", "Yankees", "NYY", null, null)
        val redSox = SportsTeam("mlb.bos", "Boston Red Sox", "Red Sox", "BOS", null, null)
        val game2 = SportsEvent("evt_mlbdh00000000002", "mlb", null, redSox, yankees, g2, SportsEventStatus.SCHEDULED, null, null, 40, emptyList(), t - hour)
        fun m(id: String, start: Long, state: NativeMatchState) = NativeSportsMatch(id, "mlb", start, state, null,
            NativeCompetitor("New York Yankees", "Yankees", "NYY", if (state == NativeMatchState.PRE) null else "5"),
            NativeCompetitor("Boston Red Sox", "Red Sox", "BOS", if (state == NativeMatchState.PRE) null else "3"), t)
        val feed = listOf(m("1", g1, NativeMatchState.POST), m("2", g2 + 5 * minute, NativeMatchState.PRE))
        val pairs = SportsStatusOverlay.pair(listOf(game2), feed)
        assertEquals("2", pairs.getValue(game2.id).providerEventId)
        val found = SportsHybridDiscovery.discover(listOf(game2), feed, mapOf("mlb" to (t - 24 * hour)..(t + 24 * hour)), nowMs = null)
        assertEquals(SportsEventStatus.FINAL, found.single().event.status)
    }

    // ---- TV-listings (catalog) games ------------------------------------------------------------------------------

    private val listingStart = ms("2026-12-13T22:30:00Z") // Disney+ Events 117/118 "@ 13 Dec 05:30 PM ET"
    private val independentStart = ms("2026-12-13T23:00:00Z") // independent schedule, trace_match2.mjs line 18
    private val cbj = SportsTeam("nhl.cbj", "Columbus Blue Jackets", "Blue Jackets", "CBJ", logoUrl = null, score = null)
    private val nyr = SportsTeam("nhl.nyr", "New York Rangers", "Rangers", "NYR", logoUrl = null, score = null)
    private val disneyChannel = SportsChannelRef("c-d117", "117", null, "Disney+ Events 117", "USA | Disney+ Events", null, null, 90, "catalog-slot")

    private fun catalogCbjNyr(source: String? = SportsEvent.SOURCE_CATALOG, start: Long = listingStart) = SportsEvent(
        id = "evt_cat0123456789abcdef0123", leagueId = "nhl", title = null, away = cbj, home = nyr, startTimeMs = start,
        // served at ~8 PM ET: past start + grace, so the backend sends the SB-070 stale shape (UNKNOWN)
        status = SportsEventStatus.UNKNOWN, statusDetail = null, venueName = null, priority = 50, broadcasts = emptyList(),
        // a catalog game's updatedAt is the time it was served: newer than the feed's answer
        updatedAtMs = ms("2026-12-14T01:08:00Z"), source = source,
        sourceNote = if (source == SportsEvent.SOURCE_CATALOG) "Schedule from TV listings" else null,
        statusStale = source == SportsEvent.SOURCE_CATALOG,
        timeSource = if (source == SportsEvent.SOURCE_CATALOG) SportsEvent.TIME_SOURCE_LISTING else null,
        channels = listOf(disneyChannel),
    )

    private fun feedCbjNyr(start: Long = independentStart, state: NativeMatchState = NativeMatchState.IN) = NativeSportsMatch(
        providerEventId = "401803300", leagueSlug = "nhl", startTimeMs = start, state = state,
        detail = if (state == NativeMatchState.PRE) null else "End of 2nd",
        home = NativeCompetitor("New York Rangers", "Rangers", "NYR", if (state == NativeMatchState.PRE) null else "2"),
        away = NativeCompetitor("Columbus Blue Jackets", "Blue Jackets", "CBJ", if (state == NativeMatchState.PRE) null else "1"),
        updatedAtMs = ms("2026-12-14T01:07:00Z"),
    )

    private val nhlWindow = mapOf("nhl" to (listingStart - 24 * hour)..(listingStart + 48 * hour))

    /**
     * A catalog game 30 min before the feed's start. WAS: never overlaid AND it hid the device game (no live state
     * anywhere). R3: it pairs (SAME identity, unique, within 3 h): ESPN's start, live state, score and clock; its listing
     * channels stay; no device duplicate; no more "Schedule from TV listings" or listing time.
     */
    @Test fun catalogGame_isPairedWithTheFeed_showsEspnStartLiveAndScore() {
        val catalog = catalogCbjNyr()
        val feed = listOf(feedCbjNyr())
        assertTrue(catalog.isListingOnly)
        assertTrue(catalog.startIsListing)
        assertTrue("the catalog card shows the game: no device copy", SportsHybridDiscovery.discover(listOf(catalog), feed, nhlWindow, nowMs = null).isEmpty())
        assertEquals(catalog.id, SportsStatusOverlay.pair(listOf(catalog), feed).keys.single())
        val shown = SportsStatusOverlay.overlay(listOf(catalog), feed, withSchedule = false).single()
        assertEquals(catalog.id, shown.id)
        assertTrue(shown.feedConfirmed)
        assertFalse(shown.isListingOnly)
        assertFalse(shown.startIsListing)
        assertTrue(shown.isLive)
        assertTrue(shown.showsScores)
        assertEquals("2", shown.home!!.score); assertEquals("1", shown.away!!.score)
        assertEquals("End of 2nd", shown.statusDetail)
        assertEquals("ESPN's start replaces the 5:30 PM listing time", independentStart, shown.startTimeMs)
        assertEquals(listOf(disneyChannel), shown.channels)
        assertFalse(SportsEventPresentation.fromTvListings(shown))
        assertFalse(shown.statusStale)
        assertEquals(SportsEventPresentation.Status.Live("End of 2nd", false), SportsEventPresentation.status(shown))
    }

    /** R3 before puck drop: a scheduled catalog game takes ESPN's start (and drops the listing label), still scheduled. */
    @Test fun catalogGame_beforeStart_takesEspnStart() {
        val catalog = catalogCbjNyr().copy(status = SportsEventStatus.SCHEDULED, statusStale = false)
        val shown = SportsStatusOverlay.overlay(listOf(catalog), listOf(feedCbjNyr(state = NativeMatchState.PRE)), withSchedule = false).single()
        assertEquals(SportsEventStatus.SCHEDULED, shown.status)
        assertEquals(independentStart, shown.startTimeMs)
        assertFalse(shown.startIsListing)
        assertFalse(shown.showsScores)
    }

    /**
     * R3 pairs within 3 h only: a catalog game 4 h off is not paired (no stale pass for listing games), and the live feed
     * game is shown beside it (R4: a listing card never hides a live game).
     */
    @Test fun catalogGameBeyondThreeHours_notPaired_liveDeviceGameShown() {
        val catalog = catalogCbjNyr(start = independentStart - 4 * hour)
        val feed = listOf(feedCbjNyr())
        assertTrue(SportsStatusOverlay.pair(listOf(catalog), feed).isEmpty())
        val device = SportsHybridDiscovery.discover(listOf(catalog), feed, nhlWindow, nowMs = null).single().event
        assertTrue(device.isLive)
    }

    /**
     * The same backend JSON read without `source` (customer 4.6.3 / 4.6.5 shape): within 3 h it IS paired and shown live.
     * WAS: the live game kept the listing start. Owner rule: a forward state move takes ESPN's official start.
     */
    @Test fun sameGameWithoutSourceField_isPairedWithinTolerance() {
        val asIngested = catalogCbjNyr(source = null)
        val feed = listOf(feedCbjNyr())
        assertFalse(asIngested.isListingOnly)
        assertEquals(asIngested.id, SportsStatusOverlay.pair(listOf(asIngested), feed).keys.single())
        val shown = SportsStatusOverlay.overlay(listOf(asIngested), feed, withSchedule = true).single()
        assertEquals(SportsEventStatus.LIVE, shown.status)
        assertEquals("2", shown.home!!.score); assertEquals("1", shown.away!!.score)
        assertEquals(independentStart, shown.startTimeMs)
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
