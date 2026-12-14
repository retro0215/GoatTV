package tv.own.owntv.features.sports.live

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offline fixtures only: no network, no provider requests. */
class SportsStatusOverlayTest {

    private val t0 = 1_796_500_000_000L // fixed clock
    private val kickoff = t0 + 30 * 60_000L

    private fun team(id: String, name: String, short: String, abbr: String, score: String? = null) =
        SportsTeam(id, name, short, abbr, logoUrl = null, score = score)

    private fun channel(id: String) = SportsChannelRef(id, "r$id", null, "ESPN $id", "USA | ESPN", null, "espn", 90, "network_exact")

    private fun event(
        id: String,
        league: String = "ncaaf",
        status: SportsEventStatus = SportsEventStatus.SCHEDULED,
        start: Long = kickoff,
        home: SportsTeam? = team("ncaaf.georgia", "Georgia Bulldogs", "Georgia", "UGA"),
        away: SportsTeam? = team("ncaaf.alabama", "Alabama Crimson Tide", "Alabama", "ALA"),
        updated: Long = t0 - 3 * 86_400_000L,
        channels: List<SportsChannelRef> = listOf(channel("1"), channel("2")),
        fight: SportsFight? = null,
    ) = SportsEvent(
        id = id, leagueId = league, title = "SEC Championship", away = away, home = home, startTimeMs = start,
        status = status, statusDetail = null, venueName = "Mercedes-Benz Stadium", priority = 90,
        broadcasts = listOf(SportsBroadcast("ABC", "TV", "NATIONAL", "abc")), updatedAtMs = updated,
        channels = channels, fight = fight,
    )

    private fun match(
        slug: String = "college-football",
        state: NativeMatchState = NativeMatchState.IN,
        start: Long = kickoff,
        home: NativeCompetitor = NativeCompetitor("Georgia Bulldogs", "Georgia", "UGA", "14"),
        away: NativeCompetitor = NativeCompetitor("Alabama Crimson Tide", "Alabama", "ALA", "10"),
        updated: Long = t0,
        detail: String? = "Q2 4:12",
    ) = NativeSportsMatch("401", slug, start, state, detail, home, away, updated)

    // ---- pure rules -------------------------------------------------------------------------

    @Test fun ncaafLiveOverlayKeepsIdChannelsAndBroadcasts() {
        val e = event("evt_sec000000000001")
        val out = SportsStatusOverlay.overlay(listOf(e), listOf(match())).single()
        assertEquals(SportsEventStatus.LIVE, out.status)
        assertEquals("14", out.home!!.score); assertEquals("10", out.away!!.score)
        assertEquals("Q2 4:12", out.statusDetail)
        assertEquals(e.id, out.id); assertEquals(e.channels, out.channels); assertEquals(e.broadcasts, out.broadcasts)
        assertEquals(e.priority, out.priority); assertEquals(t0, out.updatedAtMs)
        assertTrue(out.showsScores)
    }

    @Test fun watchSelectChannelAndMultiscreenActionsAreUnchanged() {
        val e = event("evt_sec000000000001")
        val out = SportsStatusOverlay.overlay(listOf(e), listOf(match())).single()
        assertEquals(
            SportsEventPresentation.detailActions(e.channels.size, channelsEnabled = true),
            SportsEventPresentation.detailActions(out.channels.size, channelsEnabled = true),
        )
        assertTrue(SportsEventAction.SELECT_CHANNEL in SportsEventPresentation.detailActions(out.channels.size, true))
        assertTrue(SportsEventAction.ADD_TO_MULTISCREEN in SportsEventPresentation.detailActions(out.channels.size, true))
    }

    @Test fun ncaabFinalOverlay() {
        val e = event(
            "evt_cbb000000000001", league = "ncaab",
            home = team("ncaab.baylor", "Baylor Bears", "Baylor", "BAY"), away = team("ncaab.memphis", "Memphis Tigers", "Memphis", "MEM"),
        )
        val m = match(
            slug = "mens-college-basketball", state = NativeMatchState.POST, detail = "Final/OT",
            home = NativeCompetitor("Baylor Bears", "Baylor", "BAY", "81"), away = NativeCompetitor("Memphis Tigers", "Memphis", "MEM", "77"),
        )
        val out = SportsStatusOverlay.overlay(listOf(e), listOf(m)).single()
        assertEquals(SportsEventStatus.FINAL, out.status); assertEquals("Final/OT", out.statusDetail)
    }

