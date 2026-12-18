package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * GoatTV Test fixture mode (src/tutorialTest) end to end on the REAL feed, parser, overlay, discovery, duplicate
 * prevention, request encoding, answer parsing and linker. No network, no Android framework.
 */
class SportsFixtureModeTest {
    private val epoch = 1_800_000_000_000L
    private val min = 60_000L
    private val hour = 60 * min

    private fun board(name: String) = File("src/tutorialTest/assets/sports-fixtures/$name").readText()
    private fun script() = SportsFixtureScript(
        mapOf("ncaab" to board("scoreboard_ncaab_2026-02-14.json"), "nfl" to board("scoreboard_nfl_scheduled.json"),
            "mlb" to board("scoreboard_mlb_final.json")),
        epoch,
    )

    private fun team(name: String, short: String, abbr: String) = SportsTeam(null, name, short, abbr, null, null)
    private fun channel(id: String) = SportsChannelRef(id, "r$id", null, "Real $id", "USA | NBA", null, "espn", 90, "network_exact")
    private fun backend(id: String, home: SportsTeam, away: SportsTeam, start: Long, channels: List<SportsChannelRef> = emptyList()) =
        SportsEvent(id, "ncaab", null, away, home, start, SportsEventStatus.SCHEDULED, null, null, 50, emptyList(), epoch - hour, channels)

    private val duke = backend("evt_fixturetest00001", team("Duke Blue Devils", "Duke", "DUKE"), team("North Carolina Tar Heels", "North Carolina", "UNC"), epoch + hour)
    private val uk = backend("evt_fixturetest00002", team("Kentucky Wildcats", "Kentucky", "UK"), team("Louisville Cardinals", "Louisville", "LOU"), epoch + 2 * hour)
    private val donor = backend("evt_fixturetest00003", team("Gonzaga Bulldogs", "Gonzaga", "GONZ"), team("Baylor Bears", "Baylor", "BAY"), epoch + 9 * hour, listOf(channel("901"), channel("902")))
    private val backendEvents = listOf(duke, uk, donor)
    private val leagues = listOf(SportsLeague("ncaab", "NCAA Men's Basketball", "NCAAB", 1, "basketball", "team"))

