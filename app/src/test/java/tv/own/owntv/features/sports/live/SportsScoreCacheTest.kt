package tv.own.owntv.features.sports.live

import tv.own.owntv.core.brand.BrandFeatureManifest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.BuildConfig
import java.io.File

/**
 * Persistent score cache, prepared and DISABLED: off in every build (no override), and even where built in it needs
 * the grant's cacheEnabled and a valid grant. Minimal fields, bounded size and age, "As of" for cached live scores,
 * correction checks for finals, cleared on withdrawal and on ESPN refusal.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SportsScoreCacheTest {
    @get:Rule val tmp = TemporaryFolder()
    @After fun tearDown() = SportsDeviceFeedRemote.reset()

    private val sec = 1_000L
    private val min = 60 * sec
    private val hour = 60 * min
    private fun ms(iso: String) = java.time.Instant.parse(iso).toEpochMilli()

    // ---- enabled for all four brands (owner 14 Dec 2026, 4.6.5) --------------------------------------------------

    @Test fun theBuildGateIsOnInEveryBuildWithNoOverride() {
        assertTrue(BuildConfig.SPORTS_FEED_PERSIST)
        val gradle = listOf(File("build.gradle.kts"), File("app/build.gradle.kts")).first { it.exists() && it.readText().contains("android {") }.readText()
        // Declared once in app/brand-features.json: shared, true, with no brand or build-type override.
        val persist = BrandFeatureManifest.feature("SPORTS_FEED_PERSIST")
        assertEquals("shared", persist.status)
        assertTrue(persist.default)
        assertTrue(persist.brands.isEmpty() && persist.buildTypes.isEmpty())
        BrandFeatureManifest.assertNotHandWritten("SPORTS_FEED_PERSIST")
        val main = File(gradle.let { if (File("src/main").exists()) "src" else "app/src" })
        // every shipped source set (main, build types, flavours), not the tests
        val sources = main.listFiles()!!.filter { !it.name.startsWith("test") && !it.name.startsWith("androidTest") }
            .flatMap { d -> d.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }.joinToString("\n") { it.readText() }
        assertFalse(sources.contains("scoreCacheTest")) // the adb test override is gone
        val flags = sources.substringAfter("object SportsFeedWiring")
        assertTrue(flags.contains("persist = { cache !== SportsScoreCache.None && SportsFeedFlags.network() && SportsDeviceFeedRemote.config().cacheEnabled }"))
        assertTrue(flags.contains("if (!BuildConfig.SPORTS_FEED_PERSIST || context == null) return SportsScoreCache.None"))
        assertTrue(flags.contains("noBackupFilesDir"))
        assertTrue(flags.contains("SportsDeviceFeedRemote.onDenied { c.clear() }"))
    }

    @Test fun theCacheIsOnByDefaultTheGrantCanSwitchItOffAndOnlyShortenAges() {
        assertTrue(SportsFeedConfig.DEFAULT.cacheEnabled)
        assertFalse(SportsFeedConfig.parse(JSONObject("""{"version":1,"cacheEnabled":false}""")).cacheEnabled) // remote off
        val on = SportsFeedConfig.parse(JSONObject("""{"version":1,"cacheEnabled":true,"cacheLiveMaxAgeMs":600000,"cacheMaxAgeMs":7200000}"""))
        assertTrue(on.cacheEnabled); assertEquals(10 * min, on.cacheLiveMaxAgeMs); assertEquals(2 * hour, on.cacheMaxAgeMs)
        val longer = SportsFeedConfig.parse(JSONObject("""{"version":1,"cacheEnabled":"yes","cacheLiveMaxAgeMs":7200000,"cacheMaxAgeMs":360000000}"""))
        assertTrue(longer.cacheEnabled) // an invalid value keeps the default
        assertEquals(SportsFeedConfig.CACHE_LIVE_MAX_AGE_MS, longer.cacheLiveMaxAgeMs)
        assertEquals(SportsFeedConfig.CACHE_MAX_AGE_MS, longer.cacheMaxAgeMs)
    }

    @Test fun deniedGrantClearsAndAnExpiredOneOnlyHides() {
        var now = 0L
        SportsDeviceFeedRemote.reset { now }
        var cleared = 0
        SportsDeviceFeedRemote.onDenied { cleared++ }
        SportsDeviceFeedRemote.update(SportsDeviceFeedGrant(60_000, SportsFeedConfig(cacheEnabled = true)))
        assertTrue(SportsDeviceFeedRemote.config().cacheEnabled)
        now = 120_000 // expired, no backend answer: no grant (the persist rule needs one: cache hidden), nothing deleted
        assertFalse(SportsDeviceFeedRemote.allowed())
        assertEquals(0, cleared)
        SportsDeviceFeedRemote.update(null) // the backend answered without a grant
        assertEquals(1, cleared)
    }

    // ---- file format ---------------------------------------------------------------------------------------

    private fun match(id: String, state: NativeMatchState, start: Long, score: String? = "7") = NativeSportsMatch(
        id, "nba", start, state, "Q3 4:12",
        NativeCompetitor("Home $id", "H", "HOM", score), NativeCompetitor("Away $id", null, null, "3"),
        updatedAtMs = 1L, broadcasts = listOf(NativeBroadcast("ESPN", "national")),
    )

    @Test fun theFileHoldsTheCardFieldsAndReadsBackMarkedAsCached() {
        val f = FileSportsScoreCache(File(tmp.root, FileSportsScoreCache.FILE_NAME))
        val at = ms("2026-12-08T15:00:00Z")
        f.save(listOf(SportsScoreCacheDay("nba", "2026-12-08", at, listOf(match("1", NativeMatchState.IN, at - hour)))))
        val text = File(tmp.root, FileSportsScoreCache.FILE_NAME).readText()
        assertTrue(text.contains("national")) // v2 (4.6.5): broadcasts kept, so a restored game links like a fresh one
        listOf("summary\":{", "boxscore", "device", "account").forEach { assertFalse(it, text.contains(it)) }
        val back = f.load().single()
        assertEquals("nba", back.league); assertEquals(at, back.atMs)
        val m = back.matches.single()
        assertEquals(at, m.cachedAtMs); assertEquals(at, m.updatedAtMs); assertEquals(listOf(NativeBroadcast("ESPN", "national")), m.broadcasts)
        assertEquals("7", m.home.score); assertEquals("HOM", m.home.abbreviation); assertNull(m.away.abbreviation)
        assertFalse(File(tmp.root, FileSportsScoreCache.FILE_NAME + ".tmp").exists())
    }

    @Test fun corruptForeignOrOversizedDataLeavesNothing() {
        val file = File(tmp.root, FileSportsScoreCache.FILE_NAME)
        val f = FileSportsScoreCache(file)
        file.writeText("{not json"); assertTrue(f.load().isEmpty()); assertFalse(file.exists())
        file.writeText("""{"v":2,"days":[]}"""); assertTrue(f.load().isEmpty())
        file.writeText("""{"v":1,"days":[{"league":"ncaaw","day":"2026-12-08","at":1,"games":[]}]}"""); assertTrue(f.load().isEmpty())
        val huge = (1..6000).map { match("$it", NativeMatchState.POST, 0L, "1".repeat(40)) }
        f.save(listOf(SportsScoreCacheDay("nba", "2026-12-08", 1L, huge)))
        assertFalse(file.exists()) // over 512 KB: not written
        f.save(listOf(SportsScoreCacheDay("nba", "2026-12-08", 1L, listOf(match("1", NativeMatchState.POST, 0L)))))
        assertTrue(file.exists())
        f.save(emptyList()); assertFalse(file.exists())
    }

    // ---- feed behaviour (in-memory cache, virtual time) ----------------------------------------------------------

    private class Memory : SportsScoreCache {
        var days: List<SportsScoreCacheDay> = emptyList()
        var saves = 0; var loads = 0; var clears = 0
        override fun load(): List<SportsScoreCacheDay> { loads++; return days.map { d -> d.copy(matches = d.matches.map { it.copy(cachedAtMs = d.atMs, updatedAtMs = d.atMs) }) } }
        override fun save(days: List<SportsScoreCacheDay>) { saves++; this.days = days }
        override fun clear() { clears++; days = emptyList() }
    }

    private class Net(val latency: Long, var code: Int = 200, val body: (String) -> String) : EspnTransport {
        val urls = mutableListOf<String>()
        override suspend fun get(url: String): EspnHttpResponse { urls += url; delay(latency); return EspnHttpResponse(code, null, if (code == 200) body(url) else "") }
    }

    private fun board(id: String, start: String, name: String, state: String) =
        """{"events":[{"id":"$id","date":"$start","competitions":[{"date":"$start","status":{"type":{"name":"$name","state":"$state","completed":${state == "post"}}},""" +
            """"competitors":[{"homeAway":"home","type":"team","score":"21","team":{"id":"h","displayName":"Home $id"}},""" +
            """{"homeAway":"away","type":"team","score":"3","team":{"id":"a","displayName":"Away $id"}}]}]}]}"""

    private val base = ms("2026-12-08T20:00:00Z") // 15:00 ET

    private class Rig(val feed: EspnSportsStatusFeed, val net: Net, val clock: () -> Long)

    private fun TestScope.rig(
        disk: SportsScoreCache, persist: () -> Boolean = { true }, cfg: SportsFeedConfig = SportsFeedConfig(cacheEnabled = true),
        offsetMs: Long = 0, allowed: () -> Boolean = { true }, body: (String) -> String = { board("1", "2026-12-08T19:30Z", "STATUS_IN_PROGRESS", "in") },
    ): Rig {
        val clock = { base + offsetMs + testScheduler.currentTime }
        val net = Net(300, body = body)
        val d = StandardTestDispatcher(testScheduler)
        val feed = EspnSportsStatusFeed(
            net, allowed, clock, { m, v, n -> cfg.intervalMs(m, v, n) }, budget = EspnRequestBudget(6, 3), active = { setOf("nba") },
            config = { cfg }, scheduled = true, dispatcher = d, persist = persist, scoreCache = disk, io = d,
        )
        return Rig(feed, net, clock)
    }

    private suspend fun Rig.read() = runCatching { feed.matches(setOf("nba"), clock() - 21 * hour, clock() + 51 * hour) }.getOrDefault(emptyList())
    private fun TestScope.run(r: Rig): Job = backgroundScope.launch { r.feed.runScheduler() }

    @Test fun answersAreWrittenAtMostOnceAMinuteAndOnClose() = runTest {
        val disk = Memory()
        val r = rig(disk)
        r.read()
        val job = run(r)
        advanceTimeBy(5 * sec); runCurrent()
        assertEquals(1, disk.saves) // the first answer is written at once
        advanceTimeBy(50 * sec); runCurrent()
        assertEquals(1, disk.saves) // further answers wait for the minute
        advanceTimeBy(2 * min); runCurrent()
        assertTrue(disk.saves in 2..4)
        val before = disk.saves
        job.cancel(); runCurrent()
        assertEquals(before + 1, disk.saves) // closing Sports writes what is left
        assertEquals(3, disk.days.size) // yesterday, today, tomorrow
    }

    @Test fun afterARestartCachedScoresShowAtOnceWithAsOfThenAreReplaced() = runTest {
        val disk = Memory()
        val at = base - 5 * min
        disk.days = listOf(SportsScoreCacheDay("nba", "2026-12-08", at, listOf(match("1", NativeMatchState.IN, base - 30 * min))))
        val r = rig(disk)
        val shown = r.read() // no request has been made: what is shown comes from disk
        assertTrue(r.net.urls.isEmpty())
        assertEquals(at, shown.single().cachedAtMs)
        run(r)
        advanceTimeBy(2 * sec); runCurrent()
        assertTrue(r.net.urls.first().contains("dates=20261208")) // the restored live day is asked first
        assertNull(r.read().single { it.providerEventId == "1" }.cachedAtMs) // fresh answer replaces it
    }

    @Test fun oldLiveScoresAndOldDaysAreNeverShown() = runTest {
        val disk = Memory()
        disk.days = listOf(
            SportsScoreCacheDay("nba", "2026-12-08", base - 31 * min, listOf(match("1", NativeMatchState.IN, base - hour))),
            SportsScoreCacheDay("nba", "2026-12-07", base - 37 * hour, listOf(match("2", NativeMatchState.POST, base - 40 * hour))),
        )
        val r = rig(disk)
        assertTrue(r.read().isEmpty())
    }

    @Test fun cachedFinalsWaitForTheirCorrectionCheck() = runTest {
        val disk = Memory()
        disk.days = listOf(SportsScoreCacheDay("nba", "2026-12-07", base - 10 * min, listOf(match("2", NativeMatchState.POST, base - 20 * hour))))
        val r = rig(disk, body = { board("2", "2026-12-07T23:00Z", "STATUS_FINAL", "post") })
        assertEquals("2", r.read().single().providerEventId) // the final is shown from disk
        run(r)
        advanceTimeBy(5 * sec); runCurrent()
        assertFalse(r.net.urls.any { it.contains("dates=20261207") }) // not asked again yet
        advanceTimeBy(60 * min); runCurrent()
        assertTrue(r.net.urls.any { it.contains("dates=20261207") }) // the correction check after the quiet interval
    }

    @Test fun nothingIsReadOrWrittenWithoutPermission() = runTest {
        val disk = Memory()
        disk.days = listOf(SportsScoreCacheDay("nba", "2026-12-08", base - min, listOf(match("1", NativeMatchState.IN, base - 30 * min))))
        val r = rig(disk, persist = { false })
        assertTrue(r.read().isEmpty())
        run(r)
        advanceTimeBy(3 * min); runCurrent()
        assertEquals(0, disk.loads); assertEquals(0, disk.saves)
    }

    @Test fun withoutAGrantNothingCachedIsShown() = runTest {
        val disk = Memory()
        disk.days = listOf(SportsScoreCacheDay("nba", "2026-12-08", base - min, listOf(match("1", NativeMatchState.IN, base - 30 * min))))
        val r = rig(disk, allowed = { false })
        assertTrue(r.read().isEmpty())
        assertEquals(0, disk.loads)
    }

    @Test fun aRefusalDeletesTheCacheToo() = runTest {
        val disk = Memory()
        val r = rig(disk)
        r.read()
        run(r)
        advanceTimeBy(5 * sec); runCurrent()
        assertTrue(disk.days.isNotEmpty())
        r.net.code = 403
        advanceTimeBy(2 * min); runCurrent()
        assertTrue(r.feed.refused)
        assertTrue(disk.clears >= 1)
        assertTrue(disk.days.isEmpty())
        assertTrue(r.read().isEmpty())
    }

    @Test fun aDisabledLeagueIsNotRestored() = runTest {
        val disk = Memory()
        disk.days = listOf(SportsScoreCacheDay("nba", "2026-12-08", base - min, listOf(match("1", NativeMatchState.IN, base - 30 * min))))
        val r = rig(disk, cfg = SportsFeedConfig(cacheEnabled = true, disabledLeagues = setOf("nba")))
        assertTrue(r.read().isEmpty())
    }

    @Test fun aCachedLiveScoreCarriesAsOfOnScreenAndDiscoversGamesAfterARestart() {
        val e = SportsEvent(
            id = "evt", leagueId = "nba", title = null, away = SportsTeam("a", "Away 1", null, null, null, null),
            home = SportsTeam("h", "Home 1", null, null, null, null), startTimeMs = base - 30 * min, status = SportsEventStatus.SCHEDULED,
            statusDetail = null, venueName = null, priority = 50, broadcasts = emptyList(), updatedAtMs = 0L,
        )
        val m = match("1", NativeMatchState.IN, base - 30 * min).copy(cachedAtMs = base - 2 * min, updatedAtMs = base - 2 * min, broadcasts = emptyList())
        val out = SportsStatusOverlay.overlay(listOf(e), listOf(m)).single()
        assertEquals(SportsEventStatus.LIVE, out.status)
        assertEquals(base - 2 * min, out.scoreAsOfMs)
        val fresh = SportsStatusOverlay.overlay(listOf(e), listOf(m.copy(cachedAtMs = null))).single()
        assertNull(fresh.scoreAsOfMs)
        val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.exists() }
        val overlay = File(src, "tv/own/owntv/features/sports/live/SportsStatusOverlay.kt").readText()
        // 4.6.5: cached games (v2, with broadcasts) are discovered, so the screen fills at once after a restart.
        assertFalse(overlay.contains("m.cachedAtMs == null &&"))
        val device = SportsHybridDiscovery.toEvent(m, "nba")!!
        assertEquals(SportsEventStatus.LIVE, device.status)
        assertEquals(base - 2 * min, device.scoreAsOfMs) // a discovered cached live score says how old it is
        assertNull(SportsHybridDiscovery.toEvent(m.copy(cachedAtMs = null), "nba")!!.scoreAsOfMs)
    }
}
