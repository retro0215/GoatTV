package tv.own.owntv.features.sports.live

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

/** Remote kill switch for the device-side live feed (backend SPORTS_DEVICE_FEED -> /sports/home `deviceFeed`). */
class SportsDeviceFeedRemoteTest {
    private var now = 1_000_000L

    @Before fun setUp() = SportsDeviceFeedRemote.reset { now }
    @After fun tearDown() = SportsDeviceFeedRemote.reset()

    private fun home(deviceFeed: String?): String =
        """{"generatedAt":"2026-12-06T08:00:00Z","cursor":"c1","leagues":[],"popular":[],"events":[]""" +
            (deviceFeed?.let { ""","deviceFeed":$it""" } ?: "") + "}"

    private fun on(issued: String = "2026-12-06T08:00:00Z", expires: String = "2026-12-06T08:02:00Z") =
        """{"enabled":true,"issuedAt":"$issued","expiresAt":"$expires"}"""

    private fun grant(body: String) = SportsApiParser.parseHome(body)!!.deviceFeed

    // ---- parsing: only an exact, unexpired, bounded "on" grant counts ---------------------------------

    @Test fun onlyAValidOnGrantParses() {
        assertEquals(SportsDeviceFeedGrant(2 * 60_000L), grant(home(on())))
        assertNull(grant(home(null)))                                          // missing (every server before the switch)
        assertNull(grant(home("""{"enabled":false}""")))                       // off (default)
        assertNull(grant(home(on().replace("true", "\"true\""))))              // not a boolean
        assertNull(grant(home(on().replace("true", "1"))))
        assertNull(grant(home("""{"enabled":true,"expiresAt":"2026-12-06T08:02:00Z"}"""))) // no issuedAt
        assertNull(grant(home("""{"enabled":true,"issuedAt":"2026-12-06T08:00:00Z"}""")))  // no expiry
        assertNull(grant(home(on(expires = "soon"))))                          // invalid expiry
        assertNull(grant(home(on(expires = "2026-12-06T07:59:00Z"))))         // already expired
        assertNull(grant(home(on(expires = "2026-12-06T08:06:00Z"))))         // longer than MAX_LIFETIME_MS (5 min)
        assertNull(grant(home(""""on"""")))                                     // not an object
    }

    @Test fun eventsAnswersCarryTheGrantToo() {
        val page = SportsApiParser.parseEventsPage("""{"cursor":"c2","events":[],"deviceFeed":${on()}}""")!!
        assertEquals(SportsDeviceFeedGrant(2 * 60_000L), page.deviceFeed)
        assertNull(SportsApiParser.parseEventsPage("""{"cursor":"c2","events":[]}""")!!.deviceFeed)
        assertNull(SportsApiParser.parseEventsPage("""{"cursor":"c2","events":[],"deviceFeed":{"enabled":false}}""")!!.deviceFeed)
    }

    @Test fun homeStillParsesWithoutTheField() {
        val p = SportsApiParser.parseHome(home(null))!!
        assertEquals("c1", p.cursor)
        assertNull(p.deviceFeed)
    }

    // ---- the switch: default off, expiry, monotonic clock, disable listeners ---------------------------

    @Test fun defaultIsOff() = assertFalse(SportsDeviceFeedRemote.allowed())

    @Test fun grantExpiresOnTheMonotonicClock() {
        SportsDeviceFeedRemote.update(SportsDeviceFeedGrant(2 * 60_000L))
        assertTrue(SportsDeviceFeedRemote.allowed())
        now += 2 * 60_000L - 1
        assertTrue(SportsDeviceFeedRemote.allowed())
        now += 1
        assertFalse(SportsDeviceFeedRemote.allowed()) // expired without any new answer -> OFF
    }

    @Test fun anOverlongGrantIsCapped() {
        SportsDeviceFeedRemote.update(SportsDeviceFeedGrant(24 * 3_600_000L))
        now += SportsDeviceFeedRemote.MAX_LIFETIME_MS
        assertFalse(SportsDeviceFeedRemote.allowed())
    }

    @Test fun offAnswerRevokesImmediatelyAndNotifiesOnce() {
        var cancels = 0
        SportsDeviceFeedRemote.onDisabled { cancels++ }
        SportsDeviceFeedRemote.update(SportsDeviceFeedGrant(2 * 60_000L))
        SportsDeviceFeedRemote.update(null)
        assertFalse(SportsDeviceFeedRemote.allowed())
        assertEquals(1, cancels)
        SportsDeviceFeedRemote.update(null) // already off: no second notification
        assertEquals(1, cancels)
    }

    @Test fun recorderTakesTheGrantFromEveryBackendAnswerAndKeepsItOnFailures() = runBlocking {
        val onHome = SportsApiParser.parseHome(home(on()))!!
        val onPage = SportsApiParser.parseEventsPage("""{"cursor":"c2","events":[],"deviceFeed":${on()}}""")!!
        val offPage = SportsApiParser.parseEventsPage("""{"cursor":"c3","events":[],"deviceFeed":{"enabled":false}}""")!!
        var nextHome: SportsApiResult<SportsHomePayload> = SportsApiResult.Success(onHome)
        var nextPage: SportsApiResult<SportsEventsPayload> = SportsApiResult.Success(onPage)
        val base = object : SportsApi {
            override suspend fun home() = nextHome
            override suspend fun eventsSince(cursor: String) = nextPage
            override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long) = nextPage
        }
        val api = DeviceFeedGrantRecorder(base)
        api.home()
        assertTrue(SportsDeviceFeedRemote.allowed())
        now += 90_000
        api.eventsSince("c1") // renewed by a delta answer
        now += 90_000
        assertTrue(SportsDeviceFeedRemote.allowed())
        nextPage = SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK)
        api.eventsSince("c2") // a failed answer keeps the grant only until it expires
        assertTrue(SportsDeviceFeedRemote.allowed())
        now += 30_000
        assertFalse(SportsDeviceFeedRemote.allowed())
        nextPage = SportsApiResult.Success(onPage)
        api.eventsForSport("basketball", 0, 1)
        assertTrue(SportsDeviceFeedRemote.allowed())
        nextPage = SportsApiResult.Success(offPage)
        api.eventsSince("c2")
        assertFalse(SportsDeviceFeedRemote.allowed())
        nextHome = SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK)
        api.home()
        assertFalse(SportsDeviceFeedRemote.allowed())
    }

