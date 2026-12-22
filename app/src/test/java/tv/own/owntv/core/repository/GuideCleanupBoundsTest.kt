package tv.own.owntv.core.repository

import android.content.Context
import androidx.room.withTransaction
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.BulkInsertHelper
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.TestWalGuards
import tv.own.owntv.core.database.WalGuard
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.epg.GuidePrune
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.features.settings.data.SettingsRepository
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.GZIPOutputStream

/**
 * Phase 10O follow-up, from the onn (2026-12-02): a Guide sync took 25.7 minutes. The in-memory change tracker held
 * 100,000 programmes, so every programme after that (570,000 of 670,672) was rewritten on every sync, and the
 * channels past the cap were then swept one by one with no budget, no storage guard and no progress: 1,379,935 rows
 * in 15.6 minutes. The REAL [EpgRepository] and XmltvParser on a real SQLite file ([JdbcEpgDao]); small caps and
 * budgets stand in for the device's sizes. Synthetic data only.
 */
class GuideCleanupBoundsTest {

    @get:Rule val tmp = TemporaryFolder()

    private val source = -3L
    private val url = "http://guide.invalid/xmltv.php"
    private val hour = 60 * 60 * 1000L
    private val day = 24 * hour
    private val unbounded = GuidePrune.Budget(maxBatches = Int.MAX_VALUE, maxMs = Long.MAX_VALUE)

    private lateinit var dao: JdbcEpgDao
    private lateinit var lastChannelDao: ChannelDao
    private var body: () -> InputStream = { ByteArrayInputStream(ByteArray(0)) }

