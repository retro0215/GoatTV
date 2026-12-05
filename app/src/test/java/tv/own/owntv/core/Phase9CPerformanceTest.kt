package tv.own.owntv.core

import androidx.room.InvalidationTracker
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.CatalogWriteGate
import tv.own.owntv.core.database.RoomCatalogChangeSignal
import tv.own.owntv.core.database.recovery.DatabaseFailure
import tv.own.owntv.core.database.recovery.DatabaseRecoveryState
import tv.own.owntv.core.database.recovery.RecoveryStartup
import tv.own.owntv.core.database.recovery.StartupDatabaseProbe
import tv.own.owntv.features.home.HomeTop10Cache
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Phase 9C: PERF-008 (Home Top-10 cache with catalogue-change invalidation), the startup probe's slow-open path
 * (Phase 9B safety review), and the PERF-014 paging gate's restricted-content rule. Logic runs on the JVM;
 * ViewModel and Activity wiring that cannot run here is checked in source.
 */
class Phase9CPerformanceTest {

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @After fun resetProbe() = StartupDatabaseProbe.resetForTest()

    // ---- Startup probe: an unresolved open is never treated as healthy --------------------------------------

    @Test fun `probe - an open that fails after the slow mark reaches the recovery decision, not the app`() = runBlocking {
        // The defect: after 5 s the probe answered "healthy" and the app started; this open then failed (storage
        // full part-way through a migration) with nothing recording it, so every launch crashed the same way.
        val release = CountDownLatch(1)
        val failure = android.database.sqlite.SQLiteFullException("synthetic: database or disk is full")
        val slow = AtomicInteger()
        val probe = async(Dispatchers.Default) {
            StartupDatabaseProbe.run(100, open = { release.await(5, TimeUnit.SECONDS); throw failure }, onSlow = { slow.incrementAndGet() })
        }
        withTimeout(2_000) { while (slow.get() == 0) delay(10) }
        assertFalse(probe.isCompleted)
        release.countDown()
        val outcome = probe.await()
        assertEquals(StartupDatabaseProbe.Outcome.Failed(failure), outcome)
        val screen = RecoveryStartup.decide(DatabaseRecoveryState.Snapshot(), StartupDatabaseProbe.errorOf(outcome))
        assertTrue(screen is RecoveryStartup.Screen.OpenFailure && screen.kind == DatabaseFailure.Kind.STORAGE_FULL)
        assertFalse(StartupDatabaseProbe.healthyInProcess)
    }

    @Test fun `probe - late corruption still leads to the repair screen`() = runBlocking {
        val failure = android.database.sqlite.SQLiteDatabaseCorruptException("synthetic")
        val outcome = StartupDatabaseProbe.run(50, open = { Thread.sleep(300); throw failure })
        assertTrue(RecoveryStartup.decide(DatabaseRecoveryState.Snapshot(), StartupDatabaseProbe.errorOf(outcome)) is RecoveryStartup.Screen.Damaged)
    }

    @Test fun `probe - an Activity recreated during the open joins it, the open runs once`() = runBlocking {
        val release = CountDownLatch(1)
        val opens = AtomicInteger()
        val threads = AtomicInteger()
        val start: (Runnable) -> Unit = { threads.incrementAndGet(); Thread(it).start() }
        val first = async(Dispatchers.Default) { StartupDatabaseProbe.run(5_000, open = { opens.incrementAndGet(); release.await(5, TimeUnit.SECONDS) }, startThread = start) }
        withTimeout(2_000) { while (opens.get() == 0) delay(5) }
        val second = async(Dispatchers.Default) { StartupDatabaseProbe.run(5_000, open = { opens.incrementAndGet() }, startThread = start) }
        delay(100)
        assertFalse(second.isCompleted)
        release.countDown()
        assertEquals(StartupDatabaseProbe.Outcome.Healthy, first.await())
        assertEquals(StartupDatabaseProbe.Outcome.Healthy, second.await())
        assertEquals("one open, one probe thread", 1, opens.get())
        assertEquals(1, threads.get())
        assertTrue(StartupDatabaseProbe.healthyInProcess)
    }

