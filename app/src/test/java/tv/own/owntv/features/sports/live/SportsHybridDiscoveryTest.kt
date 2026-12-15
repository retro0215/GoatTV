package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hybrid mode (device discovery + backend channels). Offline fixtures only: no network, no provider requests. */
class SportsHybridDiscoveryTest {

    private val t0 = 1_796_500_000_000L // fixed clock
    private val kickoff = t0 + 30 * 60_000L
    private val hour = 3_600_000L
    private val day = 24 * hour

    private fun team(id: String?, name: String, short: String?, abbr: String?, score: String? = null) =
        SportsTeam(id, name, short, abbr, logoUrl = null, score = score)

    private fun channel(id: String) = SportsChannelRef(id, "r$id", null, "ESPN $id", "USA | ESPN", null, "espn", 90, "network_exact")

    private val georgia = team("ncaaf.georgia", "Georgia Bulldogs", "Georgia", "UGA")
    private val alabama = team("ncaaf.alabama", "Alabama Crimson Tide", "Alabama", "ALA")

    private fun backendEvent(
        id: String = "evt_sec000000000001",
        league: String = "ncaaf",
        home: SportsTeam = georgia,
        away: SportsTeam = alabama,
        start: Long = kickoff,
        status: SportsEventStatus = SportsEventStatus.SCHEDULED,
        updated: Long = t0 - 3 * day,
        channels: List<SportsChannelRef> = listOf(channel("1"), channel("2")),
    ) = SportsEvent(
        id = id, leagueId = league, title = null, away = away, home = home, startTimeMs = start, status = status,
        statusDetail = null, venueName = "Stadium", priority = 90,
        broadcasts = listOf(SportsBroadcast("ABC", "TV", "NATIONAL", "abc")), updatedAtMs = updated, channels = channels,
    )

    private fun comp(name: String, short: String?, abbr: String?, score: String? = null) = NativeCompetitor(name, short, abbr, score)
    private val uga = comp("Georgia Bulldogs", "Georgia", "UGA", "14")
    private val ala = comp("Alabama Crimson Tide", "Alabama", "ALA", "10")
    private val texas = comp("Texas Longhorns", "Texas", "TEX", "21")
    private val okla = comp("Oklahoma Sooners", "Oklahoma", "OU", "17")

    private fun match(
        id: String = "401",
        slug: String = "college-football",
        state: NativeMatchState = NativeMatchState.PRE,
        start: Long = kickoff,
        home: NativeCompetitor = texas,
        away: NativeCompetitor = okla,
        updated: Long = t0,
        detail: String? = null,
    ) = NativeSportsMatch(id, slug, start, state, detail, home, away, updated)

    private val homeWindow = mapOf("ncaaf" to (t0 - SportsSlateLogic.HOME_PAST_MS)..(t0 + SportsSlateLogic.HOME_FUTURE_MS))

    // ---- pure rules -------------------------------------------------------------------------

    @Test fun unknownGameBecomesADeviceEventWithoutChannelLinks() {
        val known = match(id = "1", home = uga, away = ala, state = NativeMatchState.IN)
        val unknown = match(id = "2", state = NativeMatchState.IN, detail = "Q3 4:12")
        val found = SportsHybridDiscovery.discover(listOf(backendEvent()), listOf(known, unknown), homeWindow)
        val e = found.single().event
        assertTrue(SportsHybridDiscovery.isDeviceEventId(e.id))
        assertEquals("ncaaf", e.leagueId)
        assertEquals(SportsEventStatus.LIVE, e.status); assertEquals("Q3 4:12", e.statusDetail)
        assertEquals("21", e.home!!.score); assertEquals("17", e.away!!.score)
        assertTrue(e.channels.isEmpty()); assertTrue(e.broadcasts.isEmpty()); assertEquals(0, e.priority)
        assertNull(e.home!!.id); assertNull(e.home!!.logoUrl)
        // No channel can be wrong: Close only, whatever the brand's channel setting.
        assertEquals(listOf(SportsEventAction.CLOSE), SportsEventPresentation.detailActions(e, channelsEnabled = true))
        assertEquals(listOf(SportsEventAction.CLOSE), SportsEventPresentation.detailActions(e, channelsEnabled = false))
    }