    @Test fun womensFeedNeverPairsWithMensLeague() {
        val e = event("evt_cbb000000000001", league = "ncaab",
            home = team("ncaab.baylor", "Baylor Bears", "Baylor", "BAY"), away = team("ncaab.memphis", "Memphis Tigers", "Memphis", "MEM"))
        val m = match(slug = "womens-college-basketball",
            home = NativeCompetitor("Baylor Bears", "Baylor", "BAY", "50"), away = NativeCompetitor("Memphis Tigers", "Memphis", "MEM", "40"))
        assertSame(e, SportsStatusOverlay.overlay(listOf(e), listOf(m)).single())
    }

    @Test fun abbreviationAloneIsNotEnough() {
        val e = event("evt_sec000000000001")
        val m = match(home = NativeCompetitor("Georgia State Panthers", "Georgia St", "UGA", "3"))
        assertEquals(SportsEventStatus.SCHEDULED, SportsStatusOverlay.overlay(listOf(e), listOf(m)).single().status)
    }

    /**
     * WAS: swapped home / away never paired. Owner 14 Dec 2026: with strict evidence (SAME identities, same ESPN day, within
     * 3 h, no other game of the two teams within 36 h) it pairs, and the card shows ESPN's sides with the right scores.
     * The refusals are pinned in [SportsReconciliationTasksTest].
     */
    @Test fun swappedHomeAndAwayPairsInEspnOrientation() {
        val e = event("evt_sec000000000001")
        val m = match(home = NativeCompetitor("Alabama Crimson Tide", "Alabama", "ALA", "1"), away = NativeCompetitor("Georgia Bulldogs", "Georgia", "UGA", "2"))
        val out = SportsStatusOverlay.overlay(listOf(e), listOf(m)).single()
        assertEquals(SportsEventStatus.LIVE, out.status)
        assertEquals("ncaaf.alabama", out.home!!.id); assertEquals("1", out.home!!.score)
        assertEquals("ncaaf.georgia", out.away!!.id); assertEquals("2", out.away!!.score)
    }

    @Test fun ambiguousPairingChangesNothing() {
        val a = event("evt_sec000000000001")
        val b = event("evt_sec000000000002", start = kickoff + 60 * 60_000L)
        val out = SportsStatusOverlay.overlay(listOf(a, b), listOf(match()))
        assertTrue(out.all { it.status == SportsEventStatus.SCHEDULED })
    }

    /**
     * Outside 3 h a feed game in the SAME state never pairs. WAS: no pairing outside 3 h at all. R5 (owner, 14 Dec 2026):
     * a live / final feed game pairs with a stale SCHEDULED card up to [SportsStatusOverlay.STALE_PAIR_MS] (12 h). Owner
     * 14 Dec 2026 (before kickoff): an unambiguous stale SCHEDULED card also pairs with a scheduled feed game and takes
     * ESPN's start (WAS: unchanged); with ESPN's time "TBD" it is still left alone.
     */
    @Test fun startTimeOutsideTolerance_pairsOnlyAsAStaleCard() {
        val e = event("evt_sec000000000001")
        val pre = match(start = kickoff + SportsStatusOverlay.START_TOLERANCE_MS + 1, state = NativeMatchState.PRE, detail = null)
        val moved = SportsStatusOverlay.overlay(listOf(e), listOf(pre), withSchedule = true).single()
        assertEquals(SportsEventStatus.SCHEDULED, moved.status)
        assertEquals(pre.startTimeMs, moved.startTimeMs)
        assertSame(e, SportsStatusOverlay.overlay(listOf(e), listOf(pre.copy(detail = "TBD")), withSchedule = true).single())
        val live = match(start = kickoff + SportsStatusOverlay.START_TOLERANCE_MS + 1)
        val out = SportsStatusOverlay.overlay(listOf(e), listOf(live)).single()
        assertEquals(SportsEventStatus.LIVE, out.status)
        assertEquals(live.startTimeMs, out.startTimeMs)
        val tooFar = match(start = kickoff + SportsStatusOverlay.STALE_PAIR_MS + 1)
        assertEquals(SportsEventStatus.SCHEDULED, SportsStatusOverlay.overlay(listOf(e), listOf(tooFar)).single().status)
    }

