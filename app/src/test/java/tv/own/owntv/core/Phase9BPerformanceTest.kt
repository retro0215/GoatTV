package tv.own.owntv.core

import androidx.media3.exoplayer.ExoPlayer
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.sun.net.httpserver.HttpServer
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.CatalogWriteGate
import tv.own.owntv.core.database.SyncCoalescedPagingSource
import tv.own.owntv.core.database.recovery.DatabaseRecoveryState
import tv.own.owntv.core.database.recovery.RecoveryStartup
import tv.own.owntv.core.database.recovery.StartupDatabaseProbe
import tv.own.owntv.core.network.DnsAnswer
import tv.own.owntv.core.network.DnsAnswerCache
import tv.own.owntv.core.network.DnsConfig
import tv.own.owntv.core.network.DnsConfigHolder
import tv.own.owntv.features.home.HomeProviderLookups
import tv.own.owntv.features.multiscreen.MultiscreenBufferPolicy
import tv.own.owntv.features.multiscreen.MultiscreenState
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 9B: ANR-001 (startup probe), PERF-001/PERF-002 (Multiscreen players and buffers), PERF-014 (paged grids
 * during a sync), and the Phase 9A follow-ups (trailer lookups that failed, DNS record TTLs). Logic runs directly
 * on the JVM; Activity and ViewModel wiring that cannot run here is checked in source.
 */
class Phase9BPerformanceTest {

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @After fun resetProbe() = StartupDatabaseProbe.resetForTest()

    // ---- ANR-001: the startup probe ---------------------------------------------------------------------------

    @Test fun `ANR-001 - a slow database open no longer blocks the thread that waits for it`() {
        // One thread plays the main thread. With the old Thread.join, nothing else could run on it until the open
        // finished or 5 s passed; now the wait suspends and the "main thread" keeps working (drawing, input).
        val main = Executors.newSingleThreadExecutor()
        val dispatcher = main.asCoroutineDispatcher()
        val release = CountDownLatch(1)
        try {
            runBlocking(dispatcher) {
                val probe = async { StartupDatabaseProbe.run(slowAfterMs = 5_000, open = { release.await(5, TimeUnit.SECONDS) }) }
                val otherWork = CompletableDeferred<Unit>()
                launch { otherWork.complete(Unit) } // e.g. a frame or a key event
                withTimeout(1_000) { otherWork.await() }
                assertFalse("the probe is still waiting for the open", probe.isCompleted)
                release.countDown()
                assertEquals(StartupDatabaseProbe.Outcome.Healthy, probe.await())
            }
        } finally {
            release.countDown(); dispatcher.close(); main.shutdownNow()
        }
    }

    @Test fun `ANR-001 - the open runs on its own thread, never the waiting one`() = runBlocking {
        val caller = Thread.currentThread()
        var openThread: Thread? = null
        StartupDatabaseProbe.run(1_000, open = { openThread = Thread.currentThread() })
        assertNotEquals(caller, openThread)
    }

    @Test fun `ANR-001 - a slow open is reported as slow, and the probe waits for its real outcome (Phase 9C)`() = runBlocking {
        val release = CountDownLatch(1)
        val slow = AtomicInteger()
        val probe = async(kotlinx.coroutines.Dispatchers.Default) {
            StartupDatabaseProbe.run(200, open = { release.await(5, TimeUnit.SECONDS) }, onSlow = { slow.incrementAndGet() })
        }
        withTimeout(2_000) { while (slow.get() == 0) kotlinx.coroutines.delay(10) }
        assertFalse("not decided while the open is unresolved", probe.isCompleted)
        assertFalse(StartupDatabaseProbe.healthyInProcess)
        release.countDown()
        assertEquals(StartupDatabaseProbe.Outcome.Healthy, probe.await())
        assertEquals(1, slow.get())
        assertNull(StartupDatabaseProbe.errorOf(StartupDatabaseProbe.Outcome.Healthy))
    }