    private fun repo(budgets: EpgRepository.Budgets, guard: WalGuard = TestWalGuards.unlimited(), catalogBusy: () -> Boolean = { false }, epgIds: List<String> = emptyList()): EpgRepository {
        if (!::dao.isInitialized) dao = JdbcEpgDao(tmp.newFile("owntv-test.db"))
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns tmp.newFolder()
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.activeProfileId } returns flowOf(-1L)
        val channelDao = mockk<ChannelDao>(relaxed = true)
        coEvery { channelDao.allEpgChannelIds() } returns epgIds
        lastChannelDao = channelDao
        val bulk = mockk<BulkInsertHelper>(relaxed = true)
        coEvery { bulk.tableIsEmpty(any()) } coAnswers { dao.count() == 0L }
        coEvery { bulk.withOptimizedBulkInsert<Any?>(any(), any(), any(), any(), any()) } coAnswers { arg<suspend () -> Any?>(4).invoke() }
        val db = mockk<OwnTVDatabase>(relaxed = true)
        mockkStatic("androidx.room.RoomDatabaseKt")
        coEvery { db.withTransaction(any<suspend () -> Any?>()) } coAnswers { arg<suspend () -> Any?>(1).invoke() }
        val http = mockk<HttpClient>()
        coEvery { http.get<Any?>(any(), any(), any(), any(), any(), any()) } coAnswers { arg<suspend (InputStream) -> Any?>(5).invoke(body()) }
        return EpgRepository(dao, http, mockk<XtreamClient>(relaxed = true), channelDao, mockk<CustomizationStore>(relaxed = true), settings, context, db, bulk,
            walGuardOverride = guard, budgets = budgets, catalogBusy = catalogBusy)
    }

    private fun budgets(cap: Int = 200, sweep: GuidePrune.Budget = unbounded, pre: GuidePrune.Budget = unbounded, prune: GuidePrune.Budget = unbounded, maxDeferMs: Long = 2_000L) =
        EpgRepository.Budgets(preImportPrune = pre, prune = prune, staleSweep = sweep, trackerCap = cap, maxDeferMs = maxDeferMs, deferPollMs = 5L)

    @After fun tearDown() {
        unmockkStatic("androidx.room.RoomDatabaseKt")
        if (::dao.isInitialized) dao.close()
    }

    // ---- Synthetic guides ----

    private val fmt = java.text.SimpleDateFormat("yyyyMMddHHmmss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
    private fun t(ms: Long) = fmt.format(java.util.Date(ms))
    private val baseStart = (System.currentTimeMillis() - 6 * hour) / 1000 * 1000

    /**
     * [channels] × [perChannel] 30-minute programmes, starts moved by [shiftMin]. [split] lists each channel's first
     * half, then every channel's second half: a feed that comes back to channels it already left.
     */
    private fun guide(channels: Int, perChannel: Int, shiftMin: Int = 0, split: Boolean = false, channelTags: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).bufferedWriter().use { w ->
            w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tv>\n")
            if (channelTags) for (c in 0 until channels) w.write("<channel id=\"ch$c\"><display-name>C$c</display-name></channel>\n")
            fun p(c: Int, i: Int) {
                val s = baseStart + shiftMin * 60_000L + i * 30 * 60_000L
                w.write("<programme channel=\"ch$c\" start=\"${t(s)} +0000\" stop=\"${t(s + 30 * 60_000L)} +0000\"><title>P $i</title></programme>\n")
            }
            val halves = if (split) listOf(0 until perChannel / 2, perChannel / 2 until perChannel) else listOf(0 until perChannel)
            for (range in halves) for (c in 0 until channels) for (i in range) p(c, i)
            w.write("</tv>\n")
        }
        return out.toByteArray()
    }

    private fun refresh(r: EpgRepository, bytes: ByteArray): Int = runBlocking {
        body = { ByteArrayInputStream(bytes) }
        r.refreshUrl(source, url, null)
    }

    private fun integrity() = dao.conn.createStatement().use { it.executeQuery("PRAGMA integrity_check").use { rs -> rs.next(); rs.getString(1) } }

    /** Rows the feed does not carry: on the feed's channels, one second apart from 7 minutes past its first start (never on its grids). */
    private fun seedStale(channels: Int, perChannel: Int) {
        require(perChannel < 13 * 60)
        dao.conn.autoCommit = false
        for (c in 0 until channels) for (i in 0 until perChannel) {
            val s = baseStart + 7 * 60_000L + i * 1_000L
            dao.insert(source, "ch$c", s, s + 1_000L)
        }
        dao.conn.commit(); dao.conn.autoCommit = true
    }

    /** Rows on neither the feed's grid nor its 5-minute-shifted grid. */
    private fun stale() = dao.count("sourceId = $source AND (startMs - $baseStart) % 1800000 NOT IN (0, 300000)")

    // ---- The change tracker ----

    @Test fun `an unchanged guide past the tracker cap writes nothing on the next import`() {
        val r = repo(budgets(cap = 200))
        refresh(r, guide(40, 50)) // 2,000 programmes: ten times the cap
        val written = dao.programmesWritten
        refresh(r, guide(40, 50))
        assertEquals("unchanged programmes are skipped, not rewritten", 0L, dao.programmesWritten - written)
        assertEquals(2_000L, dao.count("sourceId = $source"))
    }

    @Test fun `moved programmes past the cap are replaced exactly, nothing left behind`() {
        val r = repo(budgets(cap = 200))
        refresh(r, guide(40, 50))
        refresh(r, guide(40, 50, shiftMin = 5))
        assertEquals(2_000L, dao.count("sourceId = $source"))
        assertEquals(0L, dao.overlaps(source))
        assertEquals("every start is the new one", 2_000L, dao.count("sourceId = $source AND (startMs - $baseStart) % 1800000 = 300000"))
    }

    @Test fun `a feed that comes back to channels it already left stays exact`() {
        val r = repo(budgets(cap = 200))
        refresh(r, guide(40, 50, split = true))
        assertEquals(2_000L, dao.count("sourceId = $source"))
        refresh(r, guide(40, 50, split = true)) // nothing removed: every first half reappears with its second half
        assertEquals(2_000L, dao.count("sourceId = $source"))
        refresh(r, guide(40, 50, shiftMin = 5, split = true))
        assertEquals(2_000L, dao.count("sourceId = $source"))
        assertEquals(0L, dao.overlaps(source))
        assertEquals("ok", integrity())
    }

    @Test fun `a revisited channel that no longer carries some programmes still loses them`() {
        val r = repo(budgets(cap = 10_000))
        refresh(r, guide(10, 20, split = true))
        seedStale(10, 4)
        refresh(r, guide(10, 20, split = true))
        assertEquals(0L, stale())
        assertEquals(200L, dao.count("sourceId = $source"))
    }

    // ---- The stale sweep ----

    @Test fun `the stale sweep is bounded per import and the next import continues`() {
        val r = repo(budgets(cap = 100_000, sweep = GuidePrune.Budget(maxBatches = 2, maxMs = Long.MAX_VALUE)))
        refresh(r, guide(30, 20))
        seedStale(30, 700) // 21,000 rows the feed does not carry
        refresh(r, guide(30, 20))
        assertEquals("two batches of 5,000 this run", 11_000L, stale())
        refresh(r, guide(30, 20))
        assertEquals(1_000L, stale())
        refresh(r, guide(30, 20))
        assertEquals(0L, stale())
        assertEquals("the feed itself is complete every time", 600L, dao.count("sourceId = $source AND (startMs - $baseStart) % 1800000 = 0"))
    }

    @Test fun `channels past the cap are swept within the same budget`() {
        val r = repo(budgets(cap = 50, sweep = GuidePrune.Budget(maxBatches = 1, maxMs = Long.MAX_VALUE)))
        refresh(r, guide(30, 20))
        seedStale(30, 400) // 12,000
        refresh(r, guide(30, 20))
        assertTrue("one budgeted batch, not all 12,000 at once: ${stale()}", stale() in 1L..7_000L)
    }

    @Test fun `the sweep checkpoints the log after every batch`() {
        val wal = TestWalGuards.JdbcWal(freshDaoConn(), Long.MAX_VALUE)
        val r = repo(budgets(cap = 100_000), WalGuard(wal))
        refresh(r, guide(30, 20))
        seedStale(30, 700)
        val before = wal.checkpoints
        refresh(r, guide(30, 20))
        assertEquals(0L, stale())
        assertTrue("checkpoints during the run: ${wal.checkpoints - before}", wal.checkpoints - before >= 5)
    }

    private fun freshDaoConn(): java.sql.Connection {
        dao = JdbcEpgDao(tmp.newFile("owntv-wal.db"))
        return dao.conn
    }

    @Test fun `a storage stop in the sweep keeps the completed import and the run still succeeds`() {
        val wal = TestWalGuards.JdbcWal(freshDaoConn(), Long.MAX_VALUE)
        val r = repo(budgets(cap = 100_000), WalGuard(wal))
        refresh(r, guide(30, 20))
        seedStale(30, 700)
        dao.afterDeleteByIds = { wal.free = 10L * 1024 * 1024 } // the volume fills up once the sweep starts
        val written = refresh(r, guide(30, 20, shiftMin = 5)) // returns normally: the guide itself is complete
        assertEquals(600, written)
        assertEquals(600L, dao.count("sourceId = $source AND (startMs - $baseStart) % 1800000 = 300000"))
        assertTrue("the sweep stopped early", stale() > 0)
        assertEquals("ok", integrity())
    }

    @Test fun `cancelled during the sweep, the imported guide stays`() = runBlocking {
        val r = repo(budgets(cap = 100_000))
        refresh(r, guide(30, 20))
        seedStale(30, 700)
        var job: kotlinx.coroutines.Job? = null
        dao.afterDeleteByIds = { job?.cancel(CancellationException("stopped by Android")) }
        body = { ByteArrayInputStream(guide(30, 20, shiftMin = 5)) }
        job = launch(kotlinx.coroutines.Dispatchers.IO) { r.refreshUrl(source, url, null) }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(600L, dao.count("sourceId = $source AND (startMs - $baseStart) % 1800000 = 300000"))
        assertTrue(stale() > 0)
        assertEquals("ok", integrity())
    }

    // ---- The expiry prune around an import ----

    @Test fun `the pre-import prune keeps to its short budget and the prune after the import continues`() {
        val r = repo(budgets(cap = 100_000, pre = GuidePrune.Budget(maxBatches = 2, maxMs = Long.MAX_VALUE), prune = GuidePrune.Budget(maxBatches = 3, maxMs = Long.MAX_VALUE)))
        val now = System.currentTimeMillis()
        dao.conn.autoCommit = false
        repeat(30_000) { dao.insert(source, "x${it % 50}", now - 10 * day + it, now - 9 * day + it) }
        dao.conn.commit(); dao.conn.autoCommit = true
        refresh(r, guide(5, 4))
        assertEquals("2 batches before, 3 after", 5, dao.pruneBatchCalls)
        assertEquals(5_000L, dao.count("stopMs < ${now - 7 * day}"))
    }

    // ---- Giving way to catalogue writes (4.2x slower catalogue writes on the onn while the prune deleted) ----

    private fun seedExpired(rows: Int = 12_000) {
        val now = System.currentTimeMillis()
        if (!::dao.isInitialized) dao = JdbcEpgDao(tmp.newFile("owntv-test.db"))
        dao.conn.autoCommit = false
        repeat(rows) { dao.insert(source, "x${it % 50}", now - 10 * day + it, now - 9 * day + it) }
        dao.conn.commit(); dao.conn.autoCommit = true
    }

    private fun expired() = dao.count("stopMs < ${System.currentTimeMillis() - 7 * day}")

    private fun guardWithFree(free: Long) = WalGuard(object : WalGuard.Wal {
        override fun checkpointPassive(): WalGuard.Checkpoint? = null
        override fun pageSize(): Long = 4096
        override fun freeBytes(): Long = free
    })

    @Test fun `while a catalogue sync writes, the pre-import prune waits for after the import`() {
        seedExpired()
        val r = repo(budgets(cap = 100_000), catalogBusy = { dao.programmesWritten == 0L }) // busy until the guide starts writing
        val writtenAtEachPrune = mutableListOf<Long>()
        dao.afterPruneBatch = { writtenAtEachPrune += dao.programmesWritten }
        refresh(r, guide(5, 4))
        assertTrue("pruned", writtenAtEachPrune.isNotEmpty())
        assertTrue("never before the import wrote: $writtenAtEachPrune", writtenAtEachPrune.all { it > 0 })
        assertEquals(0L, expired())
    }

    @Test fun `guide deletions wait while catalogue writes run and continue when they end`() = runBlocking {
        seedExpired()
        val until = System.nanoTime() + 300_000_000L
        val r = repo(budgets(cap = 100_000, maxDeferMs = 10_000), catalogBusy = { System.nanoTime() < until })
        val started = System.nanoTime()
        assertEquals(12_000, r.pruneExpired())
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("waited for the catalogue writes: $ms ms", ms >= 250)
        assertTrue("and no longer: $ms ms", ms < 5_000)
    }

    /** The timeout turns a missing limit into a failure, not a hang. */
    @Test(timeout = 20_000) fun `guide deletions are never starved - after the per-run limit they go ahead`() = runBlocking {
        seedExpired()
        val r = repo(budgets(cap = 100_000, maxDeferMs = 300), catalogBusy = { true })
        val started = System.nanoTime()
        assertEquals(12_000, r.pruneExpired())
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("waited about the limit once, not per batch: $ms ms", ms in 250..3_000)
    }

    @Test(timeout = 20_000) fun `when storage is short the deletions never wait`() {
        seedExpired()
        val r = repo(budgets(cap = 100_000, maxDeferMs = 60_000), guardWithFree(512L * 1024 * 1024), catalogBusy = { true })
        val writtenAtEachPrune = mutableListOf<Long>()
        dao.afterPruneBatch = { writtenAtEachPrune += dao.programmesWritten }
        val started = System.nanoTime()
        refresh(r, guide(5, 4))
        assertTrue("no waiting", (System.nanoTime() - started) / 1_000_000 < 30_000)
        assertEquals("the pre-import prune ran first, as before", 0L, writtenAtEachPrune.first())
        assertEquals(0L, expired())
    }

    @Test fun `cancelled while waiting, it stops at once`() = runBlocking {
        seedExpired()
        val r = repo(budgets(cap = 100_000, maxDeferMs = 600_000), catalogBusy = { true })
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { r.pruneExpired() }
        kotlinx.coroutines.delay(150)
        val started = System.nanoTime()
        job.cancel()
        job.join()
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
        assertEquals("nothing deleted while it waited", 12_000L, expired())
    }

    @Test fun `what a stopped run left is removed by the next run, in a new process`() = runBlocking {
        seedExpired()
        val first = repo(budgets(cap = 100_000, maxDeferMs = 600_000), catalogBusy = { true })
        val job = launch(kotlinx.coroutines.Dispatchers.IO) { first.pruneExpired() }
        kotlinx.coroutines.delay(100)
        job.cancel(); job.join() // the process ends while it waited
        val next = repo(budgets(cap = 100_000)) // a new instance on the same database, no catalogue sync running
        assertEquals(12_000, next.pruneExpired())
        assertEquals(0L, expired())
    }

    // ---- Filling channels from the cached feed ----

    @Test fun `a cache fill for many channels checkpoints as it goes and stops on low storage`() {
        val wal = TestWalGuards.JdbcWal(freshDaoConn(), Long.MAX_VALUE)
        val r = repo(budgets(cap = 100_000), WalGuard(wal))
        refresh(r, guide(300, 20)) // 6,000 programmes; the download is kept as the cache
        val ids = (0 until 300).map { "ch$it" }.toSet()
        val before = wal.checkpoints
        assertTrue(runBlocking { r.storeProgrammesForIdsFromCache(ids) })
        assertTrue("a check after 5,000 rows and one at the end: ${wal.checkpoints - before}", wal.checkpoints - before >= 2)
        assertEquals(6_000L, dao.count("sourceId = $source"))
        wal.free = 10L * 1024 * 1024
        org.junit.Assert.assertThrows(WalGuard.StorageGuardException::class.java) { runBlocking { r.storeProgrammesForIdsFromCache(ids) } }
        assertEquals("each channel is replaced whole: nothing lost", 6_000L, dao.count("sourceId = $source"))
    }

    @Test fun `a cache fill keeps the same past as the import (P2-C)`() {
        val r = repo(budgets(cap = 100_000), epgIds = listOf("ch0", "ch1", "ch2")) // filtered, as with a real playlist
        // 40 half-hour programmes from 18 h ago: the first 24 ended 6 h ago or earlier, so a channel without catch-up keeps 16.
        refresh(r, guide(3, 40, shiftMin = -12 * 60))
        assertEquals(48L, dao.count("sourceId = $source"))
        // Before the fix the fill wrote all 120 back, and the next sync removed them again, after every catalogue sync.
        assertTrue(runBlocking { r.storeProgrammesForIdsFromCache(setOf("ch0", "ch1", "ch2")) })
        assertEquals(48L, dao.count("sourceId = $source"))
        assertEquals(0L, dao.count("sourceId = $source AND stopMs <= ${System.currentTimeMillis() - 6 * hour}"))
    }

    @Test fun `the gap fill waits for no import - it skips while one is writing (P2-C)`() = runBlocking {
        val r = repo(budgets(cap = 100_000), epgIds = listOf("ch0"))
        refresh(r, guide(1, 10)) // the table is not empty, so only the gate can stop the fill
        val release = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val feed = ByteArrayInputStream(guide(1, 10)) // the same feed, held back until released
        body = { object : InputStream() { override fun read(): Int { entered.countDown(); release.await(); return feed.read() } } }
        val import = launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { r.refreshUrl(source, url, null) } }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(0, r.fillGuideGapsForSource(1L))
        io.mockk.coVerify(exactly = 0) { lastChannelDao.epgChannelIdsWithoutProgrammes(any()) }
        release.countDown(); import.join()
        r.fillGuideGapsForSource(1L) // with the import done it looks again
        io.mockk.coVerify(exactly = 1) { lastChannelDao.epgChannelIdsWithoutProgrammes(1L) }
    }

    // ---- Channels that left the feed ----

    @Test fun `channels that left the feed are removed in small statements`() {
        val r = repo(budgets(cap = 100_000))
        refresh(r, guide(60, 5))
        refresh(r, guide(30, 5)) // 30 channels left: two statements of at most 20
        assertEquals(0L, dao.count("sourceId = $source AND epgChannelId IN ('ch30', 'ch59')"))
        assertEquals(150L, dao.count("sourceId = $source"))
        assertEquals("30 channels in statements of 20", 2, dao.deleteForChannelsCalls)
    }

    @Test fun `a feed without channel entries never removes the guide it just imported`() {
        val r = repo(budgets(cap = 100_000))
        refresh(r, guide(30, 10))
        refresh(r, guide(30, 10, shiftMin = 5, channelTags = false))
        assertEquals("the new guide is kept", 300L, dao.count("sourceId = $source AND (startMs - $baseStart) % 1800000 = 300000"))
    }
}
