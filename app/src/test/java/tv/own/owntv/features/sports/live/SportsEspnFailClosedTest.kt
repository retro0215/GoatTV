package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sports parity ESPN safety (owner, 13 Dec 2026): all four brands build the device layer in, and EVERY build makes
 * ZERO ESPN requests unless the backend grant for its brand is currently valid. Runs in every brand's unit tests
 * (GoatTV, AllAccess, 5Star Ultra, Supreme TV, GoatTV Test). No network: the "ESPN" side is an OkHttp interceptor
 * that only counts what would have gone out.
 */
class SportsEspnFailClosedTest {
    private var now = 1_000_000L
    private val wire = AtomicInteger(0)

    /** The real transport over a client whose only "network" is a counter. */
    private fun transport(): OkHttpEspnTransport {
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            wire.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{\"events\":[]}".toResponseBody("application/json".toMediaType())).build()
        }).build()
        // Exactly the production wiring: the transport's last check is SportsFeedFlags.network().
        return OkHttpEspnTransport(client, OkHttpEspnTransport.userAgent("Brand", "test"), allowed = SportsFeedFlags::network)
    }

    private val url = EspnScoreboard.url(EspnScoreboard.pathFor("nba")!!, java.time.LocalDate.of(2026, 12, 13))

    private fun attempt(t: OkHttpEspnTransport): Boolean = runBlocking {
        try { t.get(url); true } catch (_: IOException) { false }
    }

    private fun grant(lifetimeMs: Long = 120_000L) = SportsDeviceFeedGrant(lifetimeMs)

    @Before fun setUp() {
        SportsDeviceFeedRemote.reset { now }
        SportsFeedFlags.switch = null
    }

    @After fun tearDown() {
        SportsDeviceFeedRemote.reset()
    }

    @Test fun everyBrandAsksForItsOwnGrantAndHasTheLayerBuiltIn() {
        val brand = SportsChannelFeature.BRAND
        assertEquals(tv.own.owntv.BuildConfig.SPORTS_CHANNEL_BRAND, brand)
        assertTrue(brand in setOf("goat", "allaccess", "fivestar", "supreme"))
        // The grant request is the brand's own (the backend decides per brand: SPORTS_DEVICE_FEED_BRANDS).
        assertTrue(Regex("[?&]brand=$brand(&|$)").containsMatchIn(SportsApiClient.homePath(brand)))
        assertTrue(Regex("[?&]brand=$brand(&|$)").containsMatchIn(SportsApiClient.sincePath("c", brand)))
        assertTrue(SportsFeedFlags.networkBuild)
    }

    @Test fun noGrantMeansNoEspnRequest() {
        assertFalse(SportsFeedFlags.network())
        val t = transport()
        assertFalse(attempt(t))
        assertEquals(0, wire.get())
    }

    @Test fun aValidGrantAllowsRequestsAndOnlyThen() {
        SportsDeviceFeedRemote.update(grant())
        assertTrue(SportsFeedFlags.network())
        assertTrue(attempt(transport()))
        assertEquals(1, wire.get())
    }

    @Test fun anExpiredGrantMeansNoEspnRequest() {
        SportsDeviceFeedRemote.update(grant(120_000L))
        now += 120_000L // lifetime over (monotonic device clock)
        assertFalse(SportsFeedFlags.network())
        assertFalse(attempt(transport()))
        assertEquals(0, wire.get())
    }

    @Test fun anOffAnswerWithdrawsAtOnce() {
        SportsDeviceFeedRemote.update(grant())
        var disabled = 0
        SportsDeviceFeedRemote.onDisabled { disabled++ }
        SportsDeviceFeedRemote.update(SportsApiParser.parseDeviceFeed(JSONObject("""{"deviceFeed":{"enabled":false}}""")))
        assertEquals(1, disabled)
        assertFalse(SportsFeedFlags.network())
        assertFalse(attempt(transport()))
        assertEquals(0, wire.get())
    }

    @Test fun anUnreachableBackendNeverGrantsOrExtends() = runBlocking {
        var answer: SportsApiResult<SportsHomePayload> = SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK)
        val base = object : SportsApi {
            override suspend fun home() = answer
            override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> = SportsApiResult.Unavailable(SportsApiResult.Reason.SERVER)
            override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> =
                SportsApiResult.Unavailable(SportsApiResult.Reason.NOT_JSON)
        }
        val api = DeviceFeedGrantRecorder(base)
        api.home(); api.eventsSince("c"); api.eventsForSport("soccer", 0, 1)
        assertFalse(SportsFeedFlags.network())
        // A grant once, then the backend goes away: the grant is not extended and lapses on schedule.
        answer = SportsApiResult.Success(SportsHomePayload(0, "c", emptyList(), emptyList(), emptyList(), grant()))
        api.home()
        assertTrue(SportsFeedFlags.network())
        answer = SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK)
        now += 60_000L
        api.home(); api.eventsSince("c")
        assertTrue(SportsDeviceFeedRemote.remainingMs() <= 60_000L)
        now += 60_000L
        assertFalse(SportsFeedFlags.network())
        assertFalse(attempt(transport()))
        assertEquals(0, wire.get())
    }

    @Test fun invalidGrantAnswersAreOff() {
        val invalid = listOf(
            """{}""",
            """{"deviceFeed":null}""",
            """{"deviceFeed":{"enabled":"true","issuedAt":"2026-12-13T10:00:00Z","expiresAt":"2026-12-13T10:02:00Z"}}""",
            """{"deviceFeed":{"enabled":true,"issuedAt":"2026-12-13T10:00:00Z"}}""",
            """{"deviceFeed":{"enabled":true,"issuedAt":"2026-12-13T10:02:00Z","expiresAt":"2026-12-13T10:00:00Z"}}""",
            """{"deviceFeed":{"enabled":true,"issuedAt":"2026-12-13T10:00:00Z","expiresAt":"2026-12-13T11:00:00Z"}}""", // > 5 min
            """{"deviceFeed":{"enabled":true,"issuedAt":"garbage","expiresAt":"2026-12-13T10:02:00Z"}}""",
        )
        for (body in invalid) {
            assertNull(body, SportsApiParser.parseDeviceFeed(JSONObject(body)))
            SportsDeviceFeedRemote.update(SportsApiParser.parseDeviceFeed(JSONObject(body)))
            assertFalse(body, SportsFeedFlags.network())
        }
        // A whole answer that is not the expected JSON is not a Success at all: nothing is recorded.
        assertTrue(SportsApiClient.interpret(200, "text/html", null, "<html>", SportsApiParser::parseHome) !is SportsApiResult.Success)
        assertFalse(attempt(transport()))
        assertEquals(0, wire.get())
    }

    @Test fun theScoreboardFeedAsksNothingWithoutTheGrant() = runBlocking {
        val calls = AtomicInteger(0)
        val counting = EspnTransport { calls.incrementAndGet(); EspnHttpResponse(200, null, "{\"events\":[]}") }
        val feed = EspnSportsStatusFeed(counting, networkAllowed = SportsFeedFlags::network, clock = { System.currentTimeMillis() })
        val t = System.currentTimeMillis()
        assertEquals(emptyList<NativeSportsMatch>(), feed.matches(setOf("nba", "nfl", "nhl"), t - 3_600_000L, t + 3_600_000L))
        assertEquals(0, calls.get())
        // Sanity: the same feed does ask once a grant is in force.
        SportsDeviceFeedRemote.update(grant())
        runCatching { feed.matches(setOf("nba"), t - 3_600_000L, t + 3_600_000L) }
        assertTrue(calls.get() > 0)
    }

    @Test fun gameCenterSummariesAskNothingWithoutTheGrant() = runBlocking {
        val calls = AtomicInteger(0)
        val counting = EspnTransport { calls.incrementAndGet(); EspnHttpResponse(200, null, "{}") }
        val client = EspnSummaryClient(counting, EspnAccess(EspnRequestBudget.Unlimited), networkAllowed = SportsFeedFlags::network, settle = {})
        val ref = SportsEspnRefs.Ref(leagueId = "nba", providerEventId = "401", state = NativeMatchState.IN, startTimeMs = now)
        assertEquals(EspnSummaryClient.Result.None, client.summary(ref, "evt_0123456789abcdef0123"))
        assertEquals(0, calls.get())
        assertEquals(0, client.requests)
    }

    @Test fun everyEspnCallSiteGoesThroughTheGatedTransport() {
        val dir = File("src/main/java/tv/own/owntv/features/sports/live")
        val sources = dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.name to it.readText() }
        // The ESPN host appears in exactly one URL builder (summaries reuse its base); nothing else in the app names it.
        val hostUsers = File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" && it.readText().contains("espn.com") }.map { it.name }.toSet()
        assertEquals(setOf("EspnScoreboard.kt"), hostUsers)
        // The only network transport is OkHttpEspnTransport, built once, with the grant as its last check.
        val flags = sources.getValue("SportsFeedFlags.kt")
        assertEquals(1, Regex("OkHttpEspnTransport\\(").findAll(flags).count())
        assertTrue(flags.contains("allowed = SportsFeedFlags::network"))
        assertTrue(flags.contains("fun network(): Boolean = networkBuild && overlay() && SportsDeviceFeedRemote.allowed()"))
        assertTrue(sources.getValue("EspnSportsStatusFeed.kt").contains("if (!allowed()) throw IOException(\"device feed not granted\") // no call is created"))
        assertEquals(1, sources.values.sumOf { Regex("OkHttpEspnTransport\\(").findAll(it).count() } - 1) // declaration + the one construction
    }
}