    @Test fun `ANR-001 - a failed open still reaches the recovery decision unchanged`() = runBlocking {
        val failure = IllegalStateException("synthetic open failure")
        val outcome = StartupDatabaseProbe.run(1_000, open = { throw failure })
        assertEquals(StartupDatabaseProbe.Outcome.Failed(failure), outcome)
        assertSame(failure, StartupDatabaseProbe.errorOf(outcome))
        assertTrue(RecoveryStartup.decide(DatabaseRecoveryState.Snapshot(), failure) is RecoveryStartup.Screen.OpenFailure)
        assertFalse("a failure never skips the next probe", StartupDatabaseProbe.healthyInProcess)
        assertTrue(StartupDatabaseProbe.needed(DatabaseRecoveryState.Snapshot()))
    }

    @Test fun `ANR-001 - recovery state still decides first, and a healthy process does not probe twice`() = runBlocking {
        val healthy = DatabaseRecoveryState.Snapshot()
        assertTrue(StartupDatabaseProbe.needed(healthy))
        assertFalse("damaged: never opened", StartupDatabaseProbe.needed(DatabaseRecoveryState.Snapshot(phase = DatabaseRecoveryState.Phase.CORRUPTION_DETECTED)))
        assertFalse("mid-repair: never opened", StartupDatabaseProbe.needed(DatabaseRecoveryState.Snapshot(phase = DatabaseRecoveryState.Phase.REPAIRING)))
        assertFalse("repair result: shown without a probe", StartupDatabaseProbe.needed(DatabaseRecoveryState.Snapshot(phase = DatabaseRecoveryState.Phase.RECOVERED)))
        val opens = AtomicInteger()
        assertEquals(StartupDatabaseProbe.Outcome.Healthy, StartupDatabaseProbe.run(1_000, open = { opens.incrementAndGet() }))
        assertFalse("an Activity recreation skips the probe", StartupDatabaseProbe.needed(healthy))
        assertFalse("but damage reported later still wins", StartupDatabaseProbe.needed(DatabaseRecoveryState.Snapshot(phase = DatabaseRecoveryState.Phase.FAILED)))
        assertEquals(1, opens.get())
    }

    @Test fun `ANR-001 wiring - no join on the main thread, splash held for the probe, onStart waits for the decision`() {
        val main = source("MainActivity.kt")
        assertFalse("no blocking join", main.contains(".join("))
        assertTrue(main.contains("private suspend fun probeDatabase(): Throwable?"))
        assertTrue(main.contains("StartupDatabaseProbe.run(DB_PROBE_SLOW_MS"))
        assertTrue(Regex("""lifecycleScope\.launch \{\s+val probeError = try \{ probeDatabase\(\) \} finally \{ probing = false \}\s+showStartupDestination\(recoveryState, snapshot, probeError\)""").containsMatchIn(main))
        assertTrue(main.contains("splash.setKeepOnScreenCondition { !contentReady && (probing || SystemClock.uptimeMillis() < splashDeadline) }"))
        assertTrue(main.contains("probing = true\n        lifecycleScope.launch"))
        // Recovery state is read and decided before anything else, as in DATA-001.
        val create = main.substringAfter("override fun onCreate(").substringBefore("private fun showStartupDestination(")
        assertTrue(create.indexOf("recoveryState.read()") < create.indexOf("StartupDatabaseProbe.needed(snapshot)"))
        // onStart's shell work waits for the destination; both destinations release it.
        val onStart = main.substringAfter("override fun onStart() {").substringBefore("private fun onStartAfterStartup()")
        assertTrue(Regex("""if \(!startupDecided\) \{\s+startPending = true\s+return\s+\}""").containsMatchIn(onStart))
        assertFalse(onStart.contains("checkAutoRefresh"))
        val after = main.substringAfter("private fun onStartAfterStartup() {").substringBefore("\n    }\n")
        assertTrue(after.contains("shellViewModel.checkAutoRefresh(includeStartup = false)"))
        val dest = main.substringAfter("private fun showStartupDestination(").substringBefore("private fun runPendingStart()")
        assertTrue(dest.trimStart().contains("startupDecided = true"))
        assertEquals("recovery screens and the shell both run a deferred onStart", 2, Regex("""runPendingStart\(\)""").findAll(dest).count())
        assertTrue(main.contains("if (startPending && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))"))
    }