    // ---- outstanding requests are cancelled -----------------------------------------------------------

    @Test fun cancelAllAbandonsARequestInFlight() = runBlocking {
        val started = java.util.concurrent.CountDownLatch(1)
        val shared = OkHttpClient.Builder().addInterceptor { chain ->
            started.countDown()
            val deadline = System.currentTimeMillis() + 5_000
            while (!chain.call().isCanceled() && System.currentTimeMillis() < deadline) Thread.sleep(10)
            throw IOException("Canceled")
        }.build()
        val transport = OkHttpEspnTransport(shared, OkHttpEspnTransport.userAgent("GoatTV", "test"), allowed = { true })
        val pending = async(Dispatchers.IO) { runCatching { transport.get("https://example.invalid/scoreboard") } }
        assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1, transport.inFlightCount)
        val t0 = System.currentTimeMillis()
        transport.cancelAll()
        assertTrue(pending.await().isFailure)
        assertTrue(System.currentTimeMillis() - t0 < 2_000)
        assertEquals(0, transport.inFlightCount)
    }

    // ---- wiring (source checks; the build gates are off in unit-test builds) ---------------------------

    @Test fun wiringGatesNetworkAndRealMatchOnTheGrantAndCancelsOnDisable() {
        val src = File("src/main/java/tv/own/owntv/features/sports/live/SportsFeedFlags.kt").readText()
        assertTrue(src.contains("fun network(): Boolean = networkBuild && overlay() && SportsDeviceFeedRemote.allowed()"))
        assertTrue(src.contains("(!networkBuild || fixtures() || SportsDeviceFeedRemote.allowed())")) // overlay itself
        assertTrue(src.contains("((matchBuild && SportsDeviceFeedRemote.allowed()) || fixtures())"))
        assertTrue(src.contains("val granted = DeviceFeedGrantRecorder(base)"))
        assertTrue(src.contains("SportsDeviceFeedRemote.onDisabled(transport::cancelAll)"))
        // every customer build returns the plain backend API before any of this
        assertTrue(src.indexOf("if (!SportsFeedFlags.overlayBuild) return base") < src.indexOf("DeviceFeedGrantRecorder(base)"))
    }
}
