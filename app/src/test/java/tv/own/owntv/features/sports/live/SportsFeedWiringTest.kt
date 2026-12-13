package tv.own.owntv.features.sports.live

import tv.own.owntv.core.brand.BrandFeatureManifest
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * Wiring, flags, rollback and the "never uploaded / never shared" guarantees, plus the whole device path on
 * SAVED ESPN responses: feed → overlay/hybrid → store → presentation. No network.
 */
class SportsFeedWiringTest {

    private fun saved(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResource("sports/espn/$name.json")) { name }.readText()

    // ---- flags + wiring --------------------------------------------------------------------------

    @Test fun customerBuildsGetTheUnchangedBackendApi() {
        if (tv.own.owntv.BuildConfig.BUILD_TYPE == "tutorialTest" || tv.own.owntv.BuildConfig.SPORTS_CHANNEL_BRAND == "goat") {
            // GoatTV Test, and the GoatTV customer brand since the 4.6.3 activation: everything built in, but nothing
            // runs without a backend grant.
            assertTrue(SportsFeedFlags.overlayBuild); assertTrue(SportsFeedFlags.hybridBuild)
            assertTrue(SportsFeedFlags.networkBuild); assertTrue(SportsFeedFlags.matchBuild)
            SportsDeviceFeedRemote.reset()
            assertFalse(SportsFeedFlags.overlay()); assertFalse(SportsFeedFlags.network()) // no grant -> off
            assertFalse(SportsFeedFlags.channelMatch()) // no grant, no fixture installed in unit tests
            return
        }
        // 5Star, AllAccess and Supreme TV: every gate is off.
        assertFalse(SportsFeedFlags.overlayBuild); assertFalse(SportsFeedFlags.hybridBuild); assertFalse(SportsFeedFlags.networkBuild)
        assertFalse(SportsNativeOverlayFeature.ENABLED); assertFalse(SportsHybridFeature.ENABLED)
        val base = object : SportsApi {
            override suspend fun home() = error("unused")
            override suspend fun eventsSince(cursor: String) = error("unused")
            override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long) = error("unused")
        }
        assertSame(base, SportsFeedWiring.api(base, OkHttpClient(), mockk(relaxed = true)))
        assertSame(SportsStatusFeed.Disabled, SportsFeedWiring.feedFor(OkHttpClient()))
        // No channel-match linker either, even with a backend call at hand: nothing device-side is sent.
        assertFalse(SportsFeedFlags.matchBuild); assertFalse(SportsFeedFlags.channelMatch())
        assertSame(SportsDiscoveryLinker.None, SportsFeedWiring.linkerFor { error("must not be called") })
        assertSame(base, SportsFeedWiring.api(base, OkHttpClient(), mockk(relaxed = true)) { error("must not be called") })
    }

    @Test fun sportsGatesAreOnOnlyInGoatTvAndGoatTvTest() {
        // Declared once in app/brand-features.json (FOUR-BRAND-FEATURE-PARITY BP2) and generated into BuildConfig.
        // 4.6.3 customer activation: on for the goat brand (applicationId tv.own.owntv) and the tutorialTest build
        // type only (runtime still needs the backend grant). 5Star, AllAccess and Supreme TV keep the false default.
        val gradle = File("build.gradle.kts").readText()
        assertTrue(gradle.substringAfter("create(\"goat\") {\n            dimension = \"brand\"").substringBefore("\n        }").contains("applicationId = \"tv.own.owntv\""))
        for (gate in listOf("SPORTS_FEED_OVERLAY", "SPORTS_FEED_HYBRID", "SPORTS_ESPN_NETWORK", "SPORTS_FEED_CHANNEL_MATCH")) {
            val f = BrandFeatureManifest.feature(gate)
            assertEquals(gate, "exception", f.status)
            assertFalse(gate, f.default)
            assertEquals(gate, mapOf("goat" to true), f.brands)
            assertEquals(gate, mapOf("tutorialTest" to true), f.buildTypes)
            for (brand in listOf("allaccess", "fivestar", "supreme")) {
                for (type in listOf("debug", "release")) assertFalse("$gate $brand $type", f.valueFor(brand, type))
            }
            BrandFeatureManifest.assertNotHandWritten(gate)
        }
        // Saved-data fixtures never reach a customer build (see also fixtureModeExistsOnlyInTheGoatTvTestBuild).
        assertFalse(BrandFeatureManifest.feature("SPORTS_FEED_FIXTURES").valueFor("goat", "release"))
    }

    @Test fun fixtureModeExistsOnlyInTheGoatTvTestBuild() {
        // Gate: false by default, true only in tutorialTest; customer variants (these tests) never see fixtures.
        val fixtures = BrandFeatureManifest.feature("SPORTS_FEED_FIXTURES")
        assertEquals("shared", fixtures.status)
        assertFalse(fixtures.default)
        assertEquals(mapOf("tutorialTest" to true), fixtures.buildTypes)
        BrandFeatureManifest.assertNotHandWritten("SPORTS_FEED_FIXTURES")
        val gradle = File("build.gradle.kts").readText()
        assertTrue(gradle.substringAfter("create(\"tutorialTest\")").substringBefore("\n        }").contains("brandFeatureBuildTypeFlags(\"tutorialTest\")"))
        // Runtime half: in customer variants the hook is never consulted, even if something installed it.
        // (This suite also runs for the GoatTV Test variant, where the gate is on by design.)
        if (!tv.own.owntv.BuildConfig.SPORTS_FEED_FIXTURES) {
            assertFalse(SportsFeedFlags.fixtures())
            SportsFeedFixtureMode.installed = { error("must not be consulted in a customer build") }
            try { assertEquals(null, SportsFeedFixtureMode.active()) } finally { SportsFeedFixtureMode.installed = null }
        }
        // Implementation and data live only in src/tutorialTest: nothing in main, debug or release source sets.
        val tokens = listOf("SportsFixtureScript", "SportsFixtureChannelMatch", "SportsFixtureInstaller", "SportsFixturesActivity", "sports-fixtures")
        val shipped = listOf("src/main", "src/debug", "src/release").map(::File).filter { it.exists() }
            .flatMap { it.walkTopDown().filter { f -> f.isFile }.toList() }
        assertEquals(emptyList<String>(), shipped.filter { f -> f.name.startsWith("scoreboard_") || tokens.any { f.readText().contains(it) } }.map { it.path })
    }

    @Test fun killSwitchIsInertOutsideDebuggableBuilds() {
        val sw = SportsFeedSwitch(mockk(relaxed = true), debuggable = false)
        assertFalse(sw.overlayKilled()); assertFalse(sw.hybridKilled()); assertFalse(sw.matchKilled())
        sw.set(overlayOn = false, hybridOn = false, matchOn = false) // ignored
    }

    // ---- never uploaded, never shared ---------------------------------------------------------------

    @Test fun deviceSideTypesStayInsideTheSportsLivePackage() {
        val root = File("src/main/java")
        val tokens = listOf("NativeSportsMatch", "SportsStatusFeed", "EspnSportsStatusFeed", "EspnScoreboard", "EspnTransport", "NativeCompetitor")
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { f -> tokens.any { f.readText().contains(it) } }
            .map { it.invariantSeparatorsPath }
            .filterNot { it.contains("/features/sports/live/") }
            .toList()
        assertEquals(emptyList<String>(), offenders)
        // The backend client never sees them.
        val client = File(root, "tv/own/owntv/features/sports/live/SportsApiClient.kt").readText()
        assertTrue(tokens.none { client.contains(it) })
        // The only reference from outside the package is the DI wiring.
        val wiringUsers = root.walkTopDown().filter { it.isFile && it.extension == "kt" && it.readText().contains("SportsFeedWiring") }
            .map { it.invariantSeparatorsPath }.filterNot { it.contains("/features/sports/live/") }.toList()
        assertEquals(listOf("src/main/java/tv/own/owntv/di/DataModule.kt"), wiringUsers.map { it.substringAfter("app/") })
    }

    private class RecordingApi(var events: List<SportsEvent>) : SportsApi {
        /** Remote kill-switch grant carried by every answer (backend SPORTS_DEVICE_FEED). */
        var grant: SportsDeviceFeedGrant? = null
        val calls = mutableListOf<String>()
        val issuedCursors = mutableSetOf<String>()
        private var n = 0
        val leagues = listOf(SportsLeague("ncaab", "NCAA Men's Basketball", "NCAAB", 1, "basketball", "team"))
        override suspend fun home(): SportsApiResult<SportsHomePayload> {
            calls += "home"
            val c = "c${n++}"; issuedCursors += c
            return SportsApiResult.Success(SportsHomePayload(0, c, leagues, events.map { it.id }, events, grant))
        }
        override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> {
            calls += "since:$cursor"
            val c = "c${n++}"; issuedCursors += c
            return SportsApiResult.Success(SportsEventsPayload(c, emptyList(), grant))
        }
        override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> {
            calls += "sport:$sport"
            return SportsApiResult.Success(SportsEventsPayload("x", emptyList()))
        }
    }

    // ---- the whole device path on saved responses ---------------------------------------------------

    private val now0 = Instant.parse("2026-02-14T23:00:00Z").toEpochMilli()

    private fun channel(id: String) = SportsChannelRef(id, "r$id", null, "ESPN2 $id", "USA | Sports", null, "espn2", 95, "network_exact")

    private val osuBackend = SportsEvent(
        id = "evt_osu0000000000001", leagueId = "ncaab", title = null,
        away = SportsTeam("ncaab.virginia", "Virginia Cavaliers", "Virginia", "UVA", null, null),
        home = SportsTeam("ncaab.ohio-state", "Ohio State Buckeyes", "Ohio State", "OSU", null, null),
        startTimeMs = Instant.parse("2026-02-15T01:00:00Z").toEpochMilli(), status = SportsEventStatus.SCHEDULED,
        statusDetail = null, venueName = null, priority = 80, broadcasts = emptyList(), updatedAtMs = now0 - 86_400_000L,
        channels = listOf(channel("1"), channel("2")),
    )

    /** Saved NCAAB slate with the Ohio State game turned live (DERIVED; the saved slate is all finals). */
    private fun liveSlate(): String {
        val root = JSONObject(saved("scoreboard_ncaab_2026-02-14"))
        val e = root.getJSONArray("events").getJSONObject(0)
        val type = JSONObject().put("name", "STATUS_IN_PROGRESS").put("state", "in").put("shortDetail", "8:41 - 2nd").put("completed", false)
        e.getJSONObject("status").put("type", type)
        e.getJSONArray("competitions").getJSONObject(0).optJSONObject("status")?.put("type", type)
        return root.toString()
    }

    @Test fun savedEspnSlateDrivesBackendAndDiscoveredGamesWithoutUploading() = runBlocking {
        val api = RecordingApi(listOf(osuBackend))
        var now = now0
        val feed = EspnSportsStatusFeed(EspnTransport { EspnHttpResponse(200, null, liveSlate()) }, networkAllowed = { true }, clock = { now })
        val store = SportsLiveStore(api.withStatusOverlay(feed, enabled = { true }, clock = { now }, discover = { true }), clock = { now })
        store.refresh()
        now += 60_000
        store.refresh()

        val slate = (store.state.value as SportsLiveState.Content).slate
        // Backend game: live score/status from the device feed; id and channels untouched → Watch / Select / Multiscreen.
        val osu = slate.eventsById.getValue(osuBackend.id)
        assertEquals(SportsEventStatus.LIVE, osu.status); assertEquals("8:41 - 2nd", osu.statusDetail)
        assertEquals("66", osu.home!!.score); assertEquals("70", osu.away!!.score)
        assertEquals(osuBackend.channels, osu.channels)
        val actions = SportsEventPresentation.detailActions(osu, channelsEnabled = true)
        assertTrue(SportsEventAction.WATCH in actions && SportsEventAction.SELECT_CHANNEL in actions && SportsEventAction.ADD_TO_MULTISCREEN in actions)

        // Games the backend lacks: shown, non-playable (no verified channels → Close only), no Game Center id.
        val discovered = slate.eventsById.values.filter { SportsHybridDiscovery.isDeviceEventId(it.id) }
        assertEquals(3, discovered.size)
        assertTrue(discovered.all { it.channels.isEmpty() && SportsEventPresentation.detailActions(it, channelsEnabled = true) == listOf(SportsEventAction.CLOSE) })
        assertTrue(discovered.none { GameCenterApi.EVENT_ID.matches(it.id) })
        assertEquals(SportsEventStatus.POSTPONED, discovered.first { it.home?.name == "South Carolina State Bulldogs" }.status)
        assertTrue(slate.popularIds.none { SportsHybridDiscovery.isDeviceEventId(it) })

        // Nothing device-side went to the backend: only its own calls, with its own cursors.
        assertTrue(api.calls.all { it == "home" || it.startsWith("since:") })
        assertTrue(api.calls.filter { it.startsWith("since:") }.all { it.removePrefix("since:") in api.issuedCursors })
    }

    @Test fun refusedDeviceFallsBackToTheBackendSlate() = runBlocking {
        val api = RecordingApi(listOf(osuBackend))
        var now = now0
        val feed = EspnSportsStatusFeed(EspnTransport { EspnHttpResponse(403, null, "") }, networkAllowed = { true }, clock = { now })
        val store = SportsLiveStore(api.withStatusOverlay(feed, enabled = { true }, clock = { now }, discover = { true }), clock = { now })
        store.refresh()
        val slate = (store.state.value as SportsLiveState.Content).slate
        assertEquals(listOf(osuBackend), slate.eventsById.values.toList())
        assertTrue(feed.refused)
        assertFalse((store.state.value as SportsLiveState.Content).stale)
    }

    // ---- remote kill switch end to end (backend answer -> grant -> overlay / feed) -------------------------

    private class Granted(val api: RecordingApi, val store: SportsLiveStore, val espnCalls: () -> Int)

    private fun granted(clock: () -> Long): Granted {
        val api = RecordingApi(listOf(osuBackend))
        var calls = 0
        val feed = EspnSportsStatusFeed(
            EspnTransport { calls++; EspnHttpResponse(200, null, liveSlate()) },
            networkAllowed = SportsDeviceFeedRemote::allowed, clock = clock,
        )
        val layer = DeviceFeedGrantRecorder(api).withStatusOverlay(
            feed, enabled = SportsDeviceFeedRemote::allowed, clock = clock, discover = SportsDeviceFeedRemote::allowed,
        )
        return Granted(api, SportsLiveStore(layer, clock = clock), { calls })
    }

    private fun Granted.slate() = (store.state.value as SportsLiveState.Content).slate

    @Test fun killSwitchOffRollsBackToBackendDataInTheSameRefreshAndStopsEspn() = runBlocking {
        var now = now0
        var mono = 0L
        SportsDeviceFeedRemote.reset { mono }
        try {
            val g = granted { now }
            g.api.grant = SportsDeviceFeedGrant(120_000)
            g.store.refresh()
            assertEquals(SportsEventStatus.LIVE, g.slate().eventsById.getValue(osuBackend.id).status) // device score shown
            assertEquals(3, g.slate().eventsById.keys.count { SportsHybridDiscovery.isDeviceEventId(it) })
            val espnBefore = g.espnCalls()

            g.api.grant = null // the server turns SPORTS_DEVICE_FEED off
            now += 60_000; mono += 60_000
            g.store.refresh()
            // the delta answer said off -> the same refresh reloaded /home: backend data only, no discovered game
            assertEquals(listOf("since:c0", "home"), g.api.calls.takeLast(2))
            assertEquals(osuBackend.status, g.slate().eventsById.getValue(osuBackend.id).status)
            assertEquals(listOf(osuBackend.id), g.slate().eventsById.keys.toList())
            assertEquals(espnBefore, g.espnCalls()) // no ESPN request after the off answer

            now += 60_000; mono += 60_000
            g.store.refresh()
            assertEquals(espnBefore, g.espnCalls())
        } finally {
            SportsDeviceFeedRemote.reset()
        }
    }

    @Test fun noGrantYetMeansNoDeviceLayerAndNoEspnRequest() = runBlocking {
        var mono = 0L
        SportsDeviceFeedRemote.reset { mono }
        try {
            val g = granted { now0 }
            g.store.refresh() // a server without the field (or off)
            assertEquals(listOf(osuBackend), g.slate().eventsById.values.toList())
            assertEquals(0, g.espnCalls())
        } finally {
            SportsDeviceFeedRemote.reset()
        }
    }

    @Test fun anExpiredGrantRenewedByTheNextAnswerKeepsTheCheapDeltaRefresh() = runBlocking {
        var now = now0
        var mono = 0L
        SportsDeviceFeedRemote.reset { mono }
        try {
            val g = granted { now }
            g.api.grant = SportsDeviceFeedGrant(120_000)
            g.store.refresh()
            now += 5 * 60_000; mono += 5 * 60_000 // idle refresh gap > grant lifetime
            assertFalse(SportsDeviceFeedRemote.allowed())
            g.store.refresh()
            assertTrue(g.api.calls.last().startsWith("since:")) // renewed by the delta answer itself: no forced /home
            assertEquals(SportsEventStatus.LIVE, g.slate().eventsById.getValue(osuBackend.id).status)
        } finally {
            SportsDeviceFeedRemote.reset()
        }
    }
}