    // ---- PERF-002: Multiscreen buffers -------------------------------------------------------------------------

    private val gb = 1024L * 1024 * 1024

    @Test fun `PERF-002 - low-memory boxes get the constrained buffers, not only the onn`() {
        val p = MultiscreenBufferPolicy
        assertTrue("onn (unchanged)", p.constrained("onn. 4K Streaming Box", lowRamDevice = false, totalMemBytes = 2 * gb))
        assertTrue("onn even if it reported more RAM", p.constrained("ONN. Pro", lowRamDevice = false, totalMemBytes = 4 * gb))
        assertTrue("platform low-RAM flag (a 1 GB stick)", p.constrained("AFTSSS", lowRamDevice = true, totalMemBytes = 1 * gb))
        assertTrue("the low-RAM flag alone is enough", p.constrained("AFTSSS", lowRamDevice = true, totalMemBytes = 0))
        assertTrue("even when the box reports more RAM", p.constrained("Synthetic box", lowRamDevice = true, totalMemBytes = 4 * gb))
        assertTrue("1.5 GB without the flag", p.constrained("Chromecast HD", lowRamDevice = false, totalMemBytes = 3 * gb / 2))
        assertFalse("3 GB and up keep the full buffers", p.constrained("SHIELD Android TV", lowRamDevice = false, totalMemBytes = 3 * gb))
        assertFalse("8 GB", p.constrained("sdk_google_atv", lowRamDevice = false, totalMemBytes = 8 * gb))
        assertFalse("unknown memory is not treated as low", p.constrained("Unknown", lowRamDevice = false, totalMemBytes = 0))
    }

    @Test fun `PERF-002 - the two buffer sets are exactly the ones Multiscreen already used`() {
        assertEquals(MultiscreenBufferPolicy.Buffers(2_500, 5_000, 1_000, 1_500, constrained = true), MultiscreenBufferPolicy.buffers(true))
        assertEquals(MultiscreenBufferPolicy.Buffers(5_000, 10_000, 1_500, 2_000, constrained = false), MultiscreenBufferPolicy.buffers(false))
    }

    @Test fun `PERF-002 wiring - the load control follows the policy, the model-name check is gone`() {
        val ms = source("features/multiscreen/MultiscreenScreen.kt")
        assertFalse(ms.contains("Build.MODEL.contains(\"onn.\""))
        assertTrue(ms.contains("val b = MultiscreenBufferPolicy.forDevice(context)"))
        assertTrue(ms.contains(".setLoadControl(buildMultiscreenLoadControl(context))"))
        val policy = source("features/multiscreen/MultiscreenBufferPolicy.kt")
        assertTrue(policy.contains("am?.isLowRamDevice == true"))
        // No picture-quality or tile-count change rides along.
        assertFalse(ms.contains("setMaxVideoSize"))
        assertFalse(policy.contains("setMaxVideoSize"))
    }

    // ---- PERF-001: Multiscreen player ownership (regression net for the existing pool) ------------------------

    private fun channel(id: Long) = tv.own.owntv.core.database.entity.ChannelEntity(
        id = id, sourceId = 1, categoryId = null, name = "Synthetic $id", streamUrl = "http://synthetic.invalid/$id",
    )

    private class PlayerLedger {
        val created = mutableMapOf<Long, ExoPlayer>()
        fun factory(): tv.own.owntv.features.multiscreen.MultiscreenPlayerFactory = { ch, _, _, _, _ ->
            mockk<ExoPlayer>(relaxed = true).also { created[ch.id] = it }
        }

        /** Phase 10E: tiles are built with their playlist and load themselves once; that load is forgotten here. */
        fun state() = MultiscreenState(factory(), kotlinx.coroutines.test.TestScope(), mediaItemFor = { _, _ -> mockk(relaxed = true) })
        fun forgetFirstLoads() = created.values.forEach {
            io.mockk.clearMocks(it, answers = false, recordedCalls = true, childMocks = false, verificationMarks = false, exclusionRules = false)
        }
    }

