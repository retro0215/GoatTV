package tv.own.owntv.features.sports.live

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * On-demand device Game Center: [EspnSummaryClient] (cache, shared budget, refusal, withdrawal) and
 * [DeviceSummaryGameCenterSource] (backend snapshot or device summary, never older over newer).
 */
class EspnGameCenterTest {
    private var now = java.time.Instant.parse("2026-12-06T20:00:00Z").toEpochMilli()
    private val evt = "evt_0123456789abcdef0123"
    private val dev = "dev_0123456789abcdef0123"

    private fun saved(league: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/summary_${league}_final.json")) { league }.readText()

    private fun withState(state: String, name: String): String {
        val j = JSONObject(saved("nba"))
        j.getJSONObject("header").getJSONArray("competitions").getJSONObject(0).getJSONObject("status").getJSONObject("type")
            .put("state", state).put("name", name)
        return j.toString()
    }

    private class Espn(var code: Int = 200, var retryAfter: Long? = null, var body: () -> String) : EspnTransport {
        val urls = mutableListOf<String>()
        override suspend fun get(url: String): EspnHttpResponse { urls += url; return EspnHttpResponse(code, retryAfter, body()) }
    }

    private var allowed = true
    private val ref = SportsEspnRefs.Ref("nba", "401909452", NativeMatchState.POST, now - 3 * 3_600_000L)

    /** Every token wait the client makes, in ms (virtual: it only moves [now]). */
    private val waits = mutableListOf<Long>()
    /** Runs at each virtual wait step (a scoreboard trying to take a token meanwhile). */
    private var duringWait: () -> Unit = {}

    private fun client(t: EspnTransport, access: EspnAccess = EspnAccess(EspnRequestBudget(6, 3))) =
        EspnSummaryClient(t, access, { allowed }, { now }, settle = {}, sleep = { ms -> waits += ms; now += ms; duringWait() })

    @Before fun setUp() = SportsEspnRefs.clear()
    @After fun tearDown() = SportsEspnRefs.clear()

    // ---- the summary client ---------------------------------------------------------------------------------

    /**
     * WAS: a final summary was asked once and cached for the session. P1-a (owner 14 Dec 2026, backend parity
     * `finalConfirmMs`): it is asked ONCE more 90 min after the first final (ESPN completes box scores late), and an
     * open Game Center is told when; after that it is cached for the session.
     */
    @Test fun aFinalSummaryIsReCheckedOnce90MinutesLaterThenCachedForTheSession() = runBlocking {
        val t = Espn { saved("nba") }
        val c = client(t)
        val first = c.summary(ref, evt) as EspnSummaryClient.Result.Got
        assertEquals(EspnSummary.Phase.FINAL, first.summary.phase)
        assertEquals(listOf("https://site.api.espn.com/apis/site/v2/sports/basketball/nba/summary?event=401909452"), t.urls)
        assertEquals(90 * 60L, first.summary.dto.refreshAfterSeconds)
        now += 60 * 60_000L
        val cached = c.summary(ref, dev) as EspnSummaryClient.Result.Got // another GoatTV id for the same game
        assertEquals(1, t.urls.size)
        assertEquals(dev, cached.summary.dto.eventId)
        assertEquals(30 * 60L, cached.summary.dto.refreshAfterSeconds)
        now += 31 * 60_000L // 91 min after the first final: the one re-check
        val rechecked = c.summary(ref, evt) as EspnSummaryClient.Result.Got
        assertEquals(2, t.urls.size)
        assertEquals(null, rechecked.summary.dto.refreshAfterSeconds)
        now += 6 * 3_600_000L
        c.summary(ref, evt)
        assertEquals("never again this session", 2, t.urls.size)
    }

    @Test fun aLiveSummaryIsReusedBrieflyThenAskedAgain() = runBlocking {
        val t = Espn { withState("in", "STATUS_IN_PROGRESS") }
        val c = client(t)
        val live = ref.copy(state = NativeMatchState.IN)
        c.summary(live, evt)
        now += 10_000
        c.summary(live, evt)
        assertEquals(1, t.urls.size)
        now += 20_000 // 30 s: the Game Center's live refresh
        c.summary(live, evt)
        assertEquals(2, t.urls.size)
    }

    @Test fun aPreGameSummaryIsAskedAgainOnceTheScoreboardSaysLive() = runBlocking {
        var body = withState("pre", "STATUS_SCHEDULED")
        val t = Espn { body }
        val c = client(t)
        c.summary(ref.copy(state = NativeMatchState.PRE), evt)
        now += 60_000
        c.summary(ref.copy(state = NativeMatchState.PRE), evt)
        assertEquals(1, t.urls.size) // pre-game: reused for 10 minutes
        body = withState("in", "STATUS_IN_PROGRESS")
        val got = c.summary(ref.copy(state = NativeMatchState.IN), evt) as EspnSummaryClient.Result.Got
        assertEquals(2, t.urls.size)
        assertEquals(EspnSummary.Phase.LIVE, got.summary.phase)
    }

    @Test fun anOlderAnswerNeverReplacesANewerSummary() = runBlocking {
        var body = withState("in", "STATUS_IN_PROGRESS")
        val t = Espn { body }
        val c = client(t)
        val live = ref.copy(state = NativeMatchState.IN)
        c.summary(live, evt)
        now += 30_000
        body = withState("pre", "STATUS_SCHEDULED") // a lagging cache answer
        val got = c.summary(live, evt) as EspnSummaryClient.Result.Got
        assertEquals(EspnSummary.Phase.LIVE, got.summary.phase)
    }

    /**
     * WAS: with the burst spent by the scoreboard the summary got nothing ("summary nfl none: budget") and the Game
     * Center asked again 30 s later. Game Stats priority (owner 14 Dec 2026): it waits for the NEXT token (one every
     * 10 s at 6 a minute) and gets it; the total stays within the shared budget.
     */
    @Test fun summariesShareTheSixPerMinuteBudgetWithTheScoreboard() = runBlocking {
        val access = EspnAccess(EspnRequestBudget(6, 3))
        val t = Espn { saved("nba") }
        val c = client(t, access)
        val start = now
        repeat(3) { assertTrue(access.budget.tryTake(now)) } // the scoreboard spent the burst
        assertTrue(c.summary(ref, evt) is EspnSummaryClient.Result.Got)
        assertEquals(1, t.urls.size)
        assertTrue("served when the next token freed: ${now - start} ms", now - start <= 10_000)
        assertFalse(access.budget.tryTake(now)) // nothing beyond the budget was spent
    }

    @Test fun aViewerRequestedSummaryGoesFirstWhileTheScoreboardYieldsEveryToken() = runBlocking {
        val access = EspnAccess(EspnRequestBudget(6, 3))
        val t = Espn { withState("in", "STATUS_IN_PROGRESS") }
        val c = client(t, access)
        // Routine scoreboard traffic drained the bucket (its own keep rules, during the first load).
        while (access.budget.tryTake(now, keep = access.scoreboardKeep(now, loading = true))) Unit
        var scoreboardTook = 0
        var sawPending = false
        duringWait = {
            sawPending = sawPending || access.interactivePending
            // the scoreboard keeps trying every wait step: it must defer while the summary waits
            if (access.budget.tryTake(now, keep = access.scoreboardKeep(now, loading = true))) scoreboardTook++
        }
        val start = now
        val got = c.summary(ref.copy(state = NativeMatchState.IN), evt)
        assertTrue(got is EspnSummaryClient.Result.Got)
        assertEquals(1, t.urls.size)
        assertTrue(sawPending)
        assertEquals("scoreboard deferred while the summary waited", 0, scoreboardTook)
        assertTrue("within one token interval: ${now - start} ms", now - start <= 10_000)
        assertFalse(access.interactivePending) // the scoreboard is free again
    }

    @Test fun theScoreboardLeavesAReservedTokenSoASummaryNeedsNoWait() = runBlocking {
        val access = EspnAccess(EspnRequestBudget(6, 3))
        val t = Espn { saved("nba") }
        val c = client(t, access)
        var scoreboard = 0
        // After today's first answers the scheduled scoreboard keeps INTERACTIVE_RESERVE for summaries.
        while (access.budget.tryTake(now, keep = access.scoreboardKeep(now, reserve = EspnAccess.INTERACTIVE_RESERVE))) scoreboard++
        assertEquals(2, scoreboard)
        assertTrue(c.summary(ref, evt) is EspnSummaryClient.Result.Got)
        assertTrue("no wait: $waits", waits.isEmpty())
    }

    @Test fun theReserveNeverStopsTheScoreboardAtARemoteBurstOfOne() {
        val access = EspnAccess(EspnRequestBudget(6, 3, limits = { 6 to 1 }))
        assertEquals(0, access.scoreboardKeep(now, reserve = EspnAccess.INTERACTIVE_RESERVE))
        access.detailWanted(now)
        assertEquals(0, access.scoreboardKeep(now))
        assertTrue(access.budget.tryTake(now, keep = access.scoreboardKeep(now, reserve = 1)))
    }

    @Test fun aTokenTooFarAwayIsNotWaitedForButAskedAgainWhenItFrees() = runBlocking {
        val access = EspnAccess(EspnRequestBudget(6, 3, limits = { 2 to 1 })) // remotely lowered: one token per 30 s
        val t = Espn { saved("nba") }
        val c = client(t, access)
        assertTrue(access.budget.tryTake(now))
        assertEquals(EspnSummaryClient.Result.None, c.summary(ref, evt))
        assertTrue("no long wait: $waits", waits.sum() <= EspnSummaryClient.MAX_TOKEN_WAIT_MS)
        val retry = c.retryInMs()!!
        assertTrue("retry when the token frees, not a fixed 30 s: $retry", retry in 1_000L..30_000L)
        assertFalse(access.interactivePending)
        now += retry
        assertTrue(c.summary(ref, evt) is EspnSummaryClient.Result.Got)
    }

    @Test fun backingOffOrRefusedMeansNoRetrySoon() = runBlocking {
        val access = EspnAccess(EspnRequestBudget(6, 3))
        val c = client(Espn(code = 429, retryAfter = 600) { "" }, access)
        c.summary(ref, evt)
        assertNull(c.retryInMs())
    }

    @Test fun theLastSummaryIsShownAtOnceWhileAFreshOneIsAsked() = runBlocking {
        val t = Espn { withState("in", "STATUS_IN_PROGRESS") }
        val live = ref.copy(state = NativeMatchState.IN)
        val src = DeviceSummaryGameCenterSource(Backend(GameCenterFetch.Failed()), client(t), { true }, { live }, { now })
        assertNull("nothing held yet", src.cached(dev))
        src.fetch(dev)
        assertEquals(1, t.urls.size)
        now += 60_000 // past the 25 s live reuse: a fetch would ask again ...
        val held = src.cached(dev)!! // ... but the held summary shows at once, with no request
        assertEquals(1, t.urls.size)
        assertEquals(dev, held.eventId)
        assertEquals(GameCenterPhase.LIVE, held.phase)
        assertTrue(held.fromDevice)
        assertFalse(held.stale)
        now += 60_000
        assertTrue("an older live summary is marked possibly delayed", src.cached(dev)!!.stale)
        allowed = false
        assertNull("never once the grant is off", src.cached(dev))
    }

    @Test fun aHeldSummaryOfAnEarlierStateIsNotShown() = runBlocking {
        val t = Espn { withState("pre", "STATUS_SCHEDULED") }
        var r = ref.copy(state = NativeMatchState.PRE)
        val src = DeviceSummaryGameCenterSource(Backend(GameCenterFetch.Failed()), client(t), { true }, { r }, { now })
        src.fetch(dev)
        assertTrue(src.cached(dev) != null)
        r = ref.copy(state = NativeMatchState.IN) // the scoreboard now says live
        assertNull(src.cached(dev))
    }

    @Test fun anOpenGameCenterIsLeftATokenButTheScoreboardIsNeverStarved() = runBlocking {
        val access = EspnAccess(EspnRequestBudget(6, 3))
        val t = Espn { withState("in", "STATUS_IN_PROGRESS") }
        val c = client(t, access)
        val live = ref.copy(state = NativeMatchState.IN)
        var scoreboard = 0
        var summaries = 0
        repeat(60) { // 10 minutes: the Game Center refreshes every 30 s, the scoreboard tries every 10 s
            if (it % 3 == 0) { val before = t.urls.size; c.summary(live, evt); summaries += t.urls.size - before }
            if (access.budget.tryTake(now, keep = access.scoreboardKeep(now))) scoreboard++
            now += 10_000
        }
        assertEquals(20, summaries) // every live refresh got its request
        assertTrue("scoreboard kept polling: $scoreboard", scoreboard >= 30)
        assertTrue(scoreboard + summaries <= 3 + 60) // never above 6 a minute
    }

    @Test fun refusalStopsSummariesAndTheScoreboardAlike() = runBlocking {
        val access = EspnAccess(EspnRequestBudget(6, 3))
        val t = Espn(code = 403) { "" }
        val c = client(t, access)
        assertEquals(EspnSummaryClient.Result.None, c.summary(ref, evt))
        assertTrue(access.refused)
        now += 3_600_000L
        c.summary(ref, evt)
        assertEquals(1, t.urls.size)
        val board = Espn { "{\"events\":[]}" }
        val feed = EspnSportsStatusFeed(board, { true }, { now }, access = access)
        runCatching { feed.matches(setOf("nba"), now - 3_600_000L, now + 3_600_000L) }
        assertTrue(board.urls.isEmpty())
        assertTrue(feed.refused)
    }

    @Test fun rateLimitBacksOffEveryDeviceRequest() = runBlocking {
        val access = EspnAccess(EspnRequestBudget(6, 3))
        val t = Espn(code = 429, retryAfter = 600) { "" }
        val c = client(t, access)
        c.summary(ref, evt)
        assertTrue(access.blocked(now))
        now += 9 * 60_000L
        c.summary(ref, evt)
        assertEquals(1, t.urls.size)
        now += 2 * 60_000L
        t.code = 200; t.body = { saved("nba") }
        assertTrue(c.summary(ref, evt) is EspnSummaryClient.Result.Got)
    }

    @Test fun authorizationWithdrawnMeansNoRequestAndNoKeptSummary() = runBlocking {
        val t = Espn { saved("nba") }
        val c = client(t)
        c.summary(ref, evt)
        allowed = false
        assertEquals(EspnSummaryClient.Result.None, c.summary(ref, evt))
        allowed = true
        c.summary(ref, evt)
        assertEquals(2, t.urls.size) // the cached final was dropped while off
    }

    // ---- backend snapshot or device summary ---------------------------------------------------------------

    private class Backend(var answer: GameCenterFetch) : GameCenterDetailSource {
        var calls = 0
        override suspend fun fetch(eventId: String): GameCenterFetch { calls++; return answer }
    }

    private fun backendDetail(phase: GameCenterPhase?, stale: Boolean = false, availability: GameCenterAvailability = GameCenterAvailability.AVAILABLE) =
        GameCenterFetch.Loaded(GameCenterDetail(evt, availability, stale = stale, phase = phase, teamStats = listOf(GameCenterTeamStat("k", "K", "1", "2"))))

    private fun source(b: GameCenterDetailSource, t: EspnTransport, enabled: Boolean = true, refFor: SportsEspnRefs.Ref? = ref) =
        DeviceSummaryGameCenterSource(b, client(t), { enabled }, { refFor }, { now })

    @Test fun aGoodBackendSnapshotIsKeptAndESPNIsNotAsked() = runBlocking {
        val b = Backend(backendDetail(GameCenterPhase.FINAL))
        val t = Espn { saved("nba") }
        assertEquals(b.answer, source(b, t).fetch(evt))
        assertTrue(t.urls.isEmpty())
    }

    @Test fun pendingStaleOrBehindBackendSnapshotsUseTheDeviceSummary() = runBlocking {
        for (answer in listOf(
            backendDetail(null, availability = GameCenterAvailability.PENDING),
            backendDetail(GameCenterPhase.FINAL, stale = true),
            backendDetail(GameCenterPhase.UPCOMING), // NFL/NCAAF case: stale PREGAME snapshot of a finished game
            backendDetail(null, availability = GameCenterAvailability.UNAVAILABLE),
            GameCenterFetch.Failed(),
        )) {
            val t = Espn { saved("nba") }
            val got = source(Backend(answer), t).fetch(evt) as GameCenterFetch.Loaded
            assertEquals("$answer", 1, t.urls.size)
            assertEquals(GameCenterPhase.FINAL, got.detail.phase)
            assertTrue(got.detail.playerGroups.isNotEmpty() && got.detail.leaders.isNotEmpty())
            assertEquals(evt, got.detail.eventId)
            assertTrue("device summary data is marked as such", got.detail.fromDevice)
        }
    }

    @Test fun aDiscoveredGameUsesTheDeviceSummaryWithoutAskingTheBackend() = runBlocking {
        val b = Backend(backendDetail(GameCenterPhase.FINAL))
        val t = Espn { saved("nba") }
        val got = source(b, t).fetch(dev) as GameCenterFetch.Loaded
        assertEquals(0, b.calls)
        assertEquals(dev, got.detail.eventId)
        assertEquals(GameCenterAvailability.AVAILABLE, got.detail.availability)
        assertTrue(got.detail.fromDevice)
    }

    @Test fun whenNoSummaryCanBeHadTheBackendAnswerStands() = runBlocking {
        val pending = backendDetail(null, availability = GameCenterAvailability.PENDING)
        val t = Espn(code = 500) { "" }
        // Not refused, not backing off: the backend answer stands and the device asks again in 30 s.
        assertEquals(GameCenterFetch.Loaded(pending.detail.copy(refreshAfterMs = 30_000L)), source(Backend(pending), t).fetch(evt))
        assertTrue(source(Backend(pending), Espn(code = 500) { "" }).fetch(dev) is GameCenterFetch.Failed)
    }

    @Test fun aBudgetShortSummaryIsAskedAgainWhenATokenFreesNotOnTheBackendsSchedule() = runBlocking {
        // Device check 6 Dec: a stale PREGAME snapshot of a live game carried a 120 s hint, so the device summary
        // waited two minutes after a budget miss; a final's snapshot without a hint was never asked again.
        // WAS: asked again in 30 s. Game Stats priority (14 Dec): when no token came in time (here the clock stands
        // still), asked again when the next token frees (10 s at 6 a minute).
        val access = EspnAccess(EspnRequestBudget(6, 3))
        val t = Espn { saved("nba") }
        for (hint in listOf(120_000L, null)) {
            val behind = GameCenterFetch.Loaded(GameCenterDetail(evt, GameCenterAvailability.AVAILABLE, phase = GameCenterPhase.UPCOMING, refreshAfterMs = hint))
            repeat(3) { access.budget.tryTake(now) } // the scoreboard spent the burst
            val frozen = EspnSummaryClient(t, access, { allowed }, { now }, settle = {}, sleep = {})
            val s = DeviceSummaryGameCenterSource(Backend(behind), frozen, { true }, { ref }, { now })
            val got = s.fetch(evt) as GameCenterFetch.Loaded
            assertEquals(GameCenterPhase.UPCOMING, got.detail.phase)
            assertEquals(10_000L, got.detail.refreshAfterMs)
        }
        assertTrue(t.urls.isEmpty())
    }

    @Test fun afterARefusalTheBackendScheduleIsKept() = runBlocking {
        val access = EspnAccess(EspnRequestBudget(6, 3))
        access.onStatus(403, null, now, EspnSportsStatusFeed.MIN_BACKOFF_MS)
        val behind = GameCenterFetch.Loaded(GameCenterDetail(evt, GameCenterAvailability.AVAILABLE, phase = GameCenterPhase.UPCOMING, refreshAfterMs = 120_000L))
        val t = Espn { saved("nba") }
        val got = DeviceSummaryGameCenterSource(Backend(behind), client(t, access), { true }, { ref }, { now }).fetch(evt) as GameCenterFetch.Loaded
        assertEquals(120_000L, got.detail.refreshAfterMs)
        assertTrue(t.urls.isEmpty())
    }

    @Test fun aCardOnlyPassedOverSpendsNoRequestAndNoToken() = runBlocking {
        val access = EspnAccess(EspnRequestBudget(6, 3))
        val t = Espn { saved("nba") }
        val c = EspnSummaryClient(t, access, { true }, { now }, settle = { kotlinx.coroutines.delay(60_000) })
        val job = launch { c.summary(ref, evt) }
        kotlinx.coroutines.yield()
        job.cancelAndJoin() // focus moved on during the settle
        assertTrue(t.urls.isEmpty())
        assertEquals(0, c.requests)
        repeat(3) { assertTrue(access.budget.tryTake(now)) } // the whole burst is still there
        // and a Game Center that stays open is asked as usual
        val open = EspnSummaryClient(t, EspnAccess(EspnRequestBudget(6, 3)), { true }, { now }, settle = {})
        assertTrue(open.summary(ref, evt) is EspnSummaryClient.Result.Got)
    }

    @Test fun withoutTheGrantOrAPairedGameItIsExactlyTheBackend() = runBlocking {
        val pending = backendDetail(null, availability = GameCenterAvailability.PENDING)
        val t = Espn { saved("nba") }
        assertSame(pending, source(Backend(pending), t, enabled = false).fetch(evt))
        assertSame(pending, source(Backend(pending), t, refFor = null).fetch(evt))
        assertSame(pending, source(Backend(pending), t, refFor = ref.copy(leagueId = "ncaaw")).fetch(evt)) // WAS "epl" (14 Dec 2026: soccer is on the device feed now); an unmapped league keeps the check
        assertTrue(t.urls.isEmpty())
    }

    @Test fun aLiveSummaryThatCouldNotBeRefreshedIsMarkedDelayed() = runBlocking {
        val access = EspnAccess(EspnRequestBudget(6, 3))
        val t = Espn { withState("in", "STATUS_IN_PROGRESS") }
        val s = DeviceSummaryGameCenterSource(Backend(GameCenterFetch.Failed()), EspnSummaryClient(t, access, { true }, { now }, settle = {}, sleep = {}), { true },
            { ref.copy(state = NativeMatchState.IN) }, { now })
        assertFalse((s.fetch(evt) as GameCenterFetch.Loaded).detail.stale)
        now += 100_000
        repeat(3) { access.budget.tryTake(now) } // budget spent elsewhere (and no token frees: the clock stands still)
        val late = s.fetch(evt) as GameCenterFetch.Loaded
        assertEquals(1, t.urls.size)
        assertTrue(late.detail.stale)
        // WAS 30 s: asked again when the next token frees (10 s at 6 a minute)
        assertEquals(10_000L, late.detail.refreshAfterMs)
    }

    // ---- which ESPN game an event is ------------------------------------------------------------------------

    @Test fun refsAreRecordedBoundedAndCleared() {
        val m = NativeSportsMatch("401909452", "nba", now, NativeMatchState.IN, "Q3", NativeCompetitor("Detroit Pistons", "Pistons", "DET", "70"),
            NativeCompetitor("Boston Celtics", "Celtics", "BOS", "80"), now)
        SportsEspnRefs.record(evt, m)
        assertEquals(SportsEspnRefs.Ref("nba", "401909452", NativeMatchState.IN, now), SportsEspnRefs.get(evt))
        SportsEspnRefs.record(dev, m.copy(leagueSlug = "womens-college-basketball")) // not a supported league: ignored (WAS "eng.1")
        assertNull(SportsEspnRefs.get(dev))
        repeat(700) { SportsEspnRefs.record("evt_$it", m) }
        assertNull(SportsEspnRefs.get(evt)) // oldest dropped
        SportsEspnRefs.clear()
        assertNull(SportsEspnRefs.get("evt_699"))
    }

    @Test fun wiringSharesOneAccessAndWrapsGameCenterOnlyInTheNetworkBuild() {
        val flags = File("src/main/java/tv/own/owntv/features/sports/live/SportsFeedFlags.kt").let { if (it.exists()) it else File("app/" + it.path) }.readText()
        assertTrue(flags.contains("val access = EspnAccess(budget = EspnRequestBudget(perMinute = 6, burst = 3, limits = ::remoteLimits))"))
        assertTrue(flags.contains("access = e.access,"))
        assertTrue(flags.contains("transport, access, networkAllowed = SportsFeedFlags::network,"))
        assertTrue(flags.contains("if (!SportsFeedFlags.networkBuild) production"))
        assertTrue(flags.contains("SportsDeviceFeedRemote.onDisabled { SportsEspnRefs.clear(); summaries.clear() }"))
        // ESPN refs are recorded only in the network build (the same callback also feeds the GoatTV Test SportsTrace).
        assertTrue(flags.contains("onRef = { id, m ->\n                if (SportsFeedFlags.networkBuild) SportsEspnRefs.record(id, m)\n"))
        val di = File("src/main/java/tv/own/owntv/di/DataModule.kt").let { if (it.exists()) it else File("app/" + it.path) }.readText()
        assertTrue(di.contains("production = tv.own.owntv.features.sports.live.SportsFeedWiring.gameCenter("))
    }
}
