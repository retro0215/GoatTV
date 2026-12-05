package tv.own.owntv.core.repository

import android.content.Context
import androidx.room.withTransaction
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.BulkInsertHelper
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.TestWalGuards
import tv.own.owntv.core.database.WalGuard
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.epg.GuidePrune
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.features.settings.data.SettingsRepository
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.GZIPOutputStream

/**
 * Phase 10O: the guide's writes and the device's storage. The REAL [EpgRepository] and XmltvParser run against a real
 * SQLite file ([JdbcEpgDao]) and a [WalGuard] on the same connection; free space is a stand-in. Synthetic data only.
 * On the onn the pre-import prune ran 18 minutes until the storage was full, and the import then started anyway.
 */
class EpgStorageGuardTest {

    @get:Rule val tmp = TemporaryFolder()

    private val source = -3L
    private val url = "http://guide.invalid/xmltv.php"
    private val hour = 60 * 60 * 1000L
    private val day = 24 * hour

    private lateinit var dao: JdbcEpgDao
    private lateinit var wal: TestWalGuards.JdbcWal
    private val http = mockk<HttpClient>()
    private var body: () -> InputStream = { ByteArrayInputStream(ByteArray(0)) }

    @Before fun setUp() {
        dao = JdbcEpgDao(tmp.newFile("owntv-guard.db"))
        wal = TestWalGuards.JdbcWal(dao.conn)
        mockkStatic("androidx.room.RoomDatabaseKt")
        coEvery { http.get<Any?>(any(), any(), any(), any(), any(), any()) } coAnswers { arg<suspend (InputStream) -> Any?>(5).invoke(body()) }
    }

    @After fun tearDown() {
        unmockkStatic("androidx.room.RoomDatabaseKt")
        dao.close()
    }