    private val source = tv.own.owntv.core.database.entity.SourceEntity(id = 1, name = "P", type = tv.own.owntv.core.model.SourceType.M3U, url = "")

    @Test fun `PERF-001 - one player per tile, freed on replace, removal and exit`() {
        val ledger = PlayerLedger()
        val state = ledger.state()
        val chs = (1L..4L).map(::channel)
        repeat(3) { chs.forEach { state.getOrCreatePlayer(it, source, tv.own.owntv.player.SurroundMode.AUTO, true) } } // recompositions
        assertEquals("four layouts' worth of tiles, never more players than tiles", 4, ledger.created.size)
        assertEquals(4, state.players.size)

        state.release(2) // Replace
        verify(exactly = 1) { ledger.created.getValue(2).release() }
        state.getOrCreatePlayer(channel(5), source, tv.own.owntv.player.SurroundMode.AUTO, true)
        assertEquals(setOf(1L, 3L, 4L, 5L), state.players.keys)

        state.releaseUnused(setOf(1L, 3L, 5L)) // tile removed
        verify(exactly = 1) { ledger.created.getValue(4).release() }

        state.releaseAll() // leaving Multiscreen
        listOf(1L, 3L, 5L).forEach { verify(exactly = 1) { ledger.created.getValue(it).release() } }
        verify(exactly = 1) { ledger.created.getValue(2).release() }
        assertTrue(state.players.isEmpty())
    }

    @Test fun `PERF-001 - fullscreen parks the hidden tiles' decoders and resumes them on return`() {
        val ledger = PlayerLedger()
        val state = ledger.state()
        (1L..4L).forEach { state.getOrCreatePlayer(channel(it), source, tv.own.owntv.player.SurroundMode.AUTO, true) }
        ledger.forgetFirstLoads()
        repeat(2) { state.setActive(setOf(3L)) } // fullscreen tile 3 (set twice: idempotent)
        listOf(1L, 2L, 4L).forEach { verify(exactly = 1) { ledger.created.getValue(it).stop() }; assertTrue(state.isParked(it)) }
        verify(exactly = 0) { ledger.created.getValue(3).stop() }
        state.setActive((1L..4L).toSet()) // back to the grid
        listOf(1L, 2L, 4L).forEach { verify(exactly = 1) { ledger.created.getValue(it).prepare() }; assertFalse(state.isParked(it)) }
        assertEquals("no player was rebuilt for the round trip", 4, ledger.created.size)
    }

    @Test fun `PERF-001 - exactly one tile is audible`() {
        val ledger = PlayerLedger()
        val state = ledger.state()
        (1L..4L).forEach { state.getOrCreatePlayer(channel(it), source, tv.own.owntv.player.SurroundMode.AUTO, true) }
        ledger.forgetFirstLoads()
        state.applyAudioFocus(2L)
        verify(exactly = 1) { ledger.created.getValue(2).volume = 1f }
        listOf(1L, 3L, 4L).forEach { verify(exactly = 1) { ledger.created.getValue(it).volume = 0f } }
    }

    @Test fun `PERF-001 wiring - previews stopped under the tiles, every player freed on exit`() {
        val ms = source("features/multiscreen/MultiscreenScreen.kt")
        val effect = ms.substringAfter("DisposableEffect(Unit) {\n        livePreviewEngine.setAudioSuspended(true)").substringBefore("DisposableEffect(channels)")
        assertTrue(effect.contains("mpvPlayer.stop()"))
        assertTrue(effect.contains("if (livePreviewEngine.currentUrl != null) livePreviewEngine.stop()"))
        assertTrue(effect.contains("msState.releaseAll()"))
        assertTrue(ms.contains("msState.releaseUnused(channels.map { it.id }.toSet())"))
        assertTrue(source("features/home/HomeScreen.kt").contains("onDispose { heroPreviewEngine.stop() }"))
    }

    // ---- PERF-014: paged grids during a sync --------------------------------------------------------------------

