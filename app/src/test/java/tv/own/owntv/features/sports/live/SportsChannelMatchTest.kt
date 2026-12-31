package tv.own.owntv.features.sports.live

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import java.time.Instant
import java.util.Base64

/**
 * SB-069 Option C on the device: request encoding, response handling, failure handling, the cross-request
 * conflict guard, and the combined path (saved ESPN slate → overlay/hybrid → backend channel match → store →
 * local channel verification → Watch / Select Channel / Multiscreen). Offline fixtures only; nothing is sent.
 */
class SportsChannelMatchTest {

    private fun resource(path: String): String =
        requireNotNull(javaClass.classLoader!!.getResource(path)) { path }.readText()

    private fun decode(q: String): String = String(Base64.getUrlDecoder().decode(q), Charsets.UTF_8)

    private val now0 = Instant.parse("2026-02-14T23:00:00Z").toEpochMilli()
    private val minute = 60_000L
    private val hour = 60 * minute

    private fun comp(name: String, abbr: String?) = NativeCompetitor(name, null, abbr, null)

    private fun candidate(
        league: String = "ncaab",
        start: Long = now0 + hour,
        home: NativeCompetitor = comp("Kansas City Roos", "KC"),
        away: NativeCompetitor = comp("St. Thomas Tommies", "STMN"),
        broadcasts: List<NativeBroadcast> = emptyList(),
        state: NativeMatchState = NativeMatchState.PRE,
        detail: String? = null,
        providerId: String = "401",
    ): SportsLinkCandidate {
        val slug = mapOf("ncaab" to "mens-college-basketball", "nba" to "nba", "nfl" to "nfl", "nhl" to "nhl", "mlb" to "mlb", "wnba" to "wnba", "ncaaf" to "college-football")[league] ?: league
        val m = NativeSportsMatch(providerId, slug, start, state, detail, home, away, now0, broadcasts)
        val e = SportsHybridDiscovery.toEvent(m, league)!!
        return SportsLinkCandidate(e, m)
    }

    private fun ref(id: String, remote: String = "r$id", reason: String = "network_exact", confidence: Int = 90) =
        SportsChannelRef(id, remote, null, "Channel $id", "USA | Sports", null, "espn", confidence, reason)

    // ---- request ------------------------------------------------------------------------------------

    @Test fun itemCarriesOnlyContractFields() {
        val c = candidate(
            home = comp("Kansas City Roos", "KC"), away = comp("St. Thomas Tommies", "STMN-TOOLONGABBR"),
            broadcasts = listOf(NativeBroadcast("ESPN2", "N"), NativeBroadcast("Midco", null), NativeBroadcast("Odd", "X"), NativeBroadcast("espn2", "N")),
            state = NativeMatchState.PRE, detail = "TBD", providerId = "401999888",
        )
        val item = SportsChannelMatch.item(c, now0)!!
        assertEquals(
            """{"l":"ncaab","s":"2026-02-15T00:00:00Z","t":1,"h":["Kansas City Roos","KC"],"a":["St. Thomas Tommies"],"b":[["ESPN2","N"],"Midco","Odd"]}""",
            item,
        )
        assertFalse(item.contains("401999888")) // provider ids never leave the device
        assertEquals(setOf("l", "s", "t", "h", "a", "b"), JSONObject(item).keys().asSequence().toSet())
    }

    @Test fun gamesTheBackendWouldRefuseAreNeverSent() {
        assertNull(SportsChannelMatch.item(candidate(start = now0 - 6 * hour), now0))
        assertNull(SportsChannelMatch.item(candidate(start = now0 + 14 * 24 * hour), now0))
        assertNull(SportsChannelMatch.item(candidate(home = comp("Kansas\u0000City", "KC")), now0))
        assertNull(SportsChannelMatch.item(candidate(home = comp("K".repeat(81), "KC")), now0))
        assertNull(SportsChannelMatch.item(candidate(home = comp("Same Team", "A"), away = comp("same team!", "B")), now0))
        // 4.6.6: soccer and UFC are offered too (SportsMatchSoccerUfcTest); a league the device feed lacks never is.
        val unknown = candidate().let { it.copy(event = it.event.copy(leagueId = "ncaaw")) }
        assertNull(SportsChannelMatch.item(unknown, now0))
        // Bad broadcast text is dropped, the game is still sent.
        val b = SportsChannelMatch.item(candidate(broadcasts = listOf(NativeBroadcast("Bad Name", "N"), NativeBroadcast("X".repeat(65), "N"))), now0)!!
        assertTrue(b.endsWith("\"b\":[]}"))
    }

