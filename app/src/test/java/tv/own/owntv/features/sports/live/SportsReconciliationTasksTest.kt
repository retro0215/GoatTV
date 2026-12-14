package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner-approved reconciliation tasks (14 Dec 2026), on top of R3 / R4 / R5 ([SportsEventTimeConflictTest]):
 *  1. before kickoff, a stale backend card 3-12 h from ESPN's start pairs (both SCHEDULED, SAME identities, unique both
 *     ways, no rematch within 36 h, ESPN time not TBD) and shows ONE card at ESPN's official start with its channels;
 *  2. a card with home / away swapped pairs only with SAME identities, the same ESPN (US/Eastern) day, within 3 h and no
 *     other game of the two teams within 36 h (backend events carry no ESPN id: no id match is possible); the card then
 *     shows ESPN's sides with each score on the right team;
 *  3. a stale backend POSTPONED / CANCELED never overrides a fresher verified ESPN LIVE / FINAL; ESPN POSTPONED /
 *     CANCELED wins over a backend SCHEDULED and over a TV-listings game.
 * Offline fixtures only.
 */
class SportsReconciliationTasksTest {

    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()
    private val minute = 60_000L
    private val hour = 3_600_000L

    private val kickoff = ms("2026-12-14T01:20:00Z") // Bills @ Packers, SNF 8:20 PM ET Sun 13 Dec
    private val now = kickoff - 9 * hour // Sunday morning: nothing has started

    private val bills = SportsTeam("nfl.buf", "Buffalo Bills", "Bills", "BUF", logoUrl = null, score = null)
    private val packers = SportsTeam("nfl.gb", "Green Bay Packers", "Packers", "GB", logoUrl = null, score = null)
    private val nbc = SportsChannelRef("c-nbc", "9001", null, "NBC", "USA | NBC", null, "nbc", 95, "network_exact")

    private fun backend(
        start: Long,
        id: String = "evt_3f5bb18dc4ef522f3c24",
        status: SportsEventStatus = SportsEventStatus.SCHEDULED,
        away: SportsTeam = bills,
        home: SportsTeam = packers,
        updatedAt: Long = now - 2 * hour,
        source: String? = null,
    ) = SportsEvent(
        id = id, leagueId = "nfl", title = null, away = away, home = home, startTimeMs = start, status = status,
        statusDetail = null, venueName = null, priority = 60, broadcasts = listOf(SportsBroadcast("NBC", "TV", "NATIONAL", "nbc")),
        updatedAtMs = updatedAt, channels = listOf(nbc), source = source,
        sourceNote = if (source == SportsEvent.SOURCE_CATALOG) "Schedule from TV listings" else null,
        timeSource = if (source == SportsEvent.SOURCE_CATALOG) SportsEvent.TIME_SOURCE_LISTING else null,
    )

    private fun feed(
        start: Long = kickoff,
        state: NativeMatchState = NativeMatchState.PRE,
        detail: String? = null,
        id: String = "401873122",
        homeScore: String = "7",
        awayScore: String = "10",
        fetchedAt: Long = now,
        swapTeams: Boolean = false,
    ): NativeSportsMatch {
        val scored = state == NativeMatchState.IN || state == NativeMatchState.POST || state == NativeMatchState.DELAYED
        val gb = NativeCompetitor("Green Bay Packers", "Packers", "GB", if (scored) homeScore else null)
        val buf = NativeCompetitor("Buffalo Bills", "Bills", "BUF", if (scored) awayScore else null)
        return NativeSportsMatch(id, "nfl", start, state, detail, home = if (swapTeams) buf else gb, away = if (swapTeams) gb else buf, updatedAtMs = fetchedAt)
    }

    private val window = mapOf("nfl" to (now - 24 * hour)..(now + 72 * hour))

    private fun shown(events: List<SportsEvent>, matches: List<NativeSportsMatch>, withSchedule: Boolean = true) =
        SportsStatusOverlay.overlay(events, matches, withSchedule = withSchedule) +
            SportsHybridDiscovery.discover(events, matches, window, nowMs = null).map { it.event }