    /** Stands in for Room's LimitOffsetPagingSource: offset keys, and a commit invalidates every open source once. */
    private class FakeCatalog(var rows: List<Int>) {
        val open = mutableListOf<PagingSource<Int, Int>>()
        var queries = 0
        fun source(): PagingSource<Int, Int> = object : PagingSource<Int, Int>() {
            override fun getRefreshKey(state: PagingState<Int, Int>): Int? = state.anchorPosition
            override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Int> {
                if (invalid) return LoadResult.Invalid()
                queries++
                val from = params.key ?: 0
                val page = rows.drop(from).take(params.loadSize)
                return LoadResult.Page(page, prevKey = null, nextKey = (from + page.size).takeIf { page.isNotEmpty() && it < rows.size })
            }
        }.also { open += it }
        fun commit(newRows: List<Int>) {
            rows = newRows
            open.toList().forEach { it.invalidate() }
            open.removeAll { it.invalid }
        }
    }

    /** What the Pager does with an invalidated source: make a new one and load its first page again. */
    private class GridHarness(val factory: () -> PagingSource<Int, Int>) {
        var current: PagingSource<Int, Int>? = null
        var reloads = 0
        var shown: List<Int> = emptyList()
        private var pending = true
        fun pump() = runBlocking {
            while (pending) {
                pending = false
                val src = factory()
                src.registerInvalidatedCallback { pending = true }
                current = src
                reloads++
                val r = src.load(PagingSource.LoadParams.Refresh(null, 90, false))
                if (r is PagingSource.LoadResult.Page) shown = r.data
            }
        }
        /** A scroll: Paging invalidates the source itself when a load answers Invalid. */
        fun append(): PagingSource.LoadResult<Int, Int> = runBlocking {
            current!!.load(PagingSource.LoadParams.Append(90, 60, false))
                .also { if (it is PagingSource.LoadResult.Invalid) current!!.invalidate() }
        }
    }

    private fun syncOf(gate: CatalogWriteGate?, harness: GridHarness, catalog: FakeCatalog, total: Int, chunk: Int, start: Int = 0) {
        val counted = gate?.begin("movies") ?: false
        try {
            var n = start
            while (n < total) {
                n = minOf(total, n + chunk)
                catalog.commit((0 until n).toList())
                harness.pump()
            }
        } finally {
            if (counted) gate?.end()
            harness.pump()
        }
    }

    @Test fun `PERF-014 - a 170k re-sync reloads the grid once instead of once per chunk`() {
        val chunks = (170_000 + 4_999) / 5_000
        // Before: Room's source straight into the Pager.
        val beforeCatalog = FakeCatalog((0 until 170_000).toList())
        val before = GridHarness(beforeCatalog::source).also { it.pump() }
        val beforeStart = before.reloads
        syncOf(null, before, beforeCatalog, 170_000, 5_000)
        // After: the same, through the sync-aware wrapper.
        val gate = CatalogWriteGate()
        val afterCatalog = FakeCatalog((0 until 170_000).toList())
        val after = GridHarness { SyncCoalescedPagingSource(afterCatalog.source(), gate) }.also { it.pump() }
        val afterStart = after.reloads
        val queriesBefore = afterCatalog.queries
        syncOf(gate, after, afterCatalog, 170_000, 5_000)
        println("PERF-014 grid reloads during a 170k/5,000 re-sync: before=${before.reloads - beforeStart}, after=${after.reloads - afterStart}; page queries after=${afterCatalog.queries - queriesBefore}")
        assertEquals(chunks, before.reloads - beforeStart)
        assertEquals("one refresh when the bulk write ends", 1, after.reloads - afterStart)
        assertEquals(1, afterCatalog.queries - queriesBefore)
        assertEquals("the final catalogue is shown", (0 until 90).toList(), after.shown)
    }