    @Test fun deviceIdIsStableAcrossRefreshesAndScheduleChanges() {
        val a = SportsHybridDiscovery.deviceEventId(match())
        assertEquals(a, SportsHybridDiscovery.deviceEventId(match(start = kickoff + 2 * hour, state = NativeMatchState.IN)))
        assertNotEquals(a, SportsHybridDiscovery.deviceEventId(match(id = "402")))
        assertNotEquals(a, SportsHybridDiscovery.deviceEventId(match(slug = "nfl")))
        assertFalse(GameCenterApi.EVENT_ID.matches(a)) // never mistaken for a backend id
    }

    @Test fun neverDuplicatesAGameTheBackendHas() {
        val backend = listOf(backendEvent())
        val cases = listOf(
            match(home = uga, away = ala),                                    // same game
            match(home = ala, away = uga),                                    // home/away swapped (neutral site)
            match(home = uga, away = ala, start = kickoff + 3 * hour),        // moved by 3 h (the pairing tolerance)
            match(home = comp("UGA Dawgs", null, "UGA"), away = comp("Bama", null, "ALA")), // abbreviations only
        )
        for (m in cases) assertTrue(m.toString(), SportsHybridDiscovery.discover(backend, listOf(m), homeWindow).isEmpty())
        // WAS: an upcoming game moved by 6 h was suppressed (12 h dedupe), then (R4) shown beside the stale card. Owner
        // 14 Dec 2026 (before kickoff): the unambiguous stale card pairs and takes ESPN's start, so no device copy...
        assertTrue(SportsHybridDiscovery.discover(backend, listOf(match(home = uga, away = ala, start = kickoff + 6 * hour)), homeWindow).isEmpty())
        // ...while with ESPN's time "TBD" (nothing to correct to) the real game is still shown beside the stale card.
        assertEquals(1, SportsHybridDiscovery.discover(backend, listOf(match(home = uga, away = ala, start = kickoff + 6 * hour).copy(detail = "TBD")), homeWindow).size)
        // ...and once that game is live, the stale card pairs with it (R5): no device copy.
        assertTrue(SportsHybridDiscovery.discover(backend, listOf(match(home = uga, away = ala, start = kickoff + 6 * hour, state = NativeMatchState.IN)), homeWindow).isEmpty())
        // A different game between the same teams (13 h apart) is not suppressed.
        assertEquals(1, SportsHybridDiscovery.discover(backend, listOf(match(home = uga, away = ala, start = kickoff + 13 * hour)), homeWindow).size)
    }

    @Test fun onlyInsideLoadedWindowsOfEnabledLeagues() {
        fun d(m: NativeSportsMatch) = SportsHybridDiscovery.discover(emptyList(), listOf(m), homeWindow)
        assertTrue(d(match(start = t0 + 3 * day)).isEmpty())                 // backend window not loaded there
        assertTrue(d(match(slug = "mens-college-basketball")).isEmpty())      // league has no window (not enabled)
        assertTrue(d(match(slug = "womens-college-basketball")).isEmpty())    // unmapped league
        assertTrue(d(match(state = NativeMatchState.CANCELED)).isEmpty())
        assertTrue(d(match(id = " ")).isEmpty())
        assertTrue(d(match(home = comp("  ", null, null))).isEmpty())
        assertEquals(1, d(match()).size)
    }

    @Test fun feedDuplicatesCollapseToOneGame() {
        val found = SportsHybridDiscovery.discover(emptyList(), listOf(match(id = "9"), match(id = "5", start = kickoff + hour)), homeWindow)
        assertEquals(1, found.size)
    }

    @Test fun upcomingGameShowsNoScoresOrPlaceholders() {
        val e = SportsHybridDiscovery.discover(emptyList(), listOf(match(detail = "7:00 PM", home = texas, away = okla)), homeWindow).single().event
        assertEquals(SportsEventStatus.SCHEDULED, e.status)
        assertNull(e.home!!.score); assertNull(e.away!!.score); assertNull(e.statusDetail)
        assertFalse(e.showsScores)
    }

