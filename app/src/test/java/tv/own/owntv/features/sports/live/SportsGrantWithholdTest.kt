package tv.own.owntv.features.sports.live

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** GoatTV Test remote-disable switch: withholds the backend grant on one TV; can only deny, never grant. */
class SportsGrantWithholdTest {
    @After fun tearDown() {
        SportsDeviceFeedRemote.testWithhold = null
        SportsDeviceFeedRemote.testBackendDown = null
        SportsDeviceFeedRemote.withholdGate = tv.own.owntv.BuildConfig.SPORTS_FEED_FIXTURES
        SportsDeviceFeedRemote.reset()
    }

    @Test fun customerBuildsNeverWithhold() {
        SportsDeviceFeedRemote.testWithhold = { true }
        assertFalse(SportsDeviceFeedRemote.withheldForTest(gate = false))
    }

    @Test fun withholdingActsExactlyLikeARemoteOffAndLiftingItRestoresTheBackendGrant() {
        var now = 0L
        SportsDeviceFeedRemote.reset { now }
        var withhold = false
        SportsDeviceFeedRemote.testWithhold = { withhold }
        var disabled = 0
        var denied = 0
        SportsDeviceFeedRemote.onDisabled { disabled++ }
        SportsDeviceFeedRemote.onDenied { denied++ }
        val grant = SportsDeviceFeedGrant(120_000, SportsFeedConfig(perMinute = 4))
        SportsDeviceFeedRemote.update(grant)
        assertTrue(SportsDeviceFeedRemote.allowed())
        SportsDeviceFeedRemote.withholdGate = true // as in GoatTV Test
        withhold = true
        now += 1_000
        SportsDeviceFeedRemote.update(grant) // the backend still grants; this TV withholds it
        assertFalse(SportsDeviceFeedRemote.allowed())
        assertEquals(SportsFeedConfig.DEFAULT, SportsDeviceFeedRemote.config())
        assertEquals(1, disabled); assertEquals(1, denied)
        withhold = false
        SportsDeviceFeedRemote.update(grant)
        assertTrue(SportsDeviceFeedRemote.allowed())
    }

    @Test fun theBackendDownFaultFailsEveryRefreshWithoutTheNetworkAndOnlyInGoatTvTest() = kotlinx.coroutines.runBlocking {
        var calls = 0
        val base = object : SportsApi {
            override suspend fun home(): SportsApiResult<SportsHomePayload> { calls++; return SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK) }
            override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> { calls++; return SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK) }
            override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> { calls++; return SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK) }
        }
        val api = DeviceFeedGrantRecorder(base)
        SportsDeviceFeedRemote.testBackendDown = { true }
        SportsDeviceFeedRemote.withholdGate = false // customer builds: no effect
        api.eventsSince("c"); assertEquals(1, calls)
        SportsDeviceFeedRemote.withholdGate = true // GoatTV Test
        assertTrue(api.eventsSince("c") is SportsApiResult.Unavailable)
        assertTrue(api.home() is SportsApiResult.Unavailable)
        assertEquals(1, calls) // the network was not used
        SportsDeviceFeedRemote.testBackendDown = null
    }

    @Test fun itCanNeverGrant() {
        SportsDeviceFeedRemote.reset { 0L }
        SportsDeviceFeedRemote.testWithhold = { false }
        SportsDeviceFeedRemote.update(null)
        assertFalse(SportsDeviceFeedRemote.allowed())
        val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.exists() }
        val remote = File(src, "tv/own/owntv/features/sports/live/SportsDeviceFeedRemote.kt").readText()
        assertTrue(remote.contains("val grant = if (withheldForTest()) null else backendGrant"))
        assertTrue(remote.contains("internal var withholdGate: Boolean = BuildConfig.SPORTS_FEED_FIXTURES"))
        // installed only by the tutorialTest source set
        val mains = src.walkTopDown().filter { it.extension == "kt" }.map { it.readText() }
        assertFalse(mains.any { it.contains("testWithhold = {") || it.contains("testBackendDown = {") })
    }
}