    @Test fun `PERF-014 - a first import still fills an empty grid as titles arrive`() {
        val gate = CatalogWriteGate()
        val catalog = FakeCatalog(emptyList())
        val grid = GridHarness { SyncCoalescedPagingSource(catalog.source(), gate) }.also { it.pump() }
        assertTrue(gate.begin("movies"))
        catalog.commit((0 until 10_000).toList()); grid.pump()
        assertEquals("the first chunk appears during the sync", (0 until 90).toList(), grid.shown)
        val reloads = grid.reloads
        catalog.commit((0 until 20_000).toList()); grid.pump()
        assertEquals("then the grid holds still", reloads, grid.reloads)
        gate.end(); grid.pump()
        assertEquals(reloads + 1, grid.reloads)
    }

    @Test fun `PERF-014 - out-of-date pages are never extended, so two snapshots never mix`() {
        val gate = CatalogWriteGate()
        val catalog = FakeCatalog((0 until 1_000).toList())
        val grid = GridHarness { SyncCoalescedPagingSource(catalog.source(), gate) }.also { it.pump() }
        gate.begin("movies")
        catalog.commit((500 until 1_500).toList()); grid.pump()
        assertTrue("a scroll during the sync refreshes instead", grid.append() is PagingSource.LoadResult.Invalid)
        grid.pump()
        assertEquals((500 until 590).toList(), grid.shown)
        gate.end()
    }

    @Test fun `PERF-014 - the wrapper itself refuses to extend out-of-date pages, whatever the delegate does`() = runBlocking {
        // A delegate that keeps answering after it was invalidated (Room answers Invalid; this one does not).
        var rows = (0 until 1_000).toList()
        val delegate = object : PagingSource<Int, Int>() {
            override fun getRefreshKey(state: PagingState<Int, Int>): Int? = null
            override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Int> {
                val from = params.key ?: 0
                return LoadResult.Page(rows.drop(from).take(params.loadSize), null, from + params.loadSize)
            }
        }
        val gate = CatalogWriteGate()
        val wrapper = SyncCoalescedPagingSource(delegate, gate)
        assertTrue(wrapper.load(PagingSource.LoadParams.Refresh(null, 90, false)) is PagingSource.LoadResult.Page)
        gate.begin("movies")
        rows = (500 until 1_500).toList()
        delegate.invalidate()
        assertFalse("held during the sync", wrapper.invalid)
        assertTrue(wrapper.load(PagingSource.LoadParams.Append(90, 60, false)) is PagingSource.LoadResult.Invalid)
        gate.end()
        assertTrue("refreshed when the sync ends", wrapper.invalid)
    }

    @Test fun `PERF-014 - a failed or cancelled sync still releases the grid, and only the last writer does`() {
        val gate = CatalogWriteGate()
        val catalog = FakeCatalog((0 until 100).toList())
        val grid = GridHarness { SyncCoalescedPagingSource(catalog.source(), gate) }.also { it.pump() }
        assertTrue(gate.begin("series")) // another source is syncing at the same time
        val failed = runCatching {
            val counted = gate.begin("movies")
            try {
                catalog.commit((0 until 150).toList()); grid.pump()
                error("synthetic sync failure")
            } finally {
                if (counted) gate.end()
            }
        }
        assertTrue(failed.isFailure)
        grid.pump()
        assertEquals("the other writer is still running", 1, grid.reloads)
        gate.end()
        grid.pump()
        assertEquals(2, grid.reloads)
        assertFalse(gate.writing)
        gate.end(); gate.end() // unbalanced ends never go negative
        assertFalse(gate.writing)
    }

    @Test fun `PERF-014 - an EPG import does not hold the catalogue grids`() {
        val gate = CatalogWriteGate()
        assertFalse(gate.begin("epg_programmes"))
        val catalog = FakeCatalog((0 until 100).toList())
        val grid = GridHarness { SyncCoalescedPagingSource(catalog.source(), gate) }.also { it.pump() }
        catalog.commit((0 until 200).toList()); grid.pump()
        assertEquals(2, grid.reloads)
    }