    @Test fun malformedFeedValuesAreSanitized() {
        val long = "X".repeat(200)
        val m = match(state = NativeMatchState.IN, home = comp(long, long, long, "<b>9</b>"), detail = long)
        val e = SportsHybridDiscovery.discover(emptyList(), listOf(m), homeWindow).single().event
        assertEquals(64, e.home!!.name.length); assertNull(e.home!!.score); assertEquals(32, e.statusDetail!!.length)
    }

    @Test fun hybridMovesABackendStartTimeKeepingIdAndChannels() {
        val e = backendEvent()
        val moved = match(home = uga, away = ala, start = kickoff + 90 * 60_000L)
        val out = SportsStatusOverlay.apply(e, moved, withSchedule = true)!!
        assertEquals(kickoff + 90 * 60_000L, out.startTimeMs)
        assertEquals(e.id, out.id); assertEquals(e.channels, out.channels); assertEquals(SportsEventStatus.SCHEDULED, out.status)
        assertNull(SportsStatusOverlay.apply(e, moved)) // status-only overlay never moves times
        // WAS: a started game kept its listed start. Owner rule (14 Dec 2026): ESPN's official start wins once the feed
        // moves the game forward (R5), in both modes.
        val live = SportsStatusOverlay.apply(e, moved.copy(state = NativeMatchState.IN), withSchedule = true)!!
        assertEquals(kickoff + 90 * 60_000L, live.startTimeMs)
        assertEquals(kickoff + 90 * 60_000L, SportsStatusOverlay.apply(e, moved.copy(state = NativeMatchState.IN))!!.startTimeMs)
        // A live card that is already live keeps its start (no forward move).
        val liveCard = e.copy(status = SportsEventStatus.LIVE)
        assertEquals(kickoff, SportsStatusOverlay.apply(liveCard, moved.copy(state = NativeMatchState.IN, detail = "Q2"), withSchedule = true)!!.startTimeMs)
    }

    @Test fun backendLinksAreValidatedOnTheDevice() {
        val candidate = SportsHybridDiscovery.discover(emptyList(), listOf(match()), homeWindow).single().event
        val good = backendEvent(id = "evt_0123456789abcdef0123",
            home = team("ncaaf.texas", "Texas Longhorns", "Texas", "TEX"), away = team("ncaaf.oklahoma", "Oklahoma Sooners", "Oklahoma", "OU"))
        assertTrue(SportsHybridDiscovery.acceptsLink(candidate, good))
        assertFalse(SportsHybridDiscovery.acceptsLink(candidate, good.copy(id = "dev_0123456789abcdef0123")))
        assertFalse(SportsHybridDiscovery.acceptsLink(candidate, good.copy(id = "https://x")))
        assertFalse(SportsHybridDiscovery.acceptsLink(candidate, good.copy(leagueId = "nfl")))
        assertFalse(SportsHybridDiscovery.acceptsLink(candidate, good.copy(home = georgia)))
        assertFalse(SportsHybridDiscovery.acceptsLink(candidate, good.copy(startTimeMs = kickoff + 2 * day)))
    }

    @Test fun gameCenterIsNeverRequestedForADeviceEvent() = runBlocking {
        val id = SportsHybridDiscovery.deviceEventId(match())
        val source = GameCenterApiSource { error("no Game Center request may be made for $it") }
        val r = source.fetch(id) as GameCenterFetch.Loaded
        assertEquals(GameCenterAvailability.UNAVAILABLE, r.detail.availability)
    }

    // ---- decorator + store -------------------------------------------------------------------

