package tv.own.owntv.core.repository

import android.content.Context
import androidx.room.withTransaction
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.BulkInsertHelper
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.features.settings.data.SettingsRepository
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPOutputStream

/**
 * Phase 4 — STORAGE-001 (cancelled/failed imports never pruned) and STORAGE-002 (stale rows above the 100k
 * tracker cap). The REAL [EpgRepository] and XmltvParser run against a real SQLite file ([JdbcEpgDao]); only the
 * network and Room's transaction wrapper are stand-ins. Synthetic data only.
 */
class EpgStorageTest {

    @get:Rule val tmp = TemporaryFolder()

    private val source = -3L
    private val other = -4L
    private val url = "http://guide.invalid/xmltv.php"
    private val hour = 60 * 60 * 1000L
    private val day = 24 * hour

    private lateinit var dao: JdbcEpgDao
    private lateinit var repo: EpgRepository
    private val http = mockk<HttpClient>()
    private var body: () -> InputStream = { ByteArrayInputStream(ByteArray(0)) }

    @Before
    fun setUp() {
        dao = JdbcEpgDao(tmp.newFile("owntv-test.db"))
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns tmp.newFolder("cache")
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.activeProfileId } returns flowOf(-1L)
        val channelDao = mockk<ChannelDao>(relaxed = true)
        coEvery { channelDao.allEpgChannelIds() } returns emptyList()
        val bulk = mockk<BulkInsertHelper>(relaxed = true)
        coEvery { bulk.tableIsEmpty(any()) } coAnswers { dao.count() == 0L }
        coEvery { bulk.withOptimizedBulkInsert<Any?>(any(), any(), any(), any(), any()) } coAnswers { arg<suspend () -> Any?>(4).invoke() }
        val db = mockk<OwnTVDatabase>(relaxed = true)
        mockkStatic("androidx.room.RoomDatabaseKt")
        coEvery { db.withTransaction(any<suspend () -> Any?>()) } coAnswers { arg<suspend () -> Any?>(1).invoke() }
        coEvery { http.get<Any?>(any(), any(), any(), any(), any(), any()) } coAnswers {
            arg<suspend (InputStream) -> Any?>(5).invoke(body())
        }
        repo = EpgRepository(dao, http, mockk<XtreamClient>(relaxed = true), channelDao, mockk<CustomizationStore>(relaxed = true), settings, context, db, bulk,
            walGuardOverride = tv.own.owntv.core.database.TestWalGuards.unlimited())
    }

    @After
    fun tearDown() {
        unmockkStatic("androidx.room.RoomDatabaseKt")
        dao.close()
    }

    // ---- Synthetic guides ----

    private val fmt = java.text.SimpleDateFormat("yyyyMMddHHmmss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
    private fun t(ms: Long) = fmt.format(java.util.Date(ms))

    /** [channels] channels × [perChannel] 30-minute programmes from 6 h ago, every start moved by [shiftMin]. */
    private fun guide(channels: Int, perChannel: Int, shiftMin: Int = 0, base: Long = baseStart, title: String = "P"): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).bufferedWriter().use { w ->
            w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tv>\n")
            for (c in 0 until channels) w.write("<channel id=\"ch$c\"><display-name>C$c</display-name></channel>\n")
            for (c in 0 until channels) {
                for (i in 0 until perChannel) {
                    val s = base + shiftMin * 60_000L + i * 30 * 60_000L
                    w.write("<programme channel=\"ch$c\" start=\"${t(s)} +0000\" stop=\"${t(s + 30 * 60_000L)} +0000\"><title>$title $i</title></programme>\n")
                }
            }
            w.write("</tv>\n")
        }
        return out.toByteArray()
    }

    /** Aligned to the second (XMLTV time resolution) so stored starts compare exactly. */
    private val baseStart = (System.currentTimeMillis() - 6 * hour) / 1000 * 1000

    private fun refresh(bytes: ByteArray): Int = runBlocking {
        body = { ByteArrayInputStream(bytes) }
        repo.refreshUrl(source, url, null)
    }

    private fun seedExpiredAndValid() {
        val now = System.currentTimeMillis()
        repeat(30) { dao.insert(source, "old$it", now - 10 * day, now - 9 * day) } // expired: past the 7-day window
        repeat(5) { dao.insert(other, "otherold$it", now - 10 * day, now - 9 * day) } // another playlist, expired
        dao.insert(source, "keep.catchup", now - 3 * day, now - 3 * day + hour) // catch-up, inside 7 days
        dao.insert(other, "other.valid", now, now + hour) // another playlist's current guide
    }

    // ---- STORAGE-001 ----

    @Test fun `a cancelled import still removes expired programmes and keeps valid and other playlists' rows`() = runBlocking {
        seedExpiredAndValid()
        val bytes = guide(40, 60) // big enough to need several batches
        var job: kotlinx.coroutines.Job? = null
        body = { object : InputStream() {
            val inner = java.util.zip.GZIPInputStream(ByteArrayInputStream(bytes))
            var n = 0
            override fun read(): Int { if (++n == 2_000) job?.cancel(CancellationException("stopped by Android")); return inner.read() }
            override fun read(b: ByteArray, off: Int, len: Int): Int { val r = inner.read(b, off, minOf(len, 64)); if (r > 0) { n += r; if (n in 2_000..2_063) job?.cancel(CancellationException("stopped by Android")) }; return r }
        } }
        job = launch(kotlinx.coroutines.Dispatchers.IO) { repo.refreshUrl(source, url, null) }
        job.join()
        assertTrue("the import was cancelled", job.isCancelled)
        assertTrue("it stopped part-way", dao.count("sourceId = $source AND epgChannelId LIKE 'ch%'") < 40L * 60)
        assertEquals("expired rows of every playlist removed", 0L, dao.count("stopMs < ${System.currentTimeMillis() - 7 * day}"))
        assertEquals("catch-up kept", 1L, dao.count("epgChannelId = 'keep.catchup'"))
        assertEquals("other playlist's guide kept", 1L, dao.count("epgChannelId = 'other.valid'"))
    }

    @Test fun `a failed download (nothing read) still prunes`() {
        seedExpiredAndValid()
        body = { throw IOException("network down") }
        assertThrows(IOException::class.java) { runBlocking { repo.refreshUrl(source, url, null) } }
        assertEquals(0L, dao.count("epgChannelId LIKE 'old%'"))
        assertEquals(1L, dao.count("epgChannelId = 'keep.catchup'"))
    }

    @Test fun `an interrupted download keeps the partial rows and the existing guide - no stale sweep`() {
        refresh(guide(30, 20))
        val before = dao.count("sourceId = $source")
        val bytes = guide(30, 20, shiftMin = 5)
        body = { object : InputStream() {
            val inner = java.util.zip.GZIPInputStream(ByteArrayInputStream(bytes))
            var n = 0
            override fun read(): Int { if (++n > bytes.size) throw IOException("connection reset"); return inner.read() }
        } }
        assertThrows(IOException::class.java) { runBlocking { repo.refreshUrl(source, url, null) } }
        assertTrue("existing guide not swept by a partial parse", dao.count("sourceId = $source") >= before)
    }

    @Test fun `a guide with nothing in the window still prunes expired rows`() {
        seedExpiredAndValid()
        val old = System.currentTimeMillis() - 20 * day
        body = { ByteArrayInputStream(guide(3, 2, base = old)) }
        assertThrows(EpgRepository.NoProgrammesInWindowException::class.java) { runBlocking { repo.refreshUrl(source, url, null) } }
        assertEquals(0L, dao.count("epgChannelId LIKE 'old%'"))
    }

    @Test fun `the expiry prune runs in bounded batches and stops when cancelled`() = runBlocking {
        val now = System.currentTimeMillis()
        dao.conn.autoCommit = false
        repeat(12_000) { dao.insert(source, "x${it % 50}", now - 10 * day + it, now - 9 * day + it) }
        dao.conn.commit(); dao.conn.autoCommit = true
        assertEquals(12_000, repo.pruneExpired(now))
        assertEquals("5000 + 5000 + 2000", 3, dao.pruneBatchCalls)
        assertEquals(0L, dao.count())
        // Cancelled after the first batch: it stops there, each batch already committed on its own.
        dao.conn.autoCommit = false
        repeat(12_000) { dao.insert(source, "y${it % 50}", now - 10 * day + it, now - 9 * day + it) }
        dao.conn.commit(); dao.conn.autoCommit = true
        var job: kotlinx.coroutines.Job? = null
        dao.afterPruneBatch = { job?.cancel() }
        job = launch(kotlinx.coroutines.Dispatchers.IO) { repo.pruneExpired(now) }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(7_000L, dao.count())
        assertEquals("ok", dao.conn.createStatement().use { it.executeQuery("PRAGMA integrity_check").use { rs -> rs.next(); rs.getString(1) } })
    }

    @Test fun `maintenance never overlaps an import`() = runBlocking {
        val gateHeld = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        body = { gateHeld.complete(Unit); runBlocking { release.await() }; ByteArrayInputStream(guide(2, 2)) }
        val import = async(kotlinx.coroutines.Dispatchers.IO) { repo.refreshUrl(source, url, null) }
        gateHeld.await()
        assertNull("busy: skipped, not waited for", repo.maintainWhenIdle { 1 })
        release.complete(Unit)
        import.await()
        assertEquals(1, repo.maintainWhenIdle { 1 })
    }

    // ---- STORAGE-002 ----

    @Test fun `a provider answer covering far fewer channels does not sweep the stored guide`() {
        refresh(guide(40, 10))
        val stored = dao.count("sourceId = $source")
        refresh(guide(10, 10, shiftMin = 5)) // a short answer: 10 of 40 channels
        assertTrue("the 30 missing channels kept", dao.count("sourceId = $source AND epgChannelId IN ('ch30', 'ch31')") > 0)
        assertTrue(dao.count("sourceId = $source") >= stored)
    }

    @Test fun `small guides keep the old exact behaviour - moved programmes replaced, no duplicates`() {
        refresh(guide(20, 20))
        refresh(guide(20, 20, shiftMin = 5))
        assertEquals(400L, dao.count("sourceId = $source"))
        assertEquals(0L, dao.overlaps(source))
    }

    data class Measure(val refresh: Int, val rows: Long, val overlaps: Long, val dbBytes: Long, val walBytes: Long, val freePages: Long, val importMs: Long, val heapMb: Long)

    /**
     * 150,000 programmes per refresh (1,500 channels × 100), every refresh moving all start times by 5 minutes —
     * the provider shape that made untracked channels keep both versions. Before Phase 4 the stored rows grew by
     * the untracked share on every refresh; now they stay at the feed size with no overlaps.
     */
    @Test fun `repeated 150k-programme refreshes stay at the feed size - no stale growth, no overlaps`() {
        val channels = 1_500
        val per = 100
        val feed = (channels * per).toLong()
        val rt = Runtime.getRuntime()
        val results = ArrayList<Measure>()
        for (r in 0 until 4) {
            val bytes = guide(channels, per, shiftMin = r * 5)
            System.gc()
            val started = System.nanoTime()
            refresh(bytes)
            val ms = (System.nanoTime() - started) / 1_000_000
            System.gc()
            val heap = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024) // retained after the import, not the peak
            val wal = java.io.File(dao.file.path + "-wal").length()
            results += Measure(r + 1, dao.count("sourceId = $source"), dao.overlaps(source), dao.file.length(), wal, dao.long("PRAGMA freelist_count"), ms, heap)
        }
        results.forEach { println("EPG_MEASURE $it") }
        for (m in results) {
            assertEquals("refresh ${m.refresh}: stored rows equal the feed", feed, m.rows)
            assertEquals("refresh ${m.refresh}: no overlapping duplicates", 0L, m.overlaps)
        }
        assertEquals("integrity", "ok", dao.conn.createStatement().use { it.executeQuery("PRAGMA integrity_check").use { rs -> rs.next(); rs.getString(1) } })
    }
}