    // ---- 1. before kickoff ------------------------------------------------------------------------------------------

    /** An unseen flex (backend 1:00 PM ET, ESPN 8:20 PM ET; 7 h 20 min): ONE card, ESPN's start, backend id + channels. */
    @Test fun beforeKickoff_staleCardTakesEspnStart_oneCard() {
        for (offset in listOf(-(7 * hour + 20 * minute), 3 * hour + 1, 5 * hour, 12 * hour, -12 * hour)) {
            val card = backend(start = kickoff + offset)
            val cards = shown(listOf(card), listOf(feed()))
            assertEquals("offset $offset: one card", 1, cards.size)
            val c = cards.single()
            assertEquals(card.id, c.id)
            assertEquals("offset $offset: ESPN's official start", kickoff, c.startTimeMs)
            assertEquals(SportsEventStatus.SCHEDULED, c.status)
            assertEquals(listOf(nbc), c.channels)
            assertFalse(c.showsScores)
        }
    }

    /** ESPN is authoritative for the start: the correction applies even when the backend updated after ESPN answered. */
    @Test fun beforeKickoff_correctionDoesNotDependOnUpdateTimes() {
        val card = backend(start = kickoff - 6 * hour, updatedAt = now + hour)
        assertEquals(kickoff, SportsStatusOverlay.overlay(listOf(card), listOf(feed()), withSchedule = true).single().startTimeMs)
        // also without hybrid discovery (overlay only): the stored time is still corrected
        assertEquals(kickoff, SportsStatusOverlay.overlay(listOf(card), listOf(feed()), withSchedule = false).single().startTimeMs)
    }

    /** Ambiguous cases keep today's safe behaviour: the stale card stays as it is and the ESPN game is shown. */
    @Test fun beforeKickoff_ambiguous_keepsBothAndNeverHidesTheEspnGame() {
        val stale = backend(start = kickoff - 7 * hour)
        fun assertSafe(why: String, events: List<SportsEvent>, matches: List<NativeSportsMatch>) {
            assertNull(why, SportsStatusOverlay.pair(events, matches)[stale.id])
            val cards = shown(events, matches)
            assertTrue("$why: the stale card is not moved", cards.any { it.id == stale.id && it.startTimeMs == stale.startTimeMs })
            assertTrue("$why: the ESPN game is shown at its time", cards.any { SportsHybridDiscovery.isDeviceEventId(it.id) && it.startTimeMs == kickoff })
        }
        // a rematch / second game of the same teams within 36 h in the feed (either orientation)
        assertSafe("feed rematch", listOf(stale), listOf(feed(), feed(start = kickoff + 30 * hour, id = "401873999", swapTeams = true)))
        // another backend game of the same teams within 36 h
        assertSafe("backend rematch", listOf(stale, backend(start = kickoff - 30 * hour, id = "evt_3f5bb18dc4ef522f3c99")), listOf(feed()))
        // ESPN's time is a placeholder ("TBD"): nothing to correct to
        assertSafe("TBD", listOf(stale), listOf(feed(detail = "TBD")))
        // abbreviation-only identity (AMBIGUOUS)
        val abbr = stale.copy(away = SportsTeam(null, "Buffalo B.", null, "BUF", null, null), home = SportsTeam(null, "Green Bay P.", null, "GB", null, null))
        assertNull(SportsStatusOverlay.pair(listOf(abbr), listOf(feed()))[abbr.id])
        assertTrue(SportsHybridDiscovery.discover(listOf(abbr), listOf(feed()), window, nowMs = null).single().event.startTimeMs == kickoff)
        // a TV-listings card is not a stale stored game: R3 pairs it within 3 h only
        val listing = backend(start = kickoff - 5 * hour, source = SportsEvent.SOURCE_CATALOG)
        assertTrue(SportsStatusOverlay.pair(listOf(listing), listOf(feed())).isEmpty())
    }