    private fun repo(epgDao: EpgDao = dao, guard: WalGuard = WalGuard(wal)): EpgRepository {
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns tmp.newFolder()
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.activeProfileId } returns flowOf(-1L)
        val channelDao = mockk<ChannelDao>(relaxed = true)
        coEvery { channelDao.allEpgChannelIds() } returns emptyList()
        val bulk = mockk<BulkInsertHelper>(relaxed = true)
        coEvery { bulk.tableIsEmpty(any()) } coAnswers { dao.count() == 0L }
        coEvery { bulk.withOptimizedBulkInsert<Any?>(any(), any(), any(), any(), any()) } coAnswers { arg<suspend () -> Any?>(4).invoke() }
        val db = mockk<OwnTVDatabase>(relaxed = true)
        coEvery { db.withTransaction(any<suspend () -> Any?>()) } coAnswers { arg<suspend () -> Any?>(1).invoke() }
        return EpgRepository(epgDao, http, mockk<XtreamClient>(relaxed = true), channelDao, mockk<CustomizationStore>(relaxed = true),
            settings, context, db, bulk, walGuardOverride = guard)
    }

    private val fmt = java.text.SimpleDateFormat("yyyyMMddHHmmss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
    private val baseStart = (System.currentTimeMillis() - 6 * hour) / 1000 * 1000

    private fun guide(channels: Int, perChannel: Int): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).bufferedWriter().use { w ->
            w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tv>\n")
            for (c in 0 until channels) w.write("<channel id=\"ch$c\"><display-name>C$c</display-name></channel>\n")
            for (c in 0 until channels) for (i in 0 until perChannel) {
                val s = baseStart + i * 30 * 60_000L
                w.write("<programme channel=\"ch$c\" start=\"${fmt.format(java.util.Date(s))} +0000\" stop=\"${fmt.format(java.util.Date(s + 30 * 60_000L))} +0000\"><title>P $i</title></programme>\n")
            }
            w.write("</tv>\n")
        }
        return out.toByteArray()
    }

    private fun seedExpired(rows: Int) {
        val now = System.currentTimeMillis()
        dao.conn.autoCommit = false
        repeat(rows) { dao.insert(source, "old${it % 50}", now - 10 * day + it, now - 9 * day + it) }
        dao.conn.commit(); dao.conn.autoCommit = true
    }

    // ---- what is reported to the screens that count the guide ----

    @Test fun `bulk guide writes are reported while a prune and an import run, and idle afterwards`() = runBlocking {
        val repo = repo()
        assertTrue(repo.guideWritesIdle.first())
        seedExpired(12_000)
        val inPrune = CompletableDeferred<Boolean>()
        dao.afterPruneBatch = { if (!inPrune.isCompleted) inPrune.complete(runBlocking { repo.guideWritesIdle.first() }) }
        repo.pruneExpired()
        assertFalse("not idle during the prune", inPrune.await())
        assertTrue(repo.guideWritesIdle.first())

        val inImport = CompletableDeferred<Boolean>()
        body = { inImport.complete(runBlocking { repo.guideWritesIdle.first() }); ByteArrayInputStream(guide(3, 4)) }
        repo.refreshUrl(source, url, null)
        assertFalse("not idle during the import", inImport.await())
        assertTrue("idle again after it", repo.guideWritesIdle.first())
    }

    @Test fun `writes are reported idle again after a failed import`() = runBlocking {
        val repo = repo()
        body = { throw java.io.IOException("network down") }
        assertThrows(java.io.IOException::class.java) { runBlocking { repo.refreshUrl(source, url, null) } }
        assertTrue(repo.guideWritesIdle.first())
    }

    // ---- storage ----

    @Test fun `an import never starts on a device already short of storage`() {
        wal.free = 10L * WalGuard.MB
        seedExpired(10)
        val repo = repo()
        assertThrows(WalGuard.StorageGuardException::class.java) { runBlocking { repo.refreshUrl(source, url, null) } }
        coVerify(exactly = 0) { http.get<Any?>(any(), any(), any(), any(), any(), any()) }
        assertEquals("nothing pruned or written", 10L, dao.count())
    }

    @Test fun `storage running out during the pre-import prune ends the run before any download`() {
        seedExpired(12_000)
        dao.afterPruneBatch = { wal.free = 10L * WalGuard.MB } // the device fills while the first batch runs
        val repo = repo()
        assertThrows(WalGuard.StorageGuardException::class.java) { runBlocking { repo.refreshUrl(source, url, null) } }
        coVerify(exactly = 0) { http.get<Any?>(any(), any(), any(), any(), any(), any()) }
        assertEquals("the committed batch stays removed, the rest is kept", 7_000L, dao.count())
        assertEquals("ok", dao.conn.createStatement().use { it.executeQuery("PRAGMA integrity_check").use { r -> r.next(); r.getString(1) } })
    }

    @Test fun `SQLite reporting a full disk during the pre-import prune also ends the run`() {
        seedExpired(10)
        val full = object : EpgDao by dao {
            override suspend fun pruneBatch(before: Long, limit: Int): Int = throw java.sql.SQLException("[SQLITE_FULL] database or disk is full")
        }
        assertThrows(java.sql.SQLException::class.java) { runBlocking { repo(full).refreshUrl(source, url, null) } }
        coVerify(exactly = 0) { http.get<Any?>(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `another prune failure is still only logged, and the import runs as before`() {
        val failing = object : EpgDao by dao {
            override suspend fun pruneBatch(before: Long, limit: Int): Int = throw IllegalStateException("database locked")
        }
        body = { ByteArrayInputStream(guide(3, 4)) }
        assertThrows(IllegalStateException::class.java) { runBlocking { repo(failing).refreshUrl(source, url, null) } } // the post-import prune
        assertEquals("the import itself ran", 12L, dao.count("sourceId = $source"))
    }

    @Test fun `storage running out during the import keeps what was written and stops without retrying the buffer`() {
        var stores = 0
        val counting = object : EpgDao by dao {
            override suspend fun upsertProgrammes(programmes: List<tv.own.owntv.core.database.entity.EpgProgrammeEntity>) {
                stores++
                dao.upsertProgrammes(programmes)
                wal.free = 10L * WalGuard.MB // full after the first batch
            }
        }
        body = { ByteArrayInputStream(guide(120, 100)) } // 12,000 programmes: a fresh guide is written 10,000 at a time
        assertThrows(WalGuard.StorageGuardException::class.java) { runBlocking { repo(counting).refreshUrl(source, url, null) } }
        assertEquals("one batch written, nothing written after the stop", 1, stores)
        assertEquals(10_000L, dao.count("sourceId = $source"))
        assertEquals("the post-import prune did not run either", 1, dao.pruneBatchCalls)
    }

    @Test fun `a normal import on a real database checkpoints and is never stopped`() = runBlocking {
        seedExpired(12_000)
        body = { ByteArrayInputStream(guide(40, 100)) }
        repo().refreshUrl(source, url, null)
        assertEquals(4_000L, dao.count("sourceId = $source AND stopMs > ${System.currentTimeMillis() - 7 * day}"))
        assertEquals("expired rows removed", 0L, dao.count("stopMs < ${System.currentTimeMillis() - 7 * day}"))
        assertTrue("checkpointed between batches", wal.checkpoints > 2)
    }

    // ---- the prune's budget ----

    @Test fun `the prune keeps to its budget, and the next run continues where it stopped`() = runBlocking {
        seedExpired(26_000)
        val repo = repo()
        val small = GuidePrune.Budget(maxBatches = 2, maxMs = Long.MAX_VALUE)
        assertEquals(10_000, repo.pruneExpired(budget = small))
        assertEquals(16_000L, dao.count())
        assertEquals(10_000, repo.pruneExpired(budget = small))
        assertEquals(6_000, repo.pruneExpired(budget = small))
        assertEquals(0L, dao.count())
    }

    @Test fun `the default budget is bounded`() {
        assertEquals(60, EpgRepository.PRUNE_BUDGET.maxBatches)
        assertEquals(120_000L, EpgRepository.PRUNE_BUDGET.maxMs)
    }

    @Test fun `removing a guide is never stopped for storage, which is how space comes back`() = runBlocking {
        seedExpired(12_000)
        wal.free = 0
        assertEquals(12_000, repo().clearStoredGuide(source))
        assertEquals(0L, dao.count())
    }
}
