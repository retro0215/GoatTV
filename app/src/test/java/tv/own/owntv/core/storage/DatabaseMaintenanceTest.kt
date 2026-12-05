package tv.own.owntv.core.storage

import android.os.CancellationSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.download.DownloadFileCleanup
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * STORAGE-003 on a real SQLite file (xerial 3.41, WAL mode, as the app's database) with synthetic data: the
 * thresholds, WAL checkpoint, VACUUM, integrity, cancellation and the "never loops" rule. What Android's own
 * SQLite build and storage do (temp-file location, eMMC speed, sqlite3_interrupt through CancellationSignal)
 * needs an instrumented or device run.
 */
class DatabaseMaintenanceTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var file: File
    private lateinit var conn: Connection
    private val mb = 1024L * 1024

    @Before fun open() {
        file = tmp.newFile("owntv-maint.db")
        conn = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
        conn.createStatement().use {
            it.execute("PRAGMA journal_mode=WAL")
            it.executeUpdate("CREATE TABLE epg_programmes (id INTEGER PRIMARY KEY AUTOINCREMENT, sourceId INTEGER, epgChannelId TEXT, startMs INTEGER, stopMs INTEGER, title TEXT, description TEXT)")
            it.executeUpdate("CREATE INDEX index_epg_programmes_stopMs ON epg_programmes (stopMs)")
            // Customer tables that maintenance must never touch.
            it.executeUpdate("CREATE TABLE profiles (id INTEGER PRIMARY KEY, name TEXT, pinHash TEXT)")
            it.executeUpdate("CREATE TABLE favorites (id INTEGER PRIMARY KEY, profileId INTEGER, itemId INTEGER)")
            it.executeUpdate("CREATE TABLE watch_history (id INTEGER PRIMARY KEY, profileId INTEGER, itemId INTEGER, positionMs INTEGER)")
            it.executeUpdate("CREATE TABLE reminders (id INTEGER PRIMARY KEY, profileId INTEGER, programStartMs INTEGER)")
            it.executeUpdate("CREATE TABLE sources (id INTEGER PRIMARY KEY, name TEXT, username TEXT, password TEXT)")
            it.executeUpdate("INSERT INTO profiles VALUES (1, 'Adult', 'hash'), (2, 'Kids', NULL)")
            it.executeUpdate("INSERT INTO favorites VALUES (1, 1, 10), (2, 2, 20)")
            it.executeUpdate("INSERT INTO watch_history VALUES (1, 1, 10, 1234)")
            it.executeUpdate("INSERT INTO reminders VALUES (1, 1, 99)")
            it.executeUpdate("INSERT INTO sources VALUES (1, 'synthetic', 'user', 'synthetic-pass')")
        }
    }

    @After fun close() = conn.close()

    /** [DatabaseMaintenance.Sql] on JDBC, running the same statements as [SupportSql]. */
    private inner class JdbcSql(var failVacuum: Throwable? = null) : DatabaseMaintenance.Sql {
        var vacuums = 0
        override fun pragmaLong(pragma: String): Long = conn.createStatement().use { st -> st.executeQuery("PRAGMA $pragma").use { if (it.next()) it.getLong(1) else 0L } }
        override fun checkpointTruncate(): Boolean = conn.createStatement().use { st -> st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").use { it.next() && it.getInt(1) == 0 } }
        override fun vacuum(cancel: CancellationSignal?) {
            vacuums++
            failVacuum?.let { throw it }
            conn.createStatement().use { it.executeUpdate("VACUUM") }
        }
        override fun optimize() { conn.createStatement().use { it.execute("PRAGMA optimize") } }
    }

    private fun fill(rowsMb: Int) {
        conn.autoCommit = false
        conn.prepareStatement("INSERT INTO epg_programmes (sourceId, epgChannelId, startMs, stopMs, title, description) VALUES (1, ?, ?, ?, 'Title', ?)").use { st ->
            val pad = "x".repeat(900)
            repeat(rowsMb * 1024) { i -> st.setString(1, "ch${i % 300}"); st.setLong(2, i.toLong()); st.setLong(3, i.toLong() + 1); st.setString(4, pad); st.addBatch(); if (i % 5000 == 0) st.executeBatch() }
            st.executeBatch()
        }
        conn.commit(); conn.autoCommit = true
    }

    private fun deleteFraction(keepEvery: Int) {
        conn.createStatement().use { it.executeUpdate("DELETE FROM epg_programmes WHERE id % $keepEvery != 0") }
    }

    private fun integrity(): String = conn.createStatement().use { it.executeQuery("PRAGMA integrity_check").use { rs -> rs.next(); rs.getString(1) } }
    private fun rows(table: String): Long = conn.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM $table").use { rs -> rs.next(); rs.getLong(1) } }
    private val wal get() = File(file.path + "-wal")

    private fun run(m: DatabaseMaintenance, usable: Long = 100L * 1024 * mb, last: Long = 0L, now: Long = 1_000_000_000_000L, record: (Long) -> Unit = {}) =
        runBlocking { m.run(wal, { usable }, last, now, record) }

    // ---- Policy thresholds (pure) ----

    private fun stats(fileMb: Long, freeMb: Long) = DatabaseMaintenance.Stats(4096, fileMb * mb / 4096, freeMb * mb / 4096, 0)

    @Test fun `VACUUM only with at least 64 MB and 20 percent free`() {
        val now = 10L * CompactionPolicy.MIN_INTERVAL_MS
        assertEquals(CompactionPolicy.Decision.VACUUM, CompactionPolicy.decide(stats(300, 100), Long.MAX_VALUE, 0, now))
        assertEquals("63 MB free", CompactionPolicy.Decision.TOO_LITTLE_FREE, CompactionPolicy.decide(stats(200, 63), Long.MAX_VALUE, 0, now))
        assertEquals("64 MB but only 6 percent of 1 GB", CompactionPolicy.Decision.TOO_LITTLE_FREE, CompactionPolicy.decide(stats(1024, 64), Long.MAX_VALUE, 0, now))
        assertEquals(CompactionPolicy.Decision.VACUUM, CompactionPolicy.decide(stats(320, 64), Long.MAX_VALUE, 0, now))
    }

    @Test fun `at most one attempt a week, whatever the result`() {
        val now = 100L * CompactionPolicy.MIN_INTERVAL_MS
        assertEquals(CompactionPolicy.Decision.TOO_SOON, CompactionPolicy.decide(stats(300, 200), Long.MAX_VALUE, now - CompactionPolicy.MIN_INTERVAL_MS + 1, now))
        assertEquals(CompactionPolicy.Decision.VACUUM, CompactionPolicy.decide(stats(300, 200), Long.MAX_VALUE, now - CompactionPolicy.MIN_INTERVAL_MS, now))
    }

    @Test fun `low storage - VACUUM needs room for the copy and the WAL plus a reserve`() {
        val s = stats(1000, 400) // 600 MB live
        assertEquals(2 * 600 * mb + CompactionPolicy.RESERVE_BYTES, CompactionPolicy.requiredFreeBytes(s))
        assertEquals(CompactionPolicy.Decision.LOW_STORAGE, CompactionPolicy.decide(s, 1200 * mb, 0, CompactionPolicy.MIN_INTERVAL_MS * 10))
        assertEquals(CompactionPolicy.Decision.VACUUM, CompactionPolicy.decide(s, 1500 * mb, 0, CompactionPolicy.MIN_INTERVAL_MS * 10))
    }

    // ---- Real SQLite ----

    data class Measure(val fileBytes: Long, val freeBytes: Long, val walBytes: Long, val ms: Long)

    @Test fun `a bloated database is compacted, the WAL truncated, integrity and customer rows intact`() {
        fill(rowsMb = 120)
        deleteFraction(keepEvery = 3) // the prune frees ~2/3 of the guide
        val sql = JdbcSql()
        val m = DatabaseMaintenance(sql)
        var recorded = 0L
        val before = m.stats(wal)
        val r = run(m, record = { recorded = it })
        println("DB_MEASURE before=${Measure(before.fileBytes, before.freeBytes, before.walBytes, 0)} after=${Measure(r.after.fileBytes, r.after.freeBytes, r.after.walBytes, r.ms)} decision=${r.decision} fileOnDisk=${file.length()}")
        assertEquals(CompactionPolicy.Decision.VACUUM, r.decision)
        assertTrue(r.vacuumed)
        assertTrue("the attempt is recorded before it runs", recorded > 0)
        assertEquals("no free pages left", 0L, r.after.freePages)
        assertTrue("file shrank by most of the freed space", r.after.fileBytes < r.before.fileBytes * 0.45)
        assertEquals("WAL truncated", 0L, wal.length())
        assertEquals("ok", integrity())
        assertEquals("every kept guide row survives", 120L * 1024 / 3, rows("epg_programmes"))
        assertEquals(2L, rows("profiles")); assertEquals(2L, rows("favorites")); assertEquals(1L, rows("watch_history"))
        assertEquals(1L, rows("reminders")); assertEquals(1L, rows("sources"))
    }

    @Test fun `little free space - checkpoint only, no VACUUM`() {
        fill(rowsMb = 20)
        deleteFraction(keepEvery = 2)
        val sql = JdbcSql()
        val r = run(DatabaseMaintenance(sql))
        assertEquals(CompactionPolicy.Decision.TOO_LITTLE_FREE, r.decision)
        assertEquals(0, sql.vacuums)
        assertTrue(r.checkpointed)
        assertEquals("ok", integrity())
    }

    @Test fun `low device storage skips the VACUUM`() {
        fill(rowsMb = 120); deleteFraction(3)
        val sql = JdbcSql()
        val r = run(DatabaseMaintenance(sql), usable = 50 * mb)
        assertEquals(CompactionPolicy.Decision.LOW_STORAGE, r.decision)
        assertEquals(0, sql.vacuums)
    }

    @Test fun `a failed or interrupted VACUUM leaves the database intact and is not retried for a week`() {
        fill(rowsMb = 120); deleteFraction(3)
        val sql = JdbcSql(failVacuum = java.sql.SQLException("interrupted"))
        var recorded = 0L
        val now = 50L * CompactionPolicy.MIN_INTERVAL_MS
        val r = run(DatabaseMaintenance(sql), now = now, record = { recorded = it })
        assertFalse(r.vacuumed)
        assertEquals(now, recorded)
        assertEquals("ok", integrity())
        assertEquals(1L, rows("sources"))
        val again = run(DatabaseMaintenance(sql), last = recorded, now = now + 60_000)
        assertEquals("no loop", CompactionPolicy.Decision.TOO_SOON, again.decision)
        assertEquals(1, sql.vacuums)
    }

    @Test fun `a concurrent reader does not break maintenance`() {
        fill(rowsMb = 120); deleteFraction(3)
        val reader = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
        reader.autoCommit = false
        reader.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM epg_programmes").use { rs -> rs.next() } } // holds a read snapshot
        val r = run(DatabaseMaintenance(JdbcSql()))
        reader.rollback(); reader.close()
        // Whether SQLite let the VACUUM through or reported busy, the database is intact and nothing threw.
        assertEquals("ok", integrity())
        assertTrue(r.decision == CompactionPolicy.Decision.VACUUM)
    }

    // ---- Orchestration ----

    private class FakeEpg(var busy: Boolean = false) : StorageMaintenance.Epg {
        var pruned = 0
        override suspend fun <T : Any> whenNoImport(block: suspend () -> T): T? = if (busy) null else block()
        override suspend fun pruneExpired(now: Long): Int { pruned++; return 7 }
    }

    private class MemState : StorageMaintenance.State { override var lastVacuumAttemptAt: Long = 0 }

    private fun downloads(): DownloadFileCleanup = io.mockk.mockk(relaxed = true)

    private fun maintenance(epg: FakeEpg, sql: JdbcSql, player: Boolean = false) = StorageMaintenance(
        epg = epg, downloads = downloads(), database = DatabaseMaintenance(sql), playerOpen = { player },
        walFile = { wal }, usableBytes = { 100L * 1024 * mb }, state = MemState(),
    )

    @Test fun `an import in progress - the database part is skipped, not waited for`() = runBlocking {
        val epg = FakeEpg(busy = true)
        val sql = JdbcSql()
        val s = maintenance(epg, sql).run()
        assertNull(s.expiredProgrammesDeleted)
        assertNull(s.database)
        assertEquals(0, epg.pruned)
        assertEquals(0, sql.vacuums)
    }

    @Test fun `while a player is open - expired rows pruned, no compaction`() = runBlocking {
        fill(rowsMb = 120); deleteFraction(3)
        val epg = FakeEpg()
        val sql = JdbcSql()
        val s = maintenance(epg, sql, player = true).run()
        assertEquals(7, s.expiredProgrammesDeleted)
        assertTrue(s.skippedForPlayback)
        assertNull(s.database)
        assertEquals(0, sql.vacuums)
    }

    @Test fun `idle - prune, checkpoint and VACUUM in one pass`() = runBlocking {
        fill(rowsMb = 120); deleteFraction(3)
        val sql = JdbcSql()
        val s = maintenance(FakeEpg(), sql).run()
        assertEquals(CompactionPolicy.Decision.VACUUM, s.database?.decision)
        assertEquals(1, sql.vacuums)
        assertEquals("ok", integrity())
    }

    @Test fun `a cancelled worker stops cleanly`() {
        val epg = object : StorageMaintenance.Epg {
            override suspend fun <T : Any> whenNoImport(block: suspend () -> T): T? = throw CancellationException("stopped")
            override suspend fun pruneExpired(now: Long): Int = 0
        }
        val m = StorageMaintenance(epg, downloads(), DatabaseMaintenance(JdbcSql()), { false }, { wal }, { 0L }, MemState())
        org.junit.Assert.assertThrows(CancellationException::class.java) { runBlocking { m.run() } }
        assertEquals("ok", integrity())
    }

    @Test fun `the daily worker is registered once and built by the worker factory`() {
        fun src(n: String) = (File("src/main/java/tv/own/owntv/$n").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$n")).readText()
        assertTrue(src("OwnTVApp.kt").contains("tv.own.owntv.core.storage.StorageMaintenance.schedule(this@OwnTVApp)"))
        assertTrue(src("core/sync/work/KoinWorkerFactory.kt").contains("tv.own.owntv.core.storage.StorageMaintenanceWorker(appContext, workerParameters, koin.get())"))
        val m = src("core/storage/StorageMaintenance.kt")
        assertTrue(m.contains("enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)"))
        assertEquals(24L, StorageMaintenance.INTERVAL_HOURS)
    }

    @Test fun `maintenance SQL touches only the guide table and free pages`() {
        val src = listOf("core/storage/DatabaseMaintenance.kt", "core/storage/StorageMaintenance.kt").joinToString("\n") {
            (File("src/main/java/tv/own/owntv/$it").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$it")).readText()
        }
        assertFalse(Regex("""\b(DELETE FROM|DROP |UPDATE \w+ SET)""").containsMatchIn(src.lines().filterNot { it.trim().startsWith("*") || it.trim().startsWith("//") }.joinToString("\n")))
        assertFalse(src.contains("journal_mode"))
        assertFalse(src.contains("auto_vacuum ="))
    }
}