    /** Through the decorator (/home, hybrid on): one card at ESPN's time instead of stale card + ESPN card. */
    @Test fun beforeKickoff_throughTheDecorator_oneCard() = runBlocking {
        val card = backend(start = kickoff - (7 * hour + 20 * minute))
        val out = (OneShotApi(listOf(card)).withStatusOverlay(ListFeed(listOf(feed())), enabled = { true }, clock = { now }, discover = { true })
            .home() as SportsApiResult.Success).value.events
        assertEquals(1, out.size)
        assertEquals(card.id, out.single().id)
        assertEquals(kickoff, out.single().startTimeMs)
        assertEquals(listOf(nbc), out.single().channels)
    }

    // ---- 2. reversed home / away ------------------------------------------------------------------------------------

    /** Backend has Packers @ Bills (sides swapped) 30 min early, ESPN Bills @ Packers live: one card in ESPN's orientation. */
    @Test fun reversedSides_pairedWithStrictEvidence_showsEspnSidesAndScores() {
        val swapped = backend(start = kickoff - 30 * minute, away = packers, home = bills)
        val live = feed(state = NativeMatchState.IN, detail = "2nd 5:00", fetchedAt = kickoff + hour)
        assertEquals(swapped.id, SportsStatusOverlay.pair(listOf(swapped), listOf(live)).keys.single())
        val cards = shown(listOf(swapped), listOf(live))
        assertEquals(1, cards.size)
        val c = cards.single()
        assertEquals(swapped.id, c.id)
        assertEquals("ESPN's home", "nfl.gb", c.home!!.id); assertEquals("7", c.home!!.score)
        assertEquals("ESPN's away", "nfl.buf", c.away!!.id); assertEquals("10", c.away!!.score)
        assertEquals(SportsEventStatus.LIVE, c.status)
        assertEquals(kickoff, c.startTimeMs)
        assertEquals(listOf(nbc), c.channels)
    }

    /** Swapped and nothing else to change (both FINAL): the card still shows ESPN's orientation. */
    @Test fun reversedSides_orientationAppliesEvenWithoutAnyOtherChange() {
        val swapped = backend(start = kickoff, away = packers.copy(score = "37"), home = bills.copy(score = "40"), status = SportsEventStatus.FINAL)
        val final = feed(state = NativeMatchState.POST, detail = "Final", homeScore = "37", awayScore = "40")
        val c = SportsStatusOverlay.overlay(listOf(swapped), listOf(final)).single()
        assertEquals("nfl.gb", c.home!!.id); assertEquals("37", c.home!!.score)
        assertEquals("nfl.buf", c.away!!.id); assertEquals("40", c.away!!.score)
    }

    /** A linked backend answer with swapped sides (acceptsLink allows it) gets each score on the right team too. */
    @Test fun reversedSides_linkedAnswerScoresGoToTheRightTeam() {
        val swapped = backend(start = kickoff, away = packers, home = bills)
        val c = SportsStatusOverlay.applyPaired(swapped, feed(state = NativeMatchState.IN, detail = "Q1", fetchedAt = kickoff), withSchedule = true)!!
        assertEquals("nfl.gb", c.home!!.id); assertEquals("7", c.home!!.score)
        assertEquals("nfl.buf", c.away!!.id); assertEquals("10", c.away!!.score)
    }

