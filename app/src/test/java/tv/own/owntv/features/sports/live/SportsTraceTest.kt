package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.BuildConfig

/** GoatTV Test per-event Sports trace (tag SportsTrace): content, decisions, and the customer-build gate. Offline only. */
class SportsTraceTest {

    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()
    private val kickoff = ms("2026-12-14T01:20:00Z")
    private val now = kickoff + 50 * 60_000L
    private val secret = SportsChannelRef("c1", "998877", "nbc.us", "NBC", "USA | NBC", "https://logos.example/nbc.png", "nbc", 95, "network_exact")

    private val bills = SportsTeam("nfl.buf", "Buffalo Bills", "Bills", "BUF", "https://logos.example/buf.png", null)
    private val packers = SportsTeam("nfl.gb", "Green Bay Packers", "Packers", "GB", null, null)
    private val stale = SportsEvent(
        "evt_3f5bb18dc4ef522f3c24", "nfl", null, bills, packers, ms("2026-12-14T08:57:00Z"), SportsEventStatus.SCHEDULED, null, null, 60,
        emptyList(), now - 3_600_000L, channels = listOf(secret),
    )
    private val espn = NativeSportsMatch(
        "401772900", "nfl", kickoff, NativeMatchState.IN, "2nd 5:00",
        NativeCompetitor("Green Bay Packers", "Packers", "GB", "7"), NativeCompetitor("Buffalo Bills", "Bills", "BUF", "10"), now,
    )

    /** The real Bills @ Packers case through the decorator: the trace says paired-with ESPN, and the left-out feed copy why. */
    @Test fun linesCarryTheReconciliationDecision() = runBlocking {
        val refs = HashMap<String, String>()
        val paired = HashSet<String>()
        var dropped: List<SportsDroppedGame> = emptyList()
        val api = object : SportsApi {
            override suspend fun home() = SportsApiResult.Success(SportsHomePayload(0, "c", listOf(SportsLeague("nfl", "NFL", "NFL", 1, "football", "team")), emptyList(), listOf(stale)))
            override suspend fun eventsSince(cursor: String) = SportsApiResult.Success(SportsEventsPayload("c", emptyList()))
            override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long) = SportsApiResult.Success(SportsEventsPayload("c", emptyList()))
        }
        val feed = object : SportsStatusFeed {
            override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long) = listOf(espn)
        }
        val out = (api.withStatusOverlay(
            feed, enabled = { true }, clock = { now }, discover = { true },
            onRef = { id, m -> refs[id] = m.providerEventId },
            onDiscovery = { dropped = it },
            onPairing = { ids, pairs -> ids.forEach { if (it in pairs) paired += it else paired -= it } },
        ).home() as SportsApiResult.Success).value.events

        val lines = SportsTrace.lines(out, refs, paired, dropped) { "L$it" }
        assertEquals("slate events=1 dropped=1", lines[0])
        assertEquals(
            "event league=nfl espn=401772900 backend=evt_3f5bb18dc4ef522f3c24 away=nfl.buf home=nfl.gb startUtc=2026-12-14T01:20:00Z " +
                "local=\"L$kickoff\" status=LIVE score=10-7 clock=\"2nd 5:00\" source=backend decision=paired-with espn:401772900",
            lines[1],
        )
        assertTrue(lines[2], lines[2].startsWith("event league=nfl espn=401772900 backend=- away=BUF home=GB "))
        assertTrue(lines[2], lines[2].endsWith("source=device decision=dropped-as-duplicate-of evt_3f5bb18dc4ef522f3c24 (PAIRED)"))
        // No channel, stream or logo data, and no URL, ever.
        for (l in lines) {
            assertFalse(l, l.contains("998877")); assertFalse(l, l.contains("NBC")); assertFalse(l, l.contains("://")); assertFalse(l, l.contains("logos"))
        }
    }

    @Test fun deviceAndCatalogSources() {
        val device = SportsHybridDiscovery.toEvent(espn, "nfl")!!
        val catalog = stale.copy(id = "evt_cat0123456789abcdef0123", source = SportsEvent.SOURCE_CATALOG, timeSource = SportsEvent.TIME_SOURCE_LISTING)
        val lines = SportsTrace.lines(listOf(device, catalog), mapOf(device.id to "401772900"), emptySet(), emptyList()) { "x" }
        assertTrue(lines.any { it.contains("espn=401772900 backend=- away=BUF home=GB") && it.endsWith("source=device decision=shown") })
        assertTrue(lines.any { it.contains("backend=evt_cat0123456789abcdef0123") && it.contains("local=\"x (TV listing)\"") && it.endsWith("source=catalog decision=shown unpaired") })
    }

    /** Customer builds never log it: the build gate is ISOLATED_TEST_BUILD (tutorialTest only), checked first. */
    @Test fun customerBuildsNeverTrace() {
        // A customer-build check: the four brands' unit tests run it; the GoatTV Test variant (tracing allowed) skips it.
        org.junit.Assume.assumeFalse(BuildConfig.ISOLATED_TEST_BUILD)
        assertFalse(SportsTrace.enabled())
        assertFalse(SportsTrace.enabled(build = false))
        val src = java.io.File("src/main/java/tv/own/owntv/features/sports/live/SportsTrace.kt")
            .let { if (it.exists()) it else java.io.File("app/" + it.path) }.readText()
        assertTrue(src.contains("fun enabled(build: Boolean = BuildConfig.ISOLATED_TEST_BUILD): Boolean =\n        build && "))
        // Every public entry point checks the gate before doing anything.
        for (fn in listOf("fun ref(", "fun pairing(", "fun discovery(", "fun slate(")) {
            val body = src.substringAfter(fn).substringBefore("\n    }")
            assertTrue(fn, body.contains("enabled()"))
        }
    }
}