    /**
     * Same-state changes (score, clock) need newer feed data. WAS: any change needed newer data. Owner rule (14 Dec 2026):
     * ESPN wins for live / final status, so a forward state move applies whatever the update times.
     */
    @Test fun olderFeedDataNeverOverridesTheApi() {
        val liveApi = event("evt_sec000000000001", status = SportsEventStatus.LIVE, updated = t0).let {
            it.copy(home = it.home!!.copy(score = "21"), away = it.away!!.copy(score = "20"))
        }
        assertNull(SportsStatusOverlay.apply(liveApi, match(updated = t0)))
        assertNull(SportsStatusOverlay.apply(liveApi, match(updated = t0 - 1)))
        val scheduled = event("evt_sec000000000001", updated = t0)
        assertEquals(SportsEventStatus.LIVE, SportsStatusOverlay.apply(scheduled, match(updated = t0 - 60_000))!!.status)
        assertEquals(SportsEventStatus.FINAL, SportsStatusOverlay.apply(liveApi, match(state = NativeMatchState.POST, updated = t0 - 1))!!.status)
        assertEquals(t0, SportsStatusOverlay.apply(scheduled, match(updated = t0 - 60_000))!!.updatedAtMs) // never goes back
    }

    @Test fun neverMovesBackwardOrOverridesApiFinal() {
        assertNull(SportsStatusOverlay.apply(event("evt_1aaaaaaaaaaa", status = SportsEventStatus.LIVE), match(state = NativeMatchState.PRE)))
        assertNull(SportsStatusOverlay.apply(event("evt_1aaaaaaaaaaa", status = SportsEventStatus.FINAL), match(state = NativeMatchState.POST)))
        assertNull(SportsStatusOverlay.apply(event("evt_1aaaaaaaaaaa", status = SportsEventStatus.LIVE), match(state = NativeMatchState.CANCELED)))
    }

    @Test fun preStateKeepsScoresHidden() {
        val out = SportsStatusOverlay.apply(event("evt_1aaaaaaaaaaa"), match(state = NativeMatchState.PRE, detail = "7:00 PM"))
        assertNull(out) // nothing to change: still scheduled, scores stay null
    }

    @Test fun malformedScoresAreDropped() {
        val m = match(home = NativeCompetitor("Georgia Bulldogs", "Georgia", "UGA", "<b>14</b>"))
        val out = SportsStatusOverlay.overlay(listOf(event("evt_sec000000000001")), listOf(m)).single()
        assertNull(out.home!!.score); assertEquals("10", out.away!!.score)
    }

    @Test fun unmappedLeaguesAndFightCardsAreExcluded() {
        // WAS soccerAndFightCardsAreExcluded with "epl" / "eng.1": soccer is on the device feed since 14 Dec 2026 (ESPN parity)
        val soccer = event("evt_soc000000000001", league = "ncaaw")
        val fight = event("evt_ufc000000000001", league = "ufc", fight = SportsFight(emptyList()))
        val out = SportsStatusOverlay.overlay(listOf(soccer, fight), listOf(match(slug = "womens-college-basketball"), match()))
        assertSame(soccer, out[0]); assertSame(fight, out[1])
    }

    // ---- SportsApi decorator + store ---------------------------------------------------------

    private class FakeApi(var events: List<SportsEvent>) : SportsApi {
        var since: List<SportsEvent> = emptyList()
        var homeCalls = 0
        val leagues = listOf(SportsLeague("ncaaf", "NCAAF", "NCAAF", 1, "football", "team"))
        override suspend fun home(): SportsApiResult<SportsHomePayload> {
            homeCalls++
            return SportsApiResult.Success(SportsHomePayload(0, "c0", leagues, events.map { it.id }, events))
        }
        override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> =
            SportsApiResult.Success(SportsEventsPayload("c1", since))
        override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> =
            SportsApiResult.Success(SportsEventsPayload("c0", emptyList()))
    }