    /** Insufficient evidence: never merged; the live ESPN game stays visible (never hidden behind the swapped card). */
    @Test fun reversedSides_insufficientEvidence_neverMerged() {
        val live = feed(state = NativeMatchState.IN, detail = "Q1", fetchedAt = kickoff + hour)
        val swapped = backend(start = kickoff - 30 * minute, away = packers, home = bills)
        fun assertNotMerged(why: String, events: List<SportsEvent>, matches: List<NativeSportsMatch>) {
            assertTrue(why, SportsStatusOverlay.pair(events, matches).isEmpty())
            assertTrue("$why: live ESPN game shown", shown(events, matches).any { it.isLive && SportsHybridDiscovery.isDeviceEventId(it.id) })
        }
        // series / back-to-back: another ESPN game of the two teams within 36 h, either orientation
        assertNotMerged("feed series", listOf(swapped), listOf(live, feed(start = kickoff + 24 * hour, id = "401873555")))
        assertNotMerged("feed series swapped", listOf(swapped), listOf(live, feed(start = kickoff - 35 * hour, id = "401873556", swapTeams = true)))
        // another backend game of the two teams within 36 h
        assertNotMerged("backend series", listOf(swapped, backend(start = kickoff + 26 * hour, id = "evt_3f5bb18dc4ef522f3c77")), listOf(live))
        // abbreviation-only identities
        val abbr = swapped.copy(away = SportsTeam(null, "GB P.", null, "GB", null, null), home = SportsTeam(null, "BUF B.", null, "BUF", null, null))
        assertNotMerged("abbreviation only", listOf(abbr), listOf(live))
        // more than 3 h apart (reversed sides never use the stale pass)
        assertNotMerged("4 h apart", listOf(swapped.copy(startTimeMs = kickoff - 4 * hour)), listOf(live))
    }

    /** Different ESPN (US/Eastern) days: 11:30 PM ET vs 12:30 AM ET next day, 1 h apart, sides swapped: not paired. */
    @Test fun reversedSides_differentEasternDay_notPaired() {
        val late = ms("2026-12-14T04:30:00Z") // 11:30 PM ET Sun
        val swapped = backend(start = late + hour, away = packers, home = bills) // 00:30 AM ET Mon
        assertTrue(SportsStatusOverlay.pair(listOf(swapped), listOf(feed(start = late))).isEmpty())
        assertEquals(swapped.id, SportsStatusOverlay.pair(listOf(swapped.copy(startTimeMs = late + 20 * minute)), listOf(feed(start = late))).keys.single())
    }

    /** A since-delta carries only changed events: the rematch check uses the whole held slate. */
    @Test fun reversedSides_rematchCheckSeesTheWholeSlate() {
        val swapped = backend(start = kickoff - 30 * minute, away = packers, home = bills)
        val other = backend(start = kickoff + 20 * hour, id = "evt_3f5bb18dc4ef522f3c66")
        val live = listOf(feed(state = NativeMatchState.IN, detail = "Q1", fetchedAt = kickoff))
        assertEquals(swapped.id, SportsStatusOverlay.pair(listOf(swapped), live).keys.single())
        assertTrue(SportsStatusOverlay.pair(listOf(swapped), live, slate = listOf(swapped, other)).isEmpty())
    }

    /** The straight pairing is unchanged when a swapped duplicate card exists: the swapped one is a rematch candidate. */
    @Test fun straightPairingWinsOverASwappedDuplicate() {
        val straight = backend(start = kickoff)
        val swapped = backend(start = kickoff + 10 * minute, id = "evt_3f5bb18dc4ef522f3c55", away = packers, home = bills)
        val pairs = SportsStatusOverlay.pair(listOf(straight, swapped), listOf(feed()))
        assertEquals(setOf(straight.id), pairs.keys)
    }

    // ---- 3. cancelled / postponed conflicts ------------------------------------------------------------------------

    private val liveAt = kickoff + hour

    /** A stale backend POSTPONED (updated before ESPN answered) vs ESPN LIVE: LIVE with the score, one card. */
    @Test fun stalePostponed_vsFresherEspnLive_isLive() {
        for (status in listOf(SportsEventStatus.POSTPONED, SportsEventStatus.CANCELED)) {
            val card = backend(start = kickoff, status = status, updatedAt = liveAt - 3 * hour)
            val live = feed(state = NativeMatchState.IN, detail = "2nd 5:00", fetchedAt = liveAt)
            val cards = shown(listOf(card), listOf(live))
            assertEquals("$status: one card", 1, cards.size)
            val c = cards.single()
            assertEquals(card.id, c.id)
            assertEquals(SportsEventStatus.LIVE, c.status)
            assertTrue(c.showsScores)
            assertEquals(listOf(nbc), c.channels)
        }
    }