    @Test fun `PERF-014 - the wrapper keeps Room's refresh key and frees Room's observer with it`() {
        val catalog = FakeCatalog((0 until 100).toList())
        val delegate = catalog.source()
        val wrapper = SyncCoalescedPagingSource(delegate, CatalogWriteGate())
        val state = PagingState<Int, Int>(emptyList(), anchorPosition = 42, config = PagingConfig(60), leadingPlaceholderCount = 0)
        assertEquals(42, wrapper.getRefreshKey(state))
        wrapper.invalidate()
        assertTrue(delegate.invalid)
    }

    @Test fun `PERF-014 wiring - bulk writes mark the gate in a finally, catalogue-only grids are wrapped`() {
        val bulk = source("core/database/BulkInsertHelper.kt")
        assertTrue(Regex("""val countedWrite = catalogWrites\.begin\(table\)\s+try \{\s+return block\(\)\s+\} finally \{\s+if \(countedWrite\) catalogWrites\.end\(\)""").containsMatchIn(bulk))
        for ((vm, dao) in listOf("features/movies/MovieViewModel.kt" to "movieDao", "features/series/SeriesViewModel.kt" to "seriesDao")) {
            val text = source(vm)
            val fn = text.substringAfter("private fun pagingSource(").substringBefore("\n    }\n")
            assertEquals(vm, 10, Regex("""catalogOnly\($dao\.""").findAll(fn).count()) // + the folder A–Z query (SERIES-AZ-ORDER-001)
            // PERF-012 (Phase 10J): the two "All" searches are still catalogue-only and still wrapped; the wrapped
            // source is now the direct-count one (Room's own as the fallback).
            assertTrue(vm, Regex("""LiveKey\.All, LiveKey\.Catchup -> catalogOnly\(\s+searchPaging\?\.""").containsMatchIn(fn))
            assertTrue(fn.contains("tv.own.owntv.core.database.SyncCoalescedPagingSource(source)"))
            for (userState in listOf("pagingFavoritesManual", "pagingHistory", "pagingByCategoryManual", "searchFavorites", "searchHistory", "customCategoryDao.")) {
                fn.lines().filter { it.contains(userState) }.forEach { line ->
                    assertFalse("$vm keeps Room's own source for $userState", line.contains("catalogOnly("))
                }
            }
        }
    }

    // ---- Phase 9A follow-up: trailer lookups that failed or were cancelled --------------------------------------

    @Test fun `PERF-009 follow-up - a failed or cancelled lookup is retried, an answer is final`() {
        val lookups = HomeProviderLookups()
        assertTrue(lookups.begin("movie:1:42"))
        assertFalse("never two lookups of one title at once", lookups.begin("movie:1:42"))
        lookups.finish("movie:1:42", gotAnswer = false) // network failure or the dwell was cancelled
        assertTrue("the next dwell tries again", lookups.begin("movie:1:42"))
        lookups.finish("movie:1:42", gotAnswer = true)
        assertFalse("answered: no more provider requests this session", lookups.begin("movie:1:42"))
    }

    @Test fun `PERF-009 follow-up wiring - the lookup ends in a finally and only an answer counts`() {
        // Trailer Stage 1: the lookup moved into HomeTrailerResolver (behaviour in HomeTrailerStage1Test); the view
        // model still decides what counts as an answer.
        val resolver = source("features/home/HomeTrailerPrefetch.kt")
        val block = resolver.substringAfter("lookups.begin(title.lookupKey)) {").substringBefore("val youtubeId = ")
        assertTrue(Regex("""\} finally \{\s+lookups\.finish\(title\.lookupKey, answered\)""").containsMatchIn(block))
        val vm = source("features/home/HomeViewModel.kt")
        val fetch = vm.substringAfter("override suspend fun fetchProvider()").substringBefore("override fun epoch()")
        assertTrue(fetch.contains("answered = it != null && !movieRepository.isStale(it)"))
        assertTrue(fetch.contains("val answered = seriesRepository.loadEpisodesWithInfo(item) != null"))
    }

    // ---- Phase 9A follow-up: DNS record TTLs ------------------------------------------------------------------

    private val testNet = byteArrayOf(192.toByte(), 0, 2, 10)