    private class FakeFeed(var result: List<NativeSportsMatch> = emptyList()) : SportsStatusFeed {
        var fail = false
        var hang = false
        var calls = 0
        override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long): List<NativeSportsMatch> {
            calls++
            if (hang) delay(60_000)
            if (fail) error("feed down")
            return result
        }
    }

    @Test fun disabledIsTheExistingPathAndNeverCallsTheFeed() = runBlocking {
        val api = FakeApi(listOf(event("evt_sec000000000001")))
        val feed = FakeFeed(listOf(match()))
        // Discovery off explicitly: this is the overlay-disabled path (customer default is off anyway; GoatTV Test
        // turns hybrid on by design, which would legitimately read the feed for discovery).
        val wrapped = api.withStatusOverlay(feed, enabled = { false }, clock = { t0 }, discover = { false })
        val home = (wrapped.home() as SportsApiResult.Success).value
        assertEquals(api.events, home.events)
        assertEquals(0, feed.calls)
        if (tv.own.owntv.BuildConfig.BUILD_TYPE == "tutorialTest") {
            // GoatTV Test: built in, but only under a backend grant (remote kill switch)
            SportsDeviceFeedRemote.reset()
            assertFalse(SportsNativeOverlayFeature.ENABLED)
            SportsDeviceFeedRemote.update(SportsDeviceFeedGrant(120_000))
            try { assertTrue(SportsNativeOverlayFeature.ENABLED) } finally { SportsDeviceFeedRemote.reset() }
        } else assertFalse(SportsNativeOverlayFeature.ENABLED) // shipped default
    }

    @Test fun feedFailureOrTimeoutReturnsTheApiResultUntouched() = runBlocking {
        val api = FakeApi(listOf(event("evt_sec000000000001")))
        val failing = FakeFeed(listOf(match())).apply { fail = true }
        assertEquals(api.events, (api.withStatusOverlay(failing, { true }, { t0 }).home() as SportsApiResult.Success).value.events)
        val hanging = FakeFeed(listOf(match())).apply { hang = true }
        assertEquals(api.events, (api.withStatusOverlay(hanging, { true }, { t0 }, feedTimeoutMs = 50).home() as SportsApiResult.Success).value.events)
    }

    @Test fun storeShowsLiveStatusThroughDeltasAndKeepsChannels() = runBlocking {
        val e = event("evt_sec000000000001")
        val api = FakeApi(listOf(e))
        val feed = FakeFeed() // nothing yet
        var now = t0
        val store = SportsLiveStore(api.withStatusOverlay(feed, { true }, { now }), clock = { now })
        store.refresh()
        assertEquals(SportsEventStatus.SCHEDULED, slateEvent(store, e.id).status)

        feed.result = listOf(match(updated = t0 + 60_000))
        now = t0 + 2 * 60_000 // delta (no home reload); the API delta itself is empty
        store.refresh()
        val live = slateEvent(store, e.id)
        assertEquals(SportsEventStatus.LIVE, live.status)
        assertEquals(e.channels, live.channels)
        assertEquals(1, api.homeCalls)
    }

    @Test fun runtimeKillSwitchRevertsOnTheNextRefresh() = runBlocking {
        val e = event("evt_sec000000000001")
        val api = FakeApi(listOf(e))
        var on = true
        var now = t0
        val store = SportsLiveStore(api.withStatusOverlay(FakeFeed(listOf(match())), { on }, { now }), clock = { now })
        store.refresh()
        assertEquals(SportsEventStatus.LIVE, slateEvent(store, e.id).status)

        on = false
        now = t0 + 2 * 60_000
        store.refresh() // decorator answers Rejected → store reloads /home without overlay
        assertEquals(SportsEventStatus.SCHEDULED, slateEvent(store, e.id).status)
        assertEquals(2, api.homeCalls)
    }

    @Test fun switchingOnAfterAnOffHomeActivatesWithoutRestartOffOnOffOn() = runBlocking {
        // Seen live 6 Dec 2026: /home loaded while the remote grant was off, grant arrived later, nothing happened
        // until the app was restarted. Now the next refresh reloads /home and the layer starts.
        val e = event("evt_sec000000000001")
        val api = FakeApi(listOf(e))
        val feed = FakeFeed(listOf(match()))
        var on = false
        var now = t0
        val store = SportsLiveStore(api.withStatusOverlay(feed, { on }, { now }), clock = { now })
        store.refresh()
        assertEquals(SportsEventStatus.SCHEDULED, slateEvent(store, e.id).status)
        assertEquals(0, feed.calls)

        on = true // grant arrives
        now += 2 * 60_000
        store.refresh() // delta sees ON after an OFF /home → Rejected → the store reloads /home with the layer on
        assertEquals(SportsEventStatus.LIVE, slateEvent(store, e.id).status)
        assertEquals(2, api.homeCalls)
        val callsAfterOn = feed.calls
        assertTrue(callsAfterOn >= 1)

        now += 60_000
        store.refresh() // already on: a plain delta, no further reload, one feed read for this one refresh at most
        assertEquals(2, api.homeCalls)
        assertTrue(feed.calls - callsAfterOn <= 1)
        assertEquals(SportsEventStatus.LIVE, slateEvent(store, e.id).status)

        on = false // remote disable: rolled back in the same refresh, as before
        now += 60_000
        store.refresh()
        assertEquals(SportsEventStatus.SCHEDULED, slateEvent(store, e.id).status)
        assertEquals(3, api.homeCalls)
        val callsWhileOff = feed.calls
        now += 60_000
        store.refresh()
        assertEquals(callsWhileOff, feed.calls) // off: the feed is never read

        on = true // and on again
        now += 60_000
        store.refresh()
        assertEquals(SportsEventStatus.LIVE, slateEvent(store, e.id).status)
        assertEquals(4, api.homeCalls)
    }

    @Test fun apiUpdateNewerThanFeedWins() = runBlocking {
        val e = event("evt_sec000000000001")
        val api = FakeApi(listOf(e))
        var now = t0
        val store = SportsLiveStore(api.withStatusOverlay(FakeFeed(listOf(match(updated = t0))), { true }, { now }), clock = { now })
        store.refresh()
        // Backend recovers and sends its own FINAL, newer than the feed.
        api.since = listOf(e.copy(status = SportsEventStatus.FINAL, updatedAtMs = t0 + 5 * 60_000,
            home = e.home!!.copy(score = "28"), away = e.away!!.copy(score = "21")))
        now = t0 + 2 * 60_000
        store.refresh()
        val out = slateEvent(store, e.id)
        assertEquals(SportsEventStatus.FINAL, out.status); assertEquals("28", out.home!!.score)
    }

    private fun slateEvent(store: SportsLiveStore, id: String): SportsEvent =
        (store.state.value as SportsLiveState.Content).slate.eventsById.getValue(id)

    // ---- which ESPN game each event is (device Game Center) ------------------------------------------------

    @Test fun pairedAndDiscoveredEventsReportTheirEspnGame() = runBlocking {
        val api = FakeApi(listOf(event("evt_sec000000000001")))
        val other = match(
            home = NativeCompetitor("Texas Longhorns", "Texas", "TEX", null), away = NativeCompetitor("Ohio State Buckeyes", "Ohio State", "OSU", null),
        ).copy(providerEventId = "402")
        val refs = HashMap<String, NativeSportsMatch>()
        val wrapped = api.withStatusOverlay(FakeFeed(listOf(match(), other)), { true }, { t0 }, discover = { true }, onRef = { id, m -> refs[id] = m })
        val home = (wrapped.home() as SportsApiResult.Success).value
        assertEquals("401", refs["evt_sec000000000001"]?.providerEventId) // the paired backend event
        val discovered = home.events.single { SportsHybridDiscovery.isDeviceEventId(it.id) }
        assertEquals("402", refs[discovered.id]?.providerEventId) // the device-discovered game
        assertEquals(2, refs.size)
    }

    @Test fun normKeepsLowercaseLettersAndDigitsOnly() {
        assertEquals("texasamaggies", SportsStatusOverlay.norm("Texas A&M Aggies"))
        assertEquals("stjohnsredstorm", SportsStatusOverlay.norm("St. John's Red Storm"))
        assertEquals("49ers", SportsStatusOverlay.norm(" 49ers "))
        assertEquals("sanjosstate", SportsStatusOverlay.norm("San José State")) // accents dropped, as before
        assertEquals("", SportsStatusOverlay.norm(null))
        assertEquals("", SportsStatusOverlay.norm("--"))
    }

    @Test fun pairingAFullSlateIsFastAndOffTheMainThread() {
        // Device ANRs 6 Dec 2026: pairing ran on the main thread and compiled a regex per name comparison.
        val events = (0 until 400).map { i ->
            event("evt_$i", home = team("ncaab.h$i", "Home Team $i", "Home $i", "H$i"), away = team("ncaab.a$i", "Away Team $i", "Away $i", "A$i"), league = "ncaab")
        }
        val matches = (0 until 400).map { i ->
            match(slug = "mens-college-basketball", home = NativeCompetitor("Home Team $i", "Home $i", "H$i", "1"), away = NativeCompetitor("Away Team $i", "Away $i", "A$i", "2"))
        }
        val t = System.nanoTime()
        val pairs = SportsStatusOverlay.pair(events, matches)
        val ms = (System.nanoTime() - t) / 1_000_000
        assertEquals(400, pairs.size)
        assertTrue("pairing took $ms ms", ms < 1_500)
        val src = java.io.File("src/main/java/tv/own/owntv/features/sports/live/SportsStatusOverlay.kt")
            .let { if (it.exists()) it else java.io.File("app/" + it.path) }.readText()
        assertTrue(src.contains("withContext(Dispatchers.Default) {\n            val p = SportsStatusOverlay.pair(events, matches, slate = apiEvents.values.toList())"))
        assertTrue(src.contains("withContext(Dispatchers.Default) { SportsHybridDiscovery.discover("))
        assertFalse(src.contains("Regex(\"[^a-z0-9]\")"))
    }
}