    @Test fun staleCanceled_vsFresherEspnFinal_isFinal() {
        val card = backend(start = kickoff, status = SportsEventStatus.CANCELED, updatedAt = liveAt)
        val final = feed(state = NativeMatchState.POST, detail = "Final", fetchedAt = liveAt + 3 * hour)
        assertEquals(SportsEventStatus.FINAL, shown(listOf(card), listOf(final)).single().status)
    }

    /** The postponed game was played later (6 h after the stored time): paired via the stale pass when ESPN is fresher. */
    @Test fun stalePostponed_playedLater_isPaired() {
        val card = backend(start = kickoff - 6 * hour, status = SportsEventStatus.POSTPONED, updatedAt = liveAt - 5 * hour)
        val live = feed(state = NativeMatchState.IN, detail = "Q2", fetchedAt = liveAt)
        val c = shown(listOf(card), listOf(live)).single()
        assertEquals(SportsEventStatus.LIVE, c.status)
        assertEquals(kickoff, c.startTimeMs)
    }

    /** A backend POSTPONED newer than ESPN's answer is not overridden, but the live ESPN game is never hidden. */
    @Test fun newerBackendPostponed_isKept_andTheLiveGameStaysVisible() {
        val card = backend(start = kickoff, status = SportsEventStatus.POSTPONED, updatedAt = liveAt + minute)
        val live = feed(state = NativeMatchState.IN, detail = "Q2", fetchedAt = liveAt)
        val cards = shown(listOf(card), listOf(live))
        assertEquals(SportsEventStatus.POSTPONED, cards.single { it.id == card.id }.status)
        assertTrue(cards.any { it.isLive })
    }

    /** ESPN POSTPONED / CANCELED wins over a backend SCHEDULED, whatever the update times. */
    @Test fun espnCalledOff_winsOverBackendScheduled() {
        for ((state, status) in listOf(NativeMatchState.POSTPONED to SportsEventStatus.POSTPONED, NativeMatchState.CANCELED to SportsEventStatus.CANCELED)) {
            for (updated in listOf(now - hour, now + hour)) {
                val card = backend(start = kickoff, updatedAt = updated)
                val c = SportsStatusOverlay.overlay(listOf(card), listOf(feed(state = state, detail = state.name.lowercase()))).single()
                assertEquals("$state / updated $updated", status, c.status)
                assertEquals(listOf(nbc), c.channels)
            }
        }
        // also a stale card 5 h off
        val far = backend(start = kickoff + 5 * hour)
        assertEquals(SportsEventStatus.POSTPONED, SportsStatusOverlay.overlay(listOf(far), listOf(feed(state = NativeMatchState.POSTPONED, detail = "Postponed"))).single().status)
    }

    /** A TV-listings game never overrides ESPN's CANCELED: ESPN's status, no "TV listing" time shown as the start. */
    @Test fun listingGame_vsEspnCanceled_showsCanceled() {
        val listing = backend(start = kickoff - 30 * minute, source = SportsEvent.SOURCE_CATALOG, updatedAt = now + hour)
        assertTrue(listing.startIsListing)
        val c = SportsStatusOverlay.overlay(listOf(listing), listOf(feed(state = NativeMatchState.CANCELED, detail = "Canceled"))).single()
        assertEquals(SportsEventStatus.CANCELED, c.status)
        assertEquals(SportsEventPresentation.Status.Canceled, SportsEventPresentation.status(c))
        assertFalse(c.startIsListing)
        assertFalse(SportsEventPresentation.fromTvListings(c))
        assertEquals(kickoff, c.startTimeMs)
        assertNotNull(c.channels.singleOrNull())
    }

    // ---- fakes ----------------------------------------------------------------------------------------------------

    private class OneShotApi(val events: List<SportsEvent>) : SportsApi {
        private val leagues = listOf(SportsLeague("nfl", "NFL", "NFL", 1, "football", "team"))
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