    @Test fun requestsAreOneLeagueAtMostTenInStartOrderAndDeterministic() {
        val ncaab = (0 until 23).map { i -> candidate(start = now0 + (23 - i) * minute, home = comp("Home $i", null), away = comp("Away $i", null), providerId = "n$i") }
        val nba = (0 until 2).map { i -> candidate(league = "nba", home = comp("NBA Home $i", null), away = comp("NBA Away $i", null), providerId = "b$i") }
        val items = (ncaab + nba).map { it to SportsChannelMatch.item(it, now0)!! }.shuffled(java.util.Random(7))
        val batches = SportsChannelMatch.batches(items)
        assertEquals(listOf(2, 10, 10, 3), batches.map { it.size })
        for (batch in batches) {
            assertEquals(1, batch.map { it.first.event.leagueId }.distinct().size)
            assertEquals(batch.map { it.first.match.startTimeMs }.sorted(), batch.map { it.first.match.startTimeMs })
            val q = SportsChannelMatch.encode(batch.map { it.second })
            assertTrue(q.length <= SportsChannelMatch.MAX_Q_LENGTH && Regex("^[A-Za-z0-9_-]+$").matches(q))
            assertEquals(batch.size, JSONArray(decode(q)).length())
        }
        // Same games in any order → the same requests (cache-friendly).
        val again = SportsChannelMatch.batches(items.reversed()).map { b -> SportsChannelMatch.encode(b.map { it.second }) }
        assertEquals(batches.map { b -> SportsChannelMatch.encode(b.map { it.second }) }, again)
        // Long names: the q limit splits a league earlier than 10.
        val long = (0 until 10).map { i -> candidate(home = comp("H".repeat(79) + i, null), away = comp("A".repeat(79) + i, null), broadcasts = (0 until 8).map { NativeBroadcast("N".repeat(63) + it, "N") }, providerId = "l$i") }
        val split = SportsChannelMatch.batches(long.map { it to SportsChannelMatch.item(it, now0)!! })
        assertTrue(split.size > 1 && split.all { SportsChannelMatch.encode(it.map { p -> p.second }).length <= SportsChannelMatch.MAX_Q_LENGTH })
        assertEquals(10, split.sumOf { it.size })
    }