    private fun answerA(query: ByteArray, ip: ByteArray, ttl: Int): ByteArray {
        val question = query.copyOfRange(12, query.size)
        val buf = ByteBuffer.allocate(12 + question.size + 16)
        buf.putShort(0).putShort(0x8180.toShort()).putShort(1).putShort(1).putShort(0).putShort(0)
        buf.put(question)
        buf.putShort(0xC00C.toShort()).putShort(1).putShort(1).putInt(ttl).putShort(4).put(ip)
        return buf.array()
    }

    @Test fun `DNS follow-up - the record TTL is read from wire and JSON answers`() {
        val q = DnsConfigHolder.buildDnsQuery("synthetic-host.invalid", id = 0)
        val wire = DnsConfigHolder.parseDnsAnswer(answerA(q, testNet, ttl = 7), expectedId = 0)
        assertEquals(listOf("192.0.2.10"), wire.addresses.map { it.hostAddress })
        assertEquals(7L, wire.minTtlSecs)
        val json = DnsConfigHolder.parseDohJsonAnswer("""{"Answer":[{"type":5,"TTL":1,"data":"alias.invalid."},{"type":1,"TTL":12,"data":"192.0.2.10"},{"type":1,"TTL":4,"data":"192.0.2.11"}]}""")
        assertEquals(2, json.addresses.size)
        assertEquals("the CNAME's TTL is not an address TTL", 4L, json.minTtlSecs)
        assertEquals(DnsAnswer(json.addresses + wire.addresses, 4L), DnsAnswer.merge(json, wire))
        assertEquals("an empty half's TTL does not count", 7L, DnsAnswer.merge(DnsAnswer(emptyList(), 0), wire).minTtlSecs)
        // The address-only parsers are unchanged.
        assertEquals(wire.addresses, DnsConfigHolder.parseDnsResponse(answerA(q, testNet, ttl = 7), expectedId = 0))
    }

    @Test fun `DNS follow-up - the cache never outlives a shorter record TTL`() {
        var now = 0L
        val cache = DnsAnswerCache(ttlMs = 30_000, nowMs = { now })
        val a = listOf(InetAddress.getByAddress(testNet))
        cache.put("short", a, recordTtlSecs = 5)
        cache.put("long", a, recordTtlSecs = 3_600)
        cache.put("zero", a, recordTtlSecs = 0)
        cache.put("none", a)
        assertNull("TTL 0 means do not cache", cache.get("zero"))
        now = 4_999
        assertEquals(a, cache.get("short"))
        now = 5_000
        assertNull("expired with its record", cache.get("short"))
        assertEquals(a, cache.get("long"))
        now = 30_000
        assertNull("still capped at 30 s", cache.get("long"))
        assertNull(cache.get("none"))
    }

    @Test fun `DNS follow-up - end to end, a TTL-0 answer is asked for again on the next connection`() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val requests = AtomicInteger()
        server.createContext("/dns-query") { ex ->
            requests.incrementAndGet()
            val dns = ex.requestURI.rawQuery?.split('&')?.firstOrNull { it.startsWith("dns=") }?.removePrefix("dns=")
            val query = dns?.let { Base64.getUrlDecoder().decode(it) }
            val qtype = query?.let { ((it[it.size - 4].toInt() and 0xFF) shl 8) or (it[it.size - 3].toInt() and 0xFF) }
            if (query == null || qtype != 1) ex.sendResponseHeaders(500, -1) else {
                val body = answerA(query, testNet, ttl = 0)
                ex.responseHeaders.add("Content-Type", "application/dns-message")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            ex.close()
        }
        server.start()
        try {
            val holder = DnsConfigHolder(emptyFlow(), DnsConfig(enabled = true, dohUrl = "http://127.0.0.1:${server.address.port}/dns-query"), fallbackToSystem = false)
            holder.dns.lookup("synthetic-host.invalid")
            val first = requests.get()
            holder.dns.lookup("synthetic-host.invalid")
            assertTrue("a record that may not be cached is not cached", requests.get() > first)
        } finally {
            server.stop(0)
        }
    }
}