    private fun base() = object : SportsApi {
        override suspend fun home() = SportsApiResult.Success(SportsHomePayload(0, "c0", leagues, backendEvents.map { it.id }, backendEvents))
        override suspend fun eventsSince(cursor: String) = SportsApiResult.Success(SportsEventsPayload("c1", emptyList()))
        override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long) = SportsApiResult.Success(SportsEventsPayload("x", emptyList()))
    }

    private fun parsedAt(now: Long, league: String = "ncaab"): List<NativeSportsMatch> {
        val path = EspnScoreboard.pathFor(league)!!
        return EspnScoreboard.parse(script().body(EspnScoreboard.url(path, EspnScoreboard.espnDay(now)), now, backendEvents), path, now)
    }

    // ---- scoreboard script through the real parser -------------------------------------------------------

    @Test fun upcomingThenLiveWithChangingScoresThenFinal() {
        fun osu(now: Long) = parsedAt(now).single { it.home.displayName == "Ohio State Buckeyes" }
        assertEquals(NativeMatchState.PRE, osu(epoch + 1 * min).state)
        assertNull(osu(epoch + 1 * min).home.score)
        val a = osu(epoch + 3 * min); val b = osu(epoch + 3 * min + 2 * SportsFixtureScript.STEP_MS)
        assertEquals(NativeMatchState.IN, a.state); assertEquals(NativeMatchState.IN, b.state)
        assertTrue("score changes while live", a.home.score != b.home.score || a.away.score != b.away.score)
        val f = osu(epoch + 9 * min)
        assertEquals(NativeMatchState.POST, f.state)
        // Final keeps the last live score (no invented result) and stays put afterwards.
        val last = SportsFixtureScript.stepScores(SportsFixtureScript.TRANSITION_LIVE_MS)
        assertEquals(last.first.toString(), f.home.score); assertEquals(f.home.score, osu(epoch + 60 * min).home.score)
    }

    @Test fun postponedDelayedAndFinalCome_throughAsSaved() {
        assertEquals(NativeMatchState.POSTPONED, parsedAt(epoch).single { it.home.displayName == "South Carolina State Bulldogs" }.state)
        assertEquals(NativeMatchState.DELAYED, parsedAt(epoch, "nfl").single { it.home.displayName == "Washington Commanders" }.state)
        assertEquals(NativeMatchState.POST, parsedAt(epoch, "mlb").single().state)
        assertTrue(parsedAt(epoch, "nhl").isEmpty()) // no fixture and no backend games for it
    }

    @Test fun mirrorAndAmbiguousCopiesOfBackendGames() {
        val m = parsedAt(epoch)
        assertNotNull(m.singleOrNull { it.home.displayName == "Duke Blue Devils" && it.startTimeMs == duke.startTimeMs })
        assertNotNull(m.singleOrNull { it.home.displayName == "UK" && it.away.displayName == "LOU" })
    }

    // ---- overlay + discovery + duplicate prevention (real StatusOverlaySportsApi) ---------------------------

    @Test fun discoveryAddsFixtureGamesButNeverDuplicatesOrAmbiguousCopies() = runBlocking {
        var now = epoch + 3 * min
        val transport = EspnTransport { url -> EspnHttpResponse(200, null, script().body(url, now, backendEvents)) }
        val api = base().withStatusOverlay(EspnSportsStatusFeed(transport, { true }, { now }), enabled = { true }, clock = { now }, discover = { true })
        val events = (api.home() as SportsApiResult.Success).value.events
        // The backend games appear once each; the mirrored copy only overlays the real Duke card.
        assertEquals(1, events.count { it.home?.name == "Duke Blue Devils" })
        assertEquals(SportsEventStatus.LIVE, events.single { it.id == duke.id }.status)
        assertTrue(events.none { it.home?.name == "UK" || it.home?.name == "DUKE" })
        assertEquals(1, events.count { it.home?.name?.contains("Kentucky") == true })
        // Fixture games are discovered as device games with no channels yet.
        val osu = events.single { it.home?.name == "Ohio State Buckeyes" }
        assertTrue(SportsHybridDiscovery.isDeviceEventId(osu.id))
        assertEquals(SportsEventStatus.LIVE, osu.status)
        now = epoch + 9 * min
        val later = (api.home() as SportsApiResult.Success).value.events
        assertEquals(SportsEventStatus.FINAL, later.single { it.home?.name == "Ohio State Buckeyes" }.status)
        assertEquals(osu.id, later.single { it.home?.name == "Ohio State Buckeyes" }.id) // same card identity
    }

    // ---- mocked Option C through the real encoder, parser and linker --------------------------------------

    private fun candidates(now: Long): List<SportsLinkCandidate> = (parsedAt(now) + parsedAt(now, "nfl"))
        .filter { !it.providerEventId.startsWith("fx") }
        .mapNotNull { m ->
            val league = NativeLeagueMap.goatLeagueId(m.leagueSlug) ?: return@mapNotNull null
            SportsLinkCandidate(SportsHybridDiscovery.toEvent(m, league) ?: return@mapNotNull null, m)
        }

    @Test fun everyAnswerTypeMapsThroughTheRealLinker() = runBlocking {
        val now = epoch + 3 * min
        val match = SportsFixtureChannelMatch(script(), { SportsFixtureChannelMatch.Failure.NONE })
        val linker = BackendChannelMatchLinker({ q -> match.answer(q, backendEvents) }, { now })
        val c = candidates(now)
        val out = linker.link(c)
        fun of(home: String) = out[c.single { it.event.home?.name == home }.event.id]
        val osu = of("Ohio State Buckeyes") as SportsLinkAnswer.Channels
        assertEquals(listOf("901", "902"), osu.refs.map { it.channelId }) // real refs from a game ≥ 3 h away
        assertEquals(SportsLinkAnswer.Channels(emptyList()), of("Prairie View A&M Panthers"))
        assertEquals(SportsLinkAnswer.Unresolvable, of("Kansas City Roos"))
        val stored = of("South Carolina State Bulldogs") as SportsLinkAnswer.Stored
        // A stored answer for a different game must be refused by the overlay's identity check.
        val scst = c.single { it.event.home?.name == "South Carolina State Bulldogs" }.event
        assertFalse(SportsHybridDiscovery.acceptsLink(scst, stored.event))
        assertNull(of("Cleveland Browns")) // unavailable: ask again later
        assertTrue(match.requests in 1..SportsChannelMatch.MAX_PER_REQUEST)
    }

    @Test fun bothMatchedGamesKeepDistinctPlayableChannelsThroughTheRealConcurrencyGuard() = runBlocking {
        // Device regression (6 Dec): both MATCHED fixture games (17 min apart) got the same donor refs and the real
        // withoutConflicts() guard removed them from both. Each must now get its own refs, none that a backend game
        // near it lists.
        val now = epoch + 3 * min
        val nflTeam = { n: String -> team(n, n, n.take(3).uppercase()) }
        val busy = backend("evt_fixturetest00010", team("Busy Home", "Busy", "BSY"), team("Busy Away", "Busy A", "BSA"), epoch + 30 * min, listOf(channel("905")))
        val donorA = backend("evt_fixturetest00011", team("Gonzaga Bulldogs", "Gonzaga", "GONZ"), team("Baylor Bears", "Baylor", "BAY"), epoch + 9 * hour, listOf(channel("901"), channel("902"), channel("905")))
        val donorB = backend("evt_fixturetest00012", team("Kansas Jayhawks", "Kansas", "KU"), team("Iowa State Cyclones", "Iowa State", "ISU"), epoch + 10 * hour, listOf(channel("902"), channel("903"), channel("904")))
        val nflGame = backend("evt_fixturetest00013", nflTeam("Dallas Cowboys"), nflTeam("New York Giants"), epoch + 11 * hour).copy(leagueId = "nfl")
        val events = listOf(duke, uk, busy, donorA, donorB, nflGame)
        val api = object : SportsApi {
            override suspend fun home() = SportsApiResult.Success(SportsHomePayload(0, "c0",
                leagues + SportsLeague("nfl", "NFL", "NFL", 2, "football", "team"), events.map { it.id }, events))
            override suspend fun eventsSince(cursor: String) = SportsApiResult.Success(SportsEventsPayload("c1", emptyList()))
            override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long) = SportsApiResult.Success(SportsEventsPayload("x", emptyList()))
        }
        val s = script()
        val match = SportsFixtureChannelMatch(s, { SportsFixtureChannelMatch.Failure.NONE })
        val transport = EspnTransport { url -> EspnHttpResponse(200, null, s.body(url, now, events)) }
        val wrapped = api.withStatusOverlay(
            EspnSportsStatusFeed(transport, { true }, { now }), enabled = { true }, clock = { now }, discover = { true },
            linker = BackendChannelMatchLinker({ q -> match.answer(q, events) }, { now }), linking = { true },
        )
        val out = (wrapped.home() as SportsApiResult.Success).value.events
        val osu = out.single { it.home?.name == "Ohio State Buckeyes" }
        val colts = out.single { it.home?.name == "Washington Commanders" && SportsHybridDiscovery.isDeviceEventId(it.id) }
        assertEquals(listOf("901", "902"), osu.channels.map { it.channelId }) // two refs: Select channel
        assertEquals(listOf("903"), colts.channels.map { it.channelId }) // one ref: Watch, single channel
        assertTrue(osu.channels.none { c -> colts.channels.any { it.channelId == c.channelId || it.remoteId == c.remoteId } })
        assertTrue((osu.channels + colts.channels).none { it.channelId == "905" }) // listed by a backend game nearby
    }

    @Test fun alwaysOnBroadcastChannelsAreLentBeforeEventChannels() = runBlocking {
        // Device finding (6 Dec): every donor was a per-event soccer channel, dark until its match, so playback
        // could not be shown. Broadcast refs (network_exact etc.) are now lent first; event channels only after.
        val now = epoch + 3 * min
        val ev = { id: String -> channel(id).copy(reason = "event_channel", networkKey = null, name = "Event $id") }
        val early = backend("evt_fixturetest00021", team("Gonzaga Bulldogs", "Gonzaga", "GONZ"), team("Baylor Bears", "Baylor", "BAY"), epoch + 6 * hour, listOf(ev("801"), ev("802"), ev("803")))
        val late = backend("evt_fixturetest00022", team("Kansas Jayhawks", "Kansas", "KU"), team("Iowa State Cyclones", "Iowa State", "ISU"), epoch + 20 * hour, listOf(channel("911"), channel("912"), channel("913")))
        val nflTeam = { n: String -> team(n, n, n.take(3).uppercase()) }
        val nflGame = backend("evt_fixturetest00023", nflTeam("Dallas Cowboys"), nflTeam("New York Giants"), epoch + 11 * hour).copy(leagueId = "nfl")
        val events = listOf(duke, uk, early, late, nflGame)
        val api = object : SportsApi {
            override suspend fun home() = SportsApiResult.Success(SportsHomePayload(0, "c0",
                leagues + SportsLeague("nfl", "NFL", "NFL", 2, "football", "team"), events.map { it.id }, events))
            override suspend fun eventsSince(cursor: String) = SportsApiResult.Success(SportsEventsPayload("c1", emptyList()))
            override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long) = SportsApiResult.Success(SportsEventsPayload("x", emptyList()))
        }
        val s = script()
        val match = SportsFixtureChannelMatch(s, { SportsFixtureChannelMatch.Failure.NONE })
        val transport = EspnTransport { url -> EspnHttpResponse(200, null, s.body(url, now, events)) }
        val wrapped = api.withStatusOverlay(
            EspnSportsStatusFeed(transport, { true }, { now }), enabled = { true }, clock = { now }, discover = { true },
            linker = BackendChannelMatchLinker({ q -> match.answer(q, events) }, { now }), linking = { true },
        )
        val out = (wrapped.home() as SportsApiResult.Success).value.events
        val osu = out.single { it.home?.name == "Ohio State Buckeyes" }
        val colts = out.single { it.home?.name == "Washington Commanders" && SportsHybridDiscovery.isDeviceEventId(it.id) }
        assertEquals(listOf("911", "912"), osu.channels.map { it.channelId })
        assertEquals(listOf("913"), colts.channels.map { it.channelId })
    }

    @Test fun failuresRespectRetryLimitsAndCooldowns() = runBlocking {
        fun cooldownFor(f: SportsFixtureChannelMatch.Failure): Long {
            var now = epoch + 3 * min
            val match = SportsFixtureChannelMatch(script(), { f })
            val linker = BackendChannelMatchLinker({ q -> match.answer(q, backendEvents) }, { now })
            runBlocking { linker.link(candidates(now)) }
            val first = match.requests
            now += 1_000
            runBlocking { linker.link(candidates(now)) } // inside any cooldown: no new request
            assertEquals(f.key, first, match.requests)
            return linker.blockedUntil - (epoch + 3 * min)
        }
        assertEquals(BackendChannelMatchLinker.FEATURE_OFF_MS, cooldownFor(SportsFixtureChannelMatch.Failure.NOT_FOUND))
        // 4.6.6 MATCH-LATENCY (e4edaa98): a failure now backs off 5 s, 10 s, ... up to 2 min (was a fixed RETRY_MS).
        // 429 follows the backend's Retry-After (the fixture says 60 s), within MIN_BACKOFF_MS..MAX_BACKOFF_MS.
        assertEquals(60_000L, cooldownFor(SportsFixtureChannelMatch.Failure.RATE_LIMITED))
        assertEquals(BackendChannelMatchLinker.backoffMs(1), cooldownFor(SportsFixtureChannelMatch.Failure.SERVER))
        assertEquals(BackendChannelMatchLinker.backoffMs(1), cooldownFor(SportsFixtureChannelMatch.Failure.MALFORMED))
        assertEquals(BackendChannelMatchLinker.backoffMs(1), cooldownFor(SportsFixtureChannelMatch.Failure.WRONG_COUNT))
        // 400: those games become unresolvable, no cooldown.
        val match = SportsFixtureChannelMatch(script(), { SportsFixtureChannelMatch.Failure.BAD_REQUEST })
        val linker = BackendChannelMatchLinker({ q -> match.answer(q, backendEvents) }, { epoch })
        val c = candidates(epoch + 3 * min)
        assertTrue(linker.link(c).values.all { it == SportsLinkAnswer.Unresolvable })
        assertEquals(Long.MIN_VALUE, linker.blockedUntil)
    }

    @Test fun atMostFourRequestsAMinute() = runBlocking {
        val now = epoch + 3 * min
        val match = SportsFixtureChannelMatch(script(), { SportsFixtureChannelMatch.Failure.NONE })
        val linker = BackendChannelMatchLinker({ q -> match.answer(q, backendEvents) }, { now })
        repeat(10) { linker.link(candidates(now)) }
        assertEquals(BackendChannelMatchLinker.MAX_REQUESTS_PER_MINUTE, match.requests)
    }

    // ---- switching: off means the normal path and no fixture state carried over ----------------------------

    @Test fun switchingFeedUsesFixturesOnlyWhileActiveAndStartsFreshEachActivation() = runBlocking {
        val normal = object : SportsStatusFeed {
            var calls = 0
            override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long): List<NativeSportsMatch> { calls++; return emptyList() }
        }
        val now = epoch + 3 * min
        var active: SportsFeedFixtures? = null
        fun fixtures(s: SportsFixtureScript) = object : SportsFeedFixtures {
            override val label = "TEST FIXTURE"
            override fun transport(backend: () -> List<SportsEvent>) = EspnTransport { url -> EspnHttpResponse(200, null, s.body(url, now, backend())) }
            override suspend fun channelMatch(q: String, backend: List<SportsEvent>) = SportsApiResult.Rejected(404, null)
        }
        val feed = FixtureSwitchingFeed(normal, { backendEvents }, { active }, { now })
        assertTrue(feed.matches(setOf("ncaab"), now - hour, now + 4 * hour).isEmpty()); assertEquals(1, normal.calls)
        active = fixtures(script())
        assertTrue(feed.matches(setOf("ncaab"), now - hour, now + 4 * hour).any { it.home.displayName == "Ohio State Buckeyes" })
        active = null
        assertTrue(feed.matches(setOf("ncaab"), now - hour, now + 4 * hour).isEmpty()); assertEquals(2, normal.calls)
        // A new activation gets a new feed (no cache or min-interval carried over from the previous one).
        active = fixtures(script())
        assertTrue(feed.matches(setOf("ncaab"), now - hour, now + 4 * hour).isNotEmpty())
    }

    @Test fun gateOffMeansNoFixturesEvenWhenInstalled() {
        val prev = SportsFeedFixtureMode.installed
        try {
            SportsFeedFixtureMode.installed = { error("must not be consulted") }
            assertNull(SportsFeedFixtureMode.active(gate = false))
        } finally {
            SportsFeedFixtureMode.installed = prev
        }
    }

    @Test fun failureSelectorDefaultsToOk() {
        assertEquals(SportsFixtureChannelMatch.Failure.NONE, SportsFixtureChannelMatch.Failure.of(null))
        assertEquals(SportsFixtureChannelMatch.Failure.NONE, SportsFixtureChannelMatch.Failure.of("nonsense"))
        assertEquals(SportsFixtureChannelMatch.Failure.RATE_LIMITED, SportsFixtureChannelMatch.Failure.of(" 429 "))
    }
}