    @Test fun base64UrlMatchesTheJdk() {
        val rnd = java.util.Random(11)
        for (n in 0..40) {
            val bytes = ByteArray(n).also(rnd::nextBytes)
            assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), SportsChannelMatch.base64Url(bytes))
        }
    }

    // ---- response -----------------------------------------------------------------------------------

    @Test fun responsesKeepOnlyContractChannels() {
        fun ch(id: String, reason: String, conf: Int, remote: String = "r$id") =
            """{"channelId":"$id","remoteId":"$remote","epgChannelId":null,"name":"N $id","category":null,"logoUrl":null,"networkKey":"espn","confidence":$conf,"reason":"$reason"}"""
        val many = (1..12).joinToString(",") { ch("m$it", "network_exact", 90) }
        val body = """{"results":[
            {"status":"matched","channels":[${ch("a", "fuzzy", 99)},${ch("b", "network_exact", 74)},${ch("c", "rsn", 80, remote = "")},${ch("d", "event_channel", 75)},${ch("d", "network_alias", 90)},${ch("e", "team_rsn", 90)}]},
            {"status":"matched","channels":[$many]},
            {"status":"matched","channels":[${ch("x", "fuzzy", 99)}]},
            {"status":"stored","event":{"id":"evt_0123456789abcdef0123","leagueId":"ncaab","startTime":"2026-02-15T01:00:00Z","home":{"name":"Kansas City Roos"},"away":{"name":"St. Thomas Tommies"},"status":"SCHEDULED","channels":[${ch("s", "network_exact", 95)}]}},
            {"status":"stored"},
            {"status":"no_channels"},{"status":"unknown_team"},{"status":"ambiguous_team"},{"status":"placeholder"},{"status":"unavailable"},{"status":"something_new"}
        ]}"""
        val r = SportsChannelMatch.parseResults(body)!!
        assertEquals(listOf("d", "e"), (r[0] as SportsChannelMatch.Answer.Matched).channels.map { it.channelId })
        assertEquals(SportsChannelMatch.MAX_CHANNELS, (r[1] as SportsChannelMatch.Answer.Matched).channels.size)
        assertEquals(SportsChannelMatch.Answer.NoChannels, r[2])
        val stored = (r[3] as SportsChannelMatch.Answer.Stored).event
        assertEquals("evt_0123456789abcdef0123", stored.id); assertEquals(listOf("s"), stored.channels.map { it.channelId })
        assertEquals(SportsChannelMatch.Answer.Unavailable, r[4])
        assertEquals(SportsChannelMatch.Answer.NoChannels, r[5])
        assertEquals(List(3) { SportsChannelMatch.Answer.Unresolvable }, r.subList(6, 9))
        assertEquals(List(2) { SportsChannelMatch.Answer.Unavailable }, r.subList(9, 11))
        assertNull(SportsChannelMatch.parseResults("<html>"))
        assertNull(SportsChannelMatch.parseResults("""{"error":"x"}"""))
    }

    @Test fun espnBroadcastsFollowTheBackendRule() {
        fun first(file: String, pick: (NativeSportsMatch) -> Boolean) =
            EspnScoreboard.parse(resource("sports/espn/$file.json"), EspnScoreboard.pathFor("ncaab")!!, now0).first(pick)
        // geoBroadcasts with a radio entry: radio is skipped.
        val mlb = EspnScoreboard.parse(resource("sports/espn/scoreboard_mlb_final.json"), EspnScoreboard.pathFor("mlb")!!, now0).first()
        assertEquals(listOf(NativeBroadcast("NBC", "N")), mlb.broadcasts)
        val kc = first("scoreboard_ncaab_2026-02-14") { it.home.displayName == "Kansas City Roos" }
        assertEquals(listOf(NativeBroadcast("Summit League Network", "H"), NativeBroadcast("Midco Sports Plus", "H")), kc.broadcasts)
        // No geoBroadcasts: the flat list with its market.
        val flat = JSONObject("""{"broadcasts":[{"market":"national","names":["ESPN","ESPN2"]},{"market":{"type":"Away"},"names":["NBC Sports Boston"]}]}""")
        assertEquals(
            listOf(NativeBroadcast("ESPN", "N"), NativeBroadcast("ESPN2", "N"), NativeBroadcast("NBC Sports Boston", "A")),
            EspnScoreboard.broadcastsOf(flat),
        )
        assertEquals(emptyList<NativeBroadcast>(), EspnScoreboard.broadcastsOf(JSONObject("{}")))
    }

    // ---- linker failure handling ----------------------------------------------------------------------

    private class Backend(var reply: (String) -> SportsApiResult<List<SportsChannelMatch.Answer>>) {
        val requests = mutableListOf<String>()
        suspend fun call(q: String): SportsApiResult<List<SportsChannelMatch.Answer>> { requests += q; return reply(q) }
    }

    @Test fun linkerHandlesEveryFailureWithoutHammeringTheBackend() = runBlocking {
        var now = now0
        val games = listOf(candidate(providerId = "1"), candidate(home = comp("Other Home", null), away = comp("Other Away", null), providerId = "2"))

        // 404: the backend feature is off → nothing for 30 min.
        val off = Backend { SportsApiResult.Rejected(404, null) }
        val l404 = BackendChannelMatchLinker(off::call) { now }
        assertEquals(emptyMap<String, SportsLinkAnswer>(), l404.link(games))
        assertEquals(now0 + 30 * minute, l404.blockedUntil)
        now += 29 * minute
        l404.link(games); assertEquals(1, off.requests.size)

        // 4.6.6 MATCH-LATENCY: 429 honours Retry-After within 2 s..2 min (4.6.5: never less than 5 min); 503 / network /
        // malformed → 5 s first (exponential, at most 2 min, see linkerBacksOffExponentiallyAndRecovers).
        for ((reply, wait) in listOf<Pair<SportsApiResult<List<SportsChannelMatch.Answer>>, Long>>(
            SportsApiResult.RateLimited(900) to 2 * minute,
            SportsApiResult.RateLimited(10) to 10_000L,
            SportsApiResult.RateLimited(1) to 2_000L,
            SportsApiResult.Unavailable(SportsApiResult.Reason.SERVER) to 5_000L,
            SportsApiResult.Success(listOf(SportsChannelMatch.Answer.NoChannels)) to 5_000L, // wrong length
        )) {
            now = now0
            val b = Backend { reply }
            val l = BackendChannelMatchLinker(b::call) { now }
            assertEquals(emptyMap<String, SportsLinkAnswer>(), l.link(games))
            assertEquals(now0 + wait, l.blockedUntil)
        }

        // 400: those games are not asked again soon (Unresolvable), other leagues continue.
        now = now0
        val bad = Backend { q -> if (decode(q).contains("\"nba\"")) SportsApiResult.Success(listOf(SportsChannelMatch.Answer.NoChannels)) else SportsApiResult.Rejected(400, "q is invalid.") }
        val answers = BackendChannelMatchLinker(bad::call) { now }.link(games + candidate(league = "nba", home = comp("Celtics", "BOS"), away = comp("Knicks", "NY"), providerId = "3"))
        assertEquals(setOf(SportsLinkAnswer.Unresolvable), games.map { answers[it.event.id] }.toSet())
        assertEquals(2, bad.requests.size)

        // Budget: at most 5 requests a minute (4.6.6; backend allows 6, background matching uses 3 of them); the rest wait.
        val ok = Backend { q -> SportsApiResult.Success(List(JSONArray(decode(q)).length()) { SportsChannelMatch.Answer.NoChannels }) }
        val budget = BackendChannelMatchLinker(ok::call) { now }
        val sixLeagues = listOf("nfl", "ncaaf", "nba", "ncaab", "nhl", "mlb").map { candidate(league = it, providerId = it) }
        assertEquals(5, budget.link(sixLeagues).size); assertEquals(5, ok.requests.size)
        now += minute
        assertEquals(5, budget.link(sixLeagues).size); assertEquals(10, ok.requests.size)

        // Unsendable games are answered locally, without a request.
        val none = Backend { error("must not be called") }
        val local = BackendChannelMatchLinker(none::call) { now }.link(listOf(candidate(start = now - 7 * hour)))
        assertEquals(SportsLinkAnswer.Unresolvable, local.values.single())
    }

    // ---- combined: saved slate → backend answer → store → local verification → actions ----------------

    private class Api(var events: List<SportsEvent>) : SportsApi {
        val calls = mutableListOf<String>()
        val leagues = listOf(SportsLeague("ncaab", "NCAA Men's Basketball", "NCAAB", 1, "basketball", "team"))
        override suspend fun home(): SportsApiResult<SportsHomePayload> {
            calls += "home"
            return SportsApiResult.Success(SportsHomePayload(0, "c", leagues, events.map { it.id }, events))
        }
        override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> {
            calls += "since"
            return SportsApiResult.Success(SportsEventsPayload("c", emptyList()))
        }
        override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> =
            SportsApiResult.Success(SportsEventsPayload("c", emptyList()))
    }

    private val osu = SportsEvent(
        id = "evt_osu0000000000001", leagueId = "ncaab", title = null,
        away = SportsTeam("ncaab.virginia", "Virginia Cavaliers", "Virginia", "UVA", null, null),
        home = SportsTeam("ncaab.ohio-state", "Ohio State Buckeyes", "Ohio State", "OSU", null, null),
        startTimeMs = Instant.parse("2026-02-15T01:00:00Z").toEpochMilli(), status = SportsEventStatus.SCHEDULED,
        statusDetail = null, venueName = null, priority = 80, broadcasts = emptyList(), updatedAtMs = now0 - 86_400_000L,
        channels = listOf(ref("fox1", remote = "50001"), ref("fox2", remote = "50002")),
    )

    private inner class Rig(answer: (String) -> SportsApiResult<List<SportsChannelMatch.Answer>>, timeoutMs: Long = 5_000) {
        var now = now0
        var linking = true
        val api = Api(listOf(osu))
        val backend = Backend(answer)
        /** Set to hold every request until completed (a slow backend, seen from the device). */
        @Volatile var hold: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        val linker = BackendChannelMatchLinker({ q -> hold?.await(); if (timeoutMs < 1_000) awaitCancellation() else backend.call(q) }) { now }
        val matcher = SportsMatchQueue(linker, { now }, log = {})
        val feed = EspnSportsStatusFeed(EspnTransport { EspnHttpResponse(200, null, resource("sports/espn/scoreboard_ncaab_2026-02-14.json")) }, networkAllowed = { true }, clock = { now })
        val store = SportsLiveStore(
            api.withStatusOverlay(feed, enabled = { true }, clock = { now }, feedTimeoutMs = timeoutMs, discover = { true }, linker = linker, linking = { linking }, matcher = matcher),
            clock = { now },
        )
        fun events() = (store.state.value as SportsLiveState.Content).slate.eventsById.values
        fun game(home: String) = events().single { it.home?.name == home }
    }

    private val goldenAnswer: (String) -> SportsApiResult<List<SportsChannelMatch.Answer>> =
        { SportsApiResult.Success(SportsChannelMatch.parseResults(resource("sports/match/response_ncaab_2026-02-14.json"))!!) }

    private class Lookup(val local: List<ChannelEntity>) : SportsChannelLookup {
        val source = SourceEntity(id = 7, name = "GoatTV", type = SourceType.XTREAM, url = "user-entered")
        override suspend fun activeSource(): SourceEntity = source
        override suspend fun findByRemote(sourceId: Long, remoteId: String): ChannelEntity? = local.firstOrNull { it.sourceId == sourceId && it.remoteId == remoteId }
        override suspend fun channelAccess() = tv.own.owntv.core.content.LiveChannelAccess(profileId = 1, isKids = false, hiddenItemKeys = emptySet(), hiddenCategoryIds = emptySet(), knownCategoryIds = emptySet())
        override suspend fun isActiveProfile(profileId: Long) = true
    }

    private fun local(id: Long, remote: String, name: String, epg: String?) =
        ChannelEntity(id = id, sourceId = 7, name = name, streamUrl = "built-locally", epgChannelId = epg, remoteId = remote)

    @Test fun withSportsOnScreenTheRefreshNeverWaitsForMatchingAndAnswersApplyOnTheirOwn() = runBlocking {
        // 4.6.6 MATCH-LATENCY: Sports visible = the queue's loop runs. A slow match request never holds the refresh (nor
        // the store); the game says "finding" meanwhile, and the answer is applied without any backend refresh.
        val rig = Rig(goldenAnswer)
        rig.hold = kotlinx.coroutines.CompletableDeferred()
        val loop = launch(kotlinx.coroutines.Dispatchers.Default) { rig.matcher.run() }
        try {
            withTimeout(5_000) { while (!rig.matcher.running) delay(10) }
            rig.store.refresh()
            val pending = rig.game("Kansas City Roos")
            assertTrue(pending.channels.isEmpty())
            assertEquals(SportsChannelStatus.PENDING, pending.channelStatus)
            assertNull("backend games carry no match status", rig.game("Ohio State Buckeyes").channelStatus)
            val before = rig.matcher.revision.value
            val calls = rig.api.calls.size
            rig.hold!!.complete(Unit)
            withTimeout(5_000) { while (rig.matcher.revision.value == before) delay(10) }
            rig.store.applyDeviceUpdate()
            val kc = rig.game("Kansas City Roos")
            assertEquals(listOf("61001", "61002"), kc.channels.map { it.remoteId })
            assertNull(kc.channelStatus)
            assertEquals(1, rig.backend.requests.size)
            assertEquals("no backend request was needed", calls, rig.api.calls.size)
        } finally {
            loop.cancel()
        }
    }

    @Test fun discoveredGameGetsVerifiedChannelsForWatchSelectAndMultiscreen() = runBlocking {
        val rig = Rig(goldenAnswer)
        rig.store.refresh()

        // The request is exactly the golden contract fixture (the backend checks it parses), and one per league.
        assertEquals(1, rig.backend.requests.size)
        assertEquals(JSONArray(resource("sports/match/request_ncaab_2026-02-14.json")).toString(), JSONArray(decode(rig.backend.requests.single())).toString())

        val kc = rig.game("Kansas City Roos")
        assertTrue(SportsHybridDiscovery.isDeviceEventId(kc.id)) // id unchanged, still no Game Center
        assertFalse(GameCenterApi.EVENT_ID.matches(kc.id))
        assertEquals(listOf("61001", "61002"), kc.channels.map { it.remoteId })
        assertTrue(rig.game("Prairie View A&M Panthers").channels.isEmpty()) // no_channels
        assertTrue(rig.game("South Carolina State Bulldogs").channels.isEmpty()) // unknown_team
        assertEquals(osu.channels, rig.game("Ohio State Buckeyes").channels) // backend game untouched
        assertEquals(osu.id, rig.game("Ohio State Buckeyes").id)

        // Every ref is verified against the customer's own active source before anything is offered.
        val both = SportsChannelResolver(Lookup(listOf(local(1, "61001", "Summit League Network", null), local(2, "61002", "Midco Sports Plus", "MidcoSportsPlus.us")))).resolve(kc.channels)
        assertEquals(2, both.accepted.size)
        assertTrue(SportsWatchAction.of(both.accepted, featureEnabled = true) is SportsWatchAction.Select)
        assertEquals(
            listOf(SportsEventAction.WATCH, SportsEventAction.SELECT_CHANNEL, SportsEventAction.ADD_TO_MULTISCREEN, SportsEventAction.CLOSE),
            SportsEventPresentation.detailActions(both.accepted.size, channelsEnabled = true),
        )
        val oneWrongEpg = SportsChannelResolver(Lookup(listOf(local(1, "61001", "Summit League Network", null), local(2, "61002", "Midco Sports Plus", "OtherFeed.us")))).resolve(kc.channels)
        assertEquals(listOf("61001"), oneWrongEpg.accepted.map { it.ref.remoteId })
        assertEquals(RejectReason.IDENTITY_MISMATCH, oneWrongEpg.rejected.single().reason)
        assertTrue(SportsWatchAction.of(oneWrongEpg.accepted, featureEnabled = true) is SportsWatchAction.Direct)
        val notInCatalog = SportsChannelResolver(Lookup(emptyList())).resolve(kc.channels)
        assertEquals(SportsWatchAction.None, SportsWatchAction.of(notInCatalog.accepted, featureEnabled = true))
        assertEquals(listOf(SportsEventAction.CLOSE), SportsEventPresentation.detailActions(notInCatalog.accepted.size, channelsEnabled = true))

        // Cached: the next refresh asks nothing; the backend slate was only read through its own calls.
        rig.now += minute
        rig.store.refresh()
        assertEquals(1, rig.backend.requests.size)
        assertEquals(listOf("61001", "61002"), rig.game("Kansas City Roos").channels.map { it.remoteId })
        assertTrue(rig.api.calls.all { it == "home" || it == "since" })
    }

    @Test fun conflictingChannelsAreRemovedFromDiscoveredGamesOnly() = runBlocking {
        val shared = ref("espnu", remote = "70001")
        val rig = Rig({
            SportsApiResult.Success(listOf(
                SportsChannelMatch.Answer.Matched(listOf(shared, ref("scst", remote = "70002"))), // 21:30
                SportsChannelMatch.Answer.Matched(listOf(shared)), // 22:30: same channel, < 150 min apart
                SportsChannelMatch.Answer.Matched(listOf(ref("fox", remote = "50001"), ref("summit", remote = "61001"))), // 01:00: OSU's FOX channel
            ))
        })
        rig.store.refresh()
        assertEquals(listOf("70002"), rig.game("South Carolina State Bulldogs").channels.map { it.remoteId })
        assertTrue(rig.game("Prairie View A&M Panthers").channels.isEmpty())
        assertEquals(listOf("61001"), rig.game("Kansas City Roos").channels.map { it.remoteId })
        assertEquals(osu.channels, rig.game("Ohio State Buckeyes").channels) // backend links preserved

        // Pure rule: 150 min or more apart is no conflict.
        val a = SportsHybridDiscovery.toEvent(candidate().match, "ncaab")!!.copy(channels = listOf(shared))
        val far = osu.copy(id = "evt_far0000000000001", startTimeMs = a.startTimeMs + SportsChannelMatch.CONCURRENT_WINDOW_MS, channels = listOf(shared))
        assertEquals(listOf(shared), SportsChannelMatch.withoutConflicts(listOf(a), listOf(far)).single().channels)
        assertTrue(SportsChannelMatch.withoutConflicts(listOf(a), listOf(far.copy(startTimeMs = far.startTimeMs - 1))).single().channels.isEmpty())
    }

    @Test fun storedAnswerReplacesTheDeviceGameWithoutDuplicates() = runBlocking {
        val pvJson = JSONObject("""{"id":"evt_a1000000000000000000","leagueId":"ncaab","startTime":"2026-02-14T22:30:00Z",
            "home":{"id":"ncaab.prairie-view","name":"Prairie View A&M Panthers","abbreviation":"PV"},"away":{"id":"ncaab.southern","name":"Southern Jaguars","abbreviation":"SOU"},
            "status":"FINAL","updatedAt":"2026-02-14T22:00:00Z","channels":[]}""")
        val stored = SportsApiParser.parseEvent(pvJson)!!
        val rig = Rig({
            SportsApiResult.Success(listOf(SportsChannelMatch.Answer.NoChannels, SportsChannelMatch.Answer.Stored(stored), SportsChannelMatch.Answer.NoChannels))
        })
        rig.store.refresh()
        val pv = rig.events().filter { it.home?.name == "Prairie View A&M Panthers" }
        assertEquals(listOf(stored.id), pv.map { it.id })
        assertTrue(GameCenterApi.EVENT_ID.matches(stored.id)) // the backend's own id: Game Center available

        // A stored answer that is a different game is refused: the device game stays, without channels.
        val wrong = SportsApiParser.parseEvent(JSONObject(pvJson.toString().replace("Southern Jaguars", "Grambling State Tigers")))!!
        val rig2 = Rig({ SportsApiResult.Success(listOf(SportsChannelMatch.Answer.NoChannels, SportsChannelMatch.Answer.Stored(wrong), SportsChannelMatch.Answer.NoChannels)) })
        rig2.store.refresh()
        val pv2 = rig2.game("Prairie View A&M Panthers")
        assertTrue(SportsHybridDiscovery.isDeviceEventId(pv2.id)); assertTrue(pv2.channels.isEmpty())
        assertEquals(4, rig2.events().size) // OSU + the 3 discovered games, no duplicate
    }

    @Test fun rollbackAndFailuresLeaveTheBackendSlateUnchanged() = runBlocking {
        // Runtime switch off → the next refresh drops the matched channels; on again → asked again later.
        val rig = Rig(goldenAnswer)
        rig.store.refresh()
        assertEquals(2, rig.game("Kansas City Roos").channels.size)
        rig.linking = false
        rig.now += minute
        rig.store.refresh()
        assertTrue(rig.game("Kansas City Roos").channels.isEmpty())
        assertEquals(osu.id, rig.game("Ohio State Buckeyes").id)
        assertEquals(osu.channels, rig.game("Ohio State Buckeyes").channels)
        rig.linking = true
        rig.now += 5 * minute
        rig.store.refresh()
        assertEquals(2, rig.game("Kansas City Roos").channels.size)
        assertEquals(2, rig.backend.requests.size)

        // 404 / 503 / timeout: discovered games stay non-playable and the slate is the normal one. 404 (matching off on the
        // backend): not asked again for 30 min. 503 (4.6.6 MATCH-LATENCY): retried after a bounded back-off (5 s for the
        // backend, 15 s for the game; 4.6.5 waited 5 min), once per back-off window, never in a burst.
        for ((reply, afterAMinute) in listOf<Pair<SportsApiResult<List<SportsChannelMatch.Answer>>, Int>>(
            SportsApiResult.Rejected(404, null) to 1,
            SportsApiResult.Unavailable(SportsApiResult.Reason.SERVER) to 2,
        )) {
            val r = Rig({ reply })
            r.store.refresh()
            assertTrue(r.events().filter { SportsHybridDiscovery.isDeviceEventId(it.id) }.all { it.channels.isEmpty() })
            assertEquals(4, r.events().size)
            r.store.refresh()
            assertEquals("no burst", 1, r.backend.requests.size)
            r.now += minute; r.store.refresh()
            assertEquals(afterAMinute, r.backend.requests.size)
        }
        val slow = Rig(goldenAnswer, timeoutMs = 50)
        slow.store.refresh()
        assertEquals(4, slow.events().size)
        assertTrue(slow.events().filter { SportsHybridDiscovery.isDeviceEventId(it.id) }.all { it.channels.isEmpty() })
        assertFalse((slow.store.state.value as SportsLiveState.Content).stale)
    }
}