    private class FakeApi(var events: List<SportsEvent>) : SportsApi {
        var since: List<SportsEvent> = emptyList()
        var sportEvents: List<SportsEvent> = emptyList()
        var sportFails = false
        var homeFails = false
        var homeCalls = 0
        val leagues = listOf(
            SportsLeague("ncaaf", "NCAAF", "NCAAF", 1, "football", "team"),
            SportsLeague("ncaab", "NCAAB", "NCAAB", 2, "basketball", "team"),
        )
        override suspend fun home(): SportsApiResult<SportsHomePayload> {
            homeCalls++
            if (homeFails) return SportsApiResult.Unavailable(SportsApiResult.Reason.SERVER)
            return SportsApiResult.Success(SportsHomePayload(0, "c0", leagues, events.map { it.id }, events))
        }
        override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> =
            SportsApiResult.Success(SportsEventsPayload("c1", since))
        override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> =
            if (sportFails) SportsApiResult.Unavailable(SportsApiResult.Reason.SERVER)
            else SportsApiResult.Success(SportsEventsPayload("c0", sportEvents.filter { e -> leagues.any { it.id == e.leagueId && it.sport == sport } }))
    }

    private class FakeFeed(var result: List<NativeSportsMatch>) : SportsStatusFeed {
        var fail = false
        var calls = 0
        override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long): List<NativeSportsMatch> {
            calls++
            if (fail) error("feed down")
            return result.filter { NativeLeagueMap.goatLeagueId(it.leagueSlug) in leagueIds && it.startTimeMs in fromMs..toMs }
        }
    }

    private class FakeLinker(var answer: (List<SportsEvent>) -> Map<String, SportsLinkAnswer>) : SportsDiscoveryLinker {
        var calls = 0
        override suspend fun link(candidates: List<SportsLinkCandidate>): Map<String, SportsLinkAnswer> {
            calls++
            return answer(candidates.map { it.event })
        }
    }

    private fun events(store: SportsLiveStore): Collection<SportsEvent> =
        (store.state.value as SportsLiveState.Content).slate.eventsById.values

    private fun deviceEvents(store: SportsLiveStore) = events(store).filter { SportsHybridDiscovery.isDeviceEventId(it.id) }

    private fun texasGames(store: SportsLiveStore) = events(store).filter { it.home?.name == "Texas Longhorns" }

    @Test fun hybridIsOffByDefaultEvenWithTheOverlayOn() = runBlocking {
        if (tv.own.owntv.BuildConfig.BUILD_TYPE == "tutorialTest") {
            // GoatTV Test builds hybrid in (gradle definitions are checked in SportsFeedWiringTest), but with live
            // networking built in it runs only under a backend grant (remote kill switch): none here -> off.
            SportsDeviceFeedRemote.reset()
            assertFalse(SportsHybridFeature.ENABLED)
            SportsDeviceFeedRemote.update(SportsDeviceFeedGrant(120_000))
            try { assertTrue(SportsHybridFeature.ENABLED) } finally { SportsDeviceFeedRemote.reset() }
            return@runBlocking
        }
        val api = FakeApi(listOf(backendEvent()))
        val feed = FakeFeed(listOf(match()))
        val home = (api.withStatusOverlay(feed, { true }, { t0 }).home() as SportsApiResult.Success).value
        assertEquals(api.events, home.events)
        assertFalse(SportsHybridFeature.ENABLED) // shipped default
    }

    @Test fun storeShowsADiscoveredGameAndKeepsItCurrentUnderOneId() = runBlocking {
        val api = FakeApi(listOf(backendEvent()))
        val feed = FakeFeed(listOf(match()))
        var now = t0
        val store = SportsLiveStore(api.withStatusOverlay(feed, { true }, { now }, discover = { true }), clock = { now })
        store.refresh()
        val discovered = deviceEvents(store).single()
        assertEquals(SportsEventStatus.SCHEDULED, discovered.status)
        assertEquals(2, events(store).size)
        assertEquals(1, feed.calls) // /home + the extended football fetch share one feed request

        // Schedule change, then live score: same id, no duplicate, no /home reload.
        feed.result = listOf(match(start = kickoff + hour, updated = t0 + 60_000))
        now = t0 + 2 * 60_000
        store.refresh()
        assertEquals(kickoff + hour, deviceEvents(store).single().startTimeMs)
        feed.result = listOf(match(start = kickoff + hour, state = NativeMatchState.IN, detail = "Q1 9:00", updated = t0 + 3 * 60_000))
        now = t0 + 4 * 60_000
        store.refresh()
        val live = deviceEvents(store).single()
        assertEquals(discovered.id, live.id)
        assertEquals(SportsEventStatus.LIVE, live.status); assertEquals("21", live.home!!.score)
        assertEquals(1, api.homeCalls)
    }

    @Test fun whenTheBackendAddsTheGameTheDeviceCopyIsReplacedNotDuplicated() = runBlocking {
        val api = FakeApi(listOf(backendEvent()))
        var now = t0
        val store = SportsLiveStore(api.withStatusOverlay(FakeFeed(listOf(match())), { true }, { now }, discover = { true }), clock = { now })
        store.refresh()
        assertEquals(1, deviceEvents(store).size)

        val backendTexas = backendEvent(id = "evt_tex000000000001",
            home = team("ncaaf.texas", "Texas Longhorns", "Texas", "TEX"), away = team("ncaaf.oklahoma", "Oklahoma Sooners", "Oklahoma", "OU"),
            channels = listOf(channel("7")))
        api.since = listOf(backendTexas)
        api.events = api.events + backendTexas
        now = t0 + 2 * 60_000
        store.refresh()
        val games = texasGames(store)
        assertEquals(1, games.size)
        assertEquals("evt_tex000000000001", games.single().id)
        assertEquals(listOf(channel("7")), games.single().channels)
        assertTrue(deviceEvents(store).isEmpty())
        assertEquals(2, api.homeCalls) // removal rides the existing Rejected → /home reload
    }

    @Test fun aGameThatLeavesTheFeedIsRemoved() = runBlocking {
        val api = FakeApi(listOf(backendEvent()))
        val feed = FakeFeed(listOf(match()))
        var now = t0
        val store = SportsLiveStore(api.withStatusOverlay(feed, { true }, { now }, discover = { true }), clock = { now })
        store.refresh()
        feed.result = emptyList()
        now = t0 + 2 * 60_000
        store.refresh()
        assertTrue(deviceEvents(store).isEmpty())
        assertEquals(1, events(store).size)
    }

    @Test fun hybridKillSwitchDropsDiscoveredGamesAndKeepsTheOverlay() = runBlocking {
        val api = FakeApi(listOf(backendEvent()))
        val feed = FakeFeed(listOf(match(), match(id = "1", home = uga, away = ala, state = NativeMatchState.IN)))
        var hybrid = true
        var now = t0
        val store = SportsLiveStore(api.withStatusOverlay(feed, { true }, { now }, discover = { hybrid }), clock = { now })
        store.refresh()
        assertEquals(1, deviceEvents(store).size)

        hybrid = false
        now = t0 + 2 * 60_000
        store.refresh()
        assertTrue(deviceEvents(store).isEmpty())
        val backend = events(store).single()
        assertEquals(SportsEventStatus.LIVE, backend.status) // status overlay stays on
        assertEquals(backendEvent().channels, backend.channels)
        assertEquals(2, api.homeCalls)
    }

    @Test fun rollbackIsRetriedUntilTheHomeReloadSucceeds() = runBlocking {
        val api = FakeApi(listOf(backendEvent()))
        var hybrid = true
        var now = t0
        val store = SportsLiveStore(api.withStatusOverlay(FakeFeed(listOf(match())), { true }, { now }, discover = { hybrid }), clock = { now })
        store.refresh()
        hybrid = false
        api.homeFails = true
        now = t0 + 2 * 60_000
        store.refresh() // Rejected → /home fails → last-known-good kept (stale)
        assertEquals(1, deviceEvents(store).size)
        api.homeFails = false
        now = t0 + 4 * 60_000
        store.refresh() // rollback still owed → Rejected again → /home succeeds
        assertTrue(deviceEvents(store).isEmpty())
        assertEquals(api.events, events(store).toList())
    }

    @Test fun overlayKillSwitchRollsEverythingBack() = runBlocking {
        val api = FakeApi(listOf(backendEvent()))
        var on = true
        var now = t0
        val store = SportsLiveStore(api.withStatusOverlay(FakeFeed(listOf(match())), { on }, { now }, discover = { true }), clock = { now })
        store.refresh()
        on = false
        now = t0 + 2 * 60_000
        store.refresh()
        assertEquals(api.events, events(store).toList())
    }

    @Test fun feedOutageKeepsLastGoodBrieflyThenFallsBackToTheBackend() = runBlocking {
        val api = FakeApi(listOf(backendEvent()))
        val feed = FakeFeed(listOf(match()))
        var now = t0
        val store = SportsLiveStore(api.withStatusOverlay(feed, { true }, { now }, discover = { true }), clock = { now })
        store.refresh()
        feed.fail = true
        now = t0 + 2 * 60_000
        store.refresh()
        assertEquals(1, deviceEvents(store).size) // last good answer, still within FEED_MAX_STALE_MS
        now = t0 + SportsLiveStore.HOME_RELOAD_MS + 60_000
        store.refresh() // /home reload with the feed still down and its last answer too old
        assertTrue(deviceEvents(store).isEmpty())
        assertEquals(api.events, events(store).toList())
        assertFalse((store.state.value as SportsLiveState.Content).stale)
    }

    @Test fun backendLinkGivesADiscoveredGameItsIdChannelsAndGameCenter() = runBlocking {
        val linkedEvent = backendEvent(id = "evt_0123456789abcdef0123",
            home = team("ncaaf.texas", "Texas Longhorns", "Texas", "TEX"), away = team("ncaaf.oklahoma", "Oklahoma Sooners", "Oklahoma", "OU"),
            channels = listOf(channel("7"), channel("8")))
        val linker = FakeLinker { c -> mapOf(c.single().id to SportsLinkAnswer.Stored(linkedEvent)) }
        val api = FakeApi(listOf(backendEvent()))
        var now = t0
        val feed = FakeFeed(listOf(match(state = NativeMatchState.IN, detail = "Q1 9:00")))
        val store = SportsLiveStore(api.withStatusOverlay(feed, { true }, { now }, discover = { true }, linker = linker), clock = { now })
        store.refresh()
        val game = texasGames(store).single()
        assertEquals(linkedEvent.id, game.id)
        assertTrue(GameCenterApi.EVENT_ID.matches(game.id))
        assertEquals(SportsEventStatus.LIVE, game.status) // device live state laid over the backend event
        assertEquals(linkedEvent.channels, game.channels)
        assertTrue(SportsEventAction.WATCH in SportsEventPresentation.detailActions(game, channelsEnabled = true))
        assertTrue(SportsEventAction.SELECT_CHANNEL in SportsEventPresentation.detailActions(game, channelsEnabled = true))
        assertEquals(listOf(SportsEventAction.CLOSE), SportsEventPresentation.detailActions(game, channelsEnabled = false))

        now = t0 + 2 * 60_000
        store.refresh()
        assertEquals(1, linker.calls) // cached link, no repeat lookup
        assertEquals(linkedEvent.id, texasGames(store).single().id)
    }

    @Test fun afterARestartCachedGamesShowAtOnceAndAreLinkedWithTheirFreshAnswer() = runBlocking {
        // 4.6.5: games read back from the persistent cache are discovered (cache v2 keeps broadcasts) and shown without
        // waiting on backend lookups; the channel link follows once ESPN answers again.
        val linkedEvent = backendEvent(id = "evt_0123456789abcdef0123",
            home = team("ncaaf.texas", "Texas Longhorns", "Texas", "TEX"), away = team("ncaaf.oklahoma", "Oklahoma Sooners", "Oklahoma", "OU"),
            channels = listOf(channel("7")))
        val linker = FakeLinker { c -> mapOf(c.single().id to SportsLinkAnswer.Stored(linkedEvent)) }
        val api = FakeApi(listOf(backendEvent()))
        var now = t0
        val cached = match(state = NativeMatchState.IN, detail = "Q1 9:00").copy(cachedAtMs = t0 - 60_000)
        val feed = FakeFeed(listOf(cached))
        val store = SportsLiveStore(api.withStatusOverlay(feed, { true }, { now }, discover = { true }, linker = linker), clock = { now })
        store.refresh()
        val shown = texasGames(store).single()
        assertTrue(SportsHybridDiscovery.isDeviceEventId(shown.id)) // shown from the cache at once...
        assertEquals(t0 - 60_000, shown.scoreAsOfMs) // ...its live score marked "As of"
        assertEquals(0, linker.calls) // ...without a backend lookup in the way

        feed.result = listOf(cached.copy(cachedAtMs = null, updatedAtMs = t0 + 60_000)) // ESPN answered again
        now = t0 + 2 * 60_000
        store.refresh()
        assertEquals(1, linker.calls)
        assertEquals(linkedEvent.id, texasGames(store).single().id)
        assertEquals(null, texasGames(store).single().scoreAsOfMs)
    }

    @Test fun badOrFailingBackendLinksLeaveTheGameWithoutChannels() = runBlocking {
        for (linker in listOf(
            FakeLinker { c -> mapOf(c.single().id to SportsLinkAnswer.Stored(backendEvent(id = "evt_0123456789abcdef0123"))) }, // a different game
            FakeLinker { error("resolve down") },
        )) {
            val api = FakeApi(listOf(backendEvent()))
            val store = SportsLiveStore(api.withStatusOverlay(FakeFeed(listOf(match())), { true }, { t0 }, discover = { true }, linker = linker), clock = { t0 })
            store.refresh()
            val game = texasGames(store).single()
            assertTrue(SportsHybridDiscovery.isDeviceEventId(game.id))
            assertTrue(game.channels.isEmpty())
            assertEquals(2, events(store).size)
        }
    }

    @Test fun extendedWindowDiscoveryNeedsTheBackendsExtendedFetch() = runBlocking {
        val later = match(id = "777", start = t0 + 5 * day)
        for (fails in listOf(false, true)) {
            val api = FakeApi(listOf(backendEvent())).apply { sportFails = fails }
            val store = SportsLiveStore(api.withStatusOverlay(FakeFeed(listOf(later)), { true }, { t0 }, discover = { true }), clock = { t0 })
            store.refresh()
            assertEquals("extended fetch failed=$fails", if (fails) 0 else 1, deviceEvents(store).size)
        }
        // And a backend game already in the extended window is never duplicated.
        val api = FakeApi(listOf(backendEvent())).apply {
            sportEvents = listOf(backendEvent(id = "evt_tex000000000005", start = t0 + 5 * day,
                home = team("ncaaf.texas", "Texas Longhorns", "Texas", "TEX"), away = team("ncaaf.oklahoma", "Oklahoma Sooners", "Oklahoma", "OU")))
        }
        val store = SportsLiveStore(api.withStatusOverlay(FakeFeed(listOf(later)), { true }, { t0 }, discover = { true }), clock = { t0 })
        store.refresh()
        assertTrue(deviceEvents(store).isEmpty())
        assertEquals(1, texasGames(store).size)
    }

    @Test fun discoveredGamesNeverEnterPopularAndKeepLeagueRows() = runBlocking {
        val api = FakeApi(listOf(backendEvent()))
        val store = SportsLiveStore(api.withStatusOverlay(FakeFeed(listOf(match())), { true }, { t0 }, discover = { true }), clock = { t0 })
        store.refresh()
        val slate = (store.state.value as SportsLiveState.Content).slate
        val sections = SportsSlateLogic.sections(slate, "", "Popular")
        val popular = sections.first { it.key == SportsSlateLogic.POPULAR_KEY }
        assertTrue(popular.events.none { SportsHybridDiscovery.isDeviceEventId(it.id) })
        val ncaaf = sections.first { it.key == "league:ncaaf" }
        assertEquals(2, ncaaf.events.size)
        assertEquals(listOf("league:ncaaf"), sections.filter { s -> s.events.any { SportsHybridDiscovery.isDeviceEventId(it.id) } }.map { it.key }.filter { it != SportsSlateLogic.POPULAR_KEY })
    }
}