    @Test fun `probe - a failed open is not reused by the next probe`() = runBlocking {
        val opens = AtomicInteger()
        val failed = StartupDatabaseProbe.run(1_000, open = { opens.incrementAndGet(); throw IllegalStateException("synthetic") })
        assertTrue(failed is StartupDatabaseProbe.Outcome.Failed)
        assertEquals(StartupDatabaseProbe.Outcome.Healthy, StartupDatabaseProbe.run(1_000, open = { opens.incrementAndGet() }))
        assertEquals(2, opens.get())
    }

    @Test fun `probe - recovery state still decides first, the gate is never bypassed`() {
        assertFalse(StartupDatabaseProbe.needed(DatabaseRecoveryState.Snapshot(phase = DatabaseRecoveryState.Phase.CORRUPTION_DETECTED)))
        assertFalse(StartupDatabaseProbe.needed(DatabaseRecoveryState.Snapshot(phase = DatabaseRecoveryState.Phase.REPAIRING)))
        val probe = source("core/database/recovery/StartupDatabaseProbe.kt")
        assertFalse("no outcome means healthy without an open", probe.contains("TimedOut"))
        assertFalse(probe.contains("?: Outcome."))
    }

    @Test fun `probe wiring - MainActivity waits for the outcome and only logs a slow open`() {
        val main = source("MainActivity.kt")
        assertTrue(main.contains("StartupDatabaseProbe.run(DB_PROBE_SLOW_MS, open = {"))
        assertTrue(main.contains("}, onSlow = {"))
        assertFalse(main.contains("DB_PROBE_TIMEOUT_MS"))
        assertTrue(main.contains("splash.setKeepOnScreenCondition { !contentReady && (probing || SystemClock.uptimeMillis() < splashDeadline) }"))
    }

    // ---- PERF-008: Home Top-10 cache ----------------------------------------------------------------------

    private class Clock(var now: Long = 1_000_000L)

    private fun key(profile: Long = 1, version: Long? = 1, inputs: Any = listOf(setOf(10L), setOf(20L), emptySet<Long>())) =
        HomeTop10Cache.Key(profile, inputs, version)

    @Test fun `PERF-008 - repeated returns to Home compute the Top-10 once (old rule - once per return)`() = runBlocking {
        val returns = 20
        // Before: refresh() reset the timestamp on every return, so every return recomputed. Modelled exactly:
        var oldLast = 0L; var oldComputations = 0
        val wallClock = 1_764_000_000_000L // a real epoch time: "now - 0" is decades, never under 24 h
        repeat(returns) { oldLast = 0L; if (!(wallClock - oldLast < 24 * 3600 * 1000L)) { oldComputations++; oldLast = wallClock } }
        val clock = Clock()
        val cache = HomeTop10Cache<String>(nowMs = { clock.now })
        repeat(returns) { assertEquals("top", cache.getOrCompute(key()) { "top" }); clock.now += 5_000 }
        assertEquals(returns, oldComputations)
        assertEquals(1, cache.computations)
        println("PERF-008 Top-10 computations over $returns Home returns: before=$oldComputations after=${cache.computations}")
    }

    @Test fun `PERF-008 - a catalogue change, a playlist change, a hidden or Kids change each recompute`() = runBlocking {
        val cache = HomeTop10Cache<String>()
        var n = 0
        suspend fun get(k: HomeTop10Cache.Key) = cache.getOrCompute(k) { "v${++n}" }
        assertEquals("v1", get(key()))
        assertEquals("v1", get(key()))
        assertEquals("sync / rating / history write", "v2", get(key(version = 2)))
        assertEquals("playlist switched", "v3", get(key(version = 2, inputs = listOf(setOf(11L), setOf(20L), emptySet<Long>()))))
        assertEquals("category hidden (or Kids restriction)", "v4", get(key(version = 2, inputs = listOf(setOf(11L), setOf(20L), setOf(99L)))))
        assertEquals("v4", get(key(version = 2, inputs = listOf(setOf(11L), setOf(20L), setOf(99L)))))
    }

    @Test fun `PERF-008 - another profile never sees a cached list, and memory stays one entry`() = runBlocking {
        val cache = HomeTop10Cache<String>()
        assertEquals("adult-profile", cache.getOrCompute(key(profile = 1)) { "adult-profile" })
        assertEquals("kids-profile", cache.getOrCompute(key(profile = 2)) { "kids-profile" })
        // Switching back recomputes: the single entry now belongs to profile 2.
        assertEquals("adult-again", cache.getOrCompute(key(profile = 1)) { "adult-again" })
        assertEquals(3, cache.computations)
    }

    @Test fun `PERF-008 - nothing is cached while a sync writes, and a failed sync still moves the version`() = runBlocking {
        val gate = CatalogWriteGate()
        val tracker = mockk<InvalidationTracker>(relaxed = true)
        val signal = RoomCatalogChangeSignal({ tracker }, gate)
        val before = signal.version()
        val cache = HomeTop10Cache<String>()
        assertTrue(gate.begin("movies"))
        assertNull("syncing: no version", signal.version())
        assertEquals("a", cache.getOrCompute(key(version = signal.version())) { "a" })
        assertEquals("not kept", "b", cache.getOrCompute(key(version = signal.version())) { "b" })
        try { throw IllegalStateException("synthetic sync failure") } catch (_: IllegalStateException) { } finally { gate.end() }
        val after = signal.version()
        assertNotEquals(before, after)
        assertEquals("c", cache.getOrCompute(key(version = after)) { "c" })
        assertEquals("c", cache.getOrCompute(key(version = signal.version())) { "d" })
    }

    @Test fun `PERF-008 - overlapping syncs - no version until the last one ends`() {
        val gate = CatalogWriteGate()
        val signal = RoomCatalogChangeSignal({ mockk(relaxed = true) }, gate)
        gate.begin("movies"); gate.begin("series")
        gate.end()
        assertNull(signal.version())
        gate.end()
        assertEquals(2L, signal.version())
        assertFalse("an EPG import is not a catalogue write", gate.begin("epg_programmes"))
    }

    @Test fun `PERF-008 - any Room write to the ranking's tables moves the version`() {
        val tracker = mockk<InvalidationTracker>(relaxed = true)
        val observer = slot<InvalidationTracker.Observer>()
        every { tracker.addObserver(capture(observer)) } returns Unit
        val signal = RoomCatalogChangeSignal({ tracker }, CatalogWriteGate())
        val v0 = signal.version()
        assertEquals(setOf("movies", "series", "categories", "watch_history"), RoomCatalogChangeSignal.TABLES.toSet())
        observer.captured.onInvalidated(setOf("movies")) // e.g. a playlist deleted, a rating filled in, a restore
        val v1 = signal.version()
        assertNotEquals(v0, v1)
        observer.captured.onInvalidated(setOf("watch_history"))
        assertNotEquals(v1, signal.version())
        signal.version()
        verify(exactly = 1) { tracker.addObserver(any()) }
    }

    @Test fun `PERF-008 - a write during the computation is never cached as current`() = runBlocking {
        val version = AtomicLong(1)
        val cache = HomeTop10Cache<String>()
        // The version is read first; a sync commit lands while the lists are computed.
        val k = key(version = version.get())
        cache.getOrCompute(k) { version.incrementAndGet(); "read-mid-write" }
        assertEquals("fresh", cache.getOrCompute(key(version = version.get())) { "fresh" })
    }

    @Test fun `PERF-008 - a manual refresh recomputes, and an older load cannot store over it`() = runBlocking {
        val cache = HomeTop10Cache<String>()
        cache.getOrCompute(key()) { "old" }
        cache.invalidate()
        assertEquals("manual refresh recomputes", "new", cache.getOrCompute(key()) { "new" })
        // An older load still computing when the refresh happens does not keep its result.
        val gate = CompletableDeferred<Unit>()
        val older = async(Dispatchers.Default) { cache.getOrCompute(key(version = 7)) { gate.await(); "older" } }
        delay(50)
        cache.invalidate()
        gate.complete(Unit)
        older.await()
        assertEquals("newest", cache.getOrCompute(key(version = 7)) { "newest" })
    }

    @Test fun `PERF-008 - the ranking's clock - an entry ends after an hour`() = runBlocking {
        val clock = Clock()
        val cache = HomeTop10Cache<String>(nowMs = { clock.now })
        cache.getOrCompute(key()) { "a" }
        clock.now += HomeTop10Cache.MAX_AGE_MS - 1
        assertEquals("a", cache.getOrCompute(key()) { "b" })
        clock.now += 1
        assertEquals("b", cache.getOrCompute(key()) { "b" })
    }

    @Test fun `PERF-008 wiring - Home reads the version first, keys the cache fully, manual refresh forces`() {
        val vm = source("features/home/HomeViewModel.kt")
        assertFalse("the reset that defeated the cache is gone", vm.contains("lastTop10ComputeTimeMs"))
        val load = vm.substringAfter("private suspend fun loadHomeData(profileId: Long) {").substringBefore("_uiState.value = state")
        val firstLine = load.substringAfter("withContext(Dispatchers.IO) {").lines().map { it.trim() }.first { it.isNotEmpty() && !it.startsWith("//") }
        assertEquals("val catalogVersion = catalogChanges.version()", firstLine)
        assertTrue(load.contains("val (cachedTopMovies, cachedTopSeries) = top10Cache.getOrCompute(top10Key) {"))
        // Phase 10A (BUG-018): the inputs are the whole rule set (hidden titles, hidden and Kids categories, adult).
        for (input in listOf("profileId = profileId", "inputs = listOf(movieIds, seriesIds, rules)", "catalogVersion = catalogVersion")) {
            assertTrue(input, load.contains(input))
        }
        assertTrue(vm.contains("fun refresh(force: Boolean = false) {\n        if (force) top10Cache.invalidate()"))
        assertTrue(source("features/home/HomeScreen.kt").contains("vm.refresh(force = true)"))
        assertTrue("a return to Home is not a manual refresh", source("features/shell/OwnTVShell.kt").contains("homeVm.refresh()\n"))
        assertTrue(source("di/DatabaseModule.kt").contains("RoomCatalogChangeSignal({ get<OwnTVDatabase>().invalidationTracker })"))
        // The observed table names are real entity tables (Room throws for an unknown table).
        val entities = source("core/database/entity/ContentEntities.kt") + source("core/database/entity/UserDataEntities.kt")
        for (t in RoomCatalogChangeSignal.TABLES) assertTrue(t, entities.contains("tableName = \"$t\""))
    }

    // ---- PERF-014: restricted content is never held behind a sync ------------------------------------------

    @Test fun `PERF-014 safety wiring - grids of a profile hiding any category keep Room's immediate refresh`() {
        for (vm in listOf("features/movies/MovieViewModel.kt", "features/series/SeriesViewModel.kt")) {
            val text = source(vm)
            // The effective sort is nullable until decided (default Date added / Playlist): the pager waits for it.
            assertTrue(vm, text.contains("val sort = args.sort ?: return@currentPages flowOf()"))
            // Phase 10O Stage 6A: the list runs on the authorized key (effectiveKey), never on the raw selection.
            assertTrue(vm, text.contains("val key = effectiveKey(args.key, rules)"))
            assertTrue(vm, text.contains("pagingSource(key, c, args.query, sort, coalesceDuringSync = rules.hiddenCategoryIds.isEmpty())"))
            assertTrue(vm, text.contains("if (coalesceDuringSync) tv.own.owntv.core.database.SyncCoalescedPagingSource(source) else source"))
            // Hidden and Kids-restricted categories rebuild the pager themselves, with no wait.
            assertTrue(vm, text.contains("_selected, rules, _search"))
            assertTrue(vm, text.contains("val rules = args.rules ?: return@currentPages flowOf()"))
            // Phase 10N: a profile that cannot be read counts as Kids.
            assertTrue(vm, text.contains("profile?.isKids != false"))
        }
    }

    @Test fun `PERF-014 safety - an unwrapped source refreshes on the commit even mid-sync`() {
        val gate = CatalogWriteGate()
        gate.begin("movies")
        var invalidated = false
        val raw = object : androidx.paging.PagingSource<Int, Int>() {
            override fun getRefreshKey(state: androidx.paging.PagingState<Int, Int>): Int? = null
            override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Int> = LoadResult.Page(emptyList(), null, null)
        }
        raw.registerInvalidatedCallback { invalidated = true }
        raw.invalidate() // Room's own source on a commit
        assertTrue(invalidated)
        assertTrue(gate.writing)
        gate.end()
    }
}
