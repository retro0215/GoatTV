package tv.own.owntv.core.database

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Phase 10O: the onn's database log grew from 124 MB to 3.5 GB and filled the device, because a reader always held an
 * old snapshot while the guide was pruned in batches. These tests reproduce that on a real SQLite file (xerial, WAL
 * mode, as the app) with synthetic rows, and check that [WalGuard] ends such a run while leaving a normal one alone.
 */
class WalGuardTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var file: File
    private lateinit var writer: Connection
    private lateinit var reader: Connection

    @Before fun open() {
        file = tmp.newFile("owntv-wal.db")
        writer = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
        writer.createStatement().use {
            it.execute("PRAGMA journal_mode=WAL")
            it.execute("PRAGMA wal_autocheckpoint=100") // Android's default
            it.executeUpdate("CREATE TABLE epg_programmes (id INTEGER PRIMARY KEY AUTOINCREMENT, sourceId INTEGER, title TEXT)")
            it.executeUpdate("CREATE INDEX index_epg_programmes_sourceId ON epg_programmes (sourceId)")
        }
        reader = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
    }

    @After fun close() {
        runCatching { reader.close() }
        writer.close()
    }

    private val wal get() = File(file.absolutePath + "-wal")

    /** One committed batch, as an import or prune batch is. */
    private fun batch(rows: Int = 2_000) {
        writer.autoCommit = false
        writer.prepareStatement("INSERT INTO epg_programmes (sourceId, title) VALUES (-1, ?)").use { st ->
            val pad = "x".repeat(400)
            repeat(rows) { st.setString(1, pad); st.addBatch() }
            st.executeBatch()
        }
        writer.commit()
        writer.autoCommit = true
    }

    /** The Guide's observed count as the onn ran it: a new read starts as soon as the last one ends, so one is always open. */
    private fun countAgain() {
        if (!reader.autoCommit) reader.commit()
        reader.autoCommit = false
        reader.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM epg_programmes WHERE sourceId = -1").use { it.next() } }
    }

    private fun guard(wal: TestWalGuards.JdbcWal, maxWalMb: Long = 4) =
        WalGuard(wal, WalGuard.Limits(minFreeBytes = 256L * WalGuard.MB, maxWalBytes = maxWalMb * WalGuard.MB))

    @Test fun `a reader that always counts again keeps the WAL from restarting, and it grows without bound`() {
        countAgain()
        repeat(30) { batch(); countAgain() }
        val walMb = wal.length() / WalGuard.MB
        assertTrue("the WAL kept every batch: $walMb MB", walMb >= 20)
        // The same writes with no reader in between: the WAL restarts after each checkpoint and stays small.
        reader.commit(); reader.autoCommit = true
        val other = tmp.newFile("owntv-wal-free.db")
        DriverManager.getConnection("jdbc:sqlite:${other.absolutePath}").use { c ->
            c.createStatement().use {
                it.execute("PRAGMA journal_mode=WAL"); it.execute("PRAGMA wal_autocheckpoint=100")
                it.execute("PRAGMA journal_size_limit=524288") // Android's default
                it.executeUpdate("CREATE TABLE epg_programmes (id INTEGER PRIMARY KEY AUTOINCREMENT, sourceId INTEGER, title TEXT)")
            }
            repeat(30) {
                c.autoCommit = false
                c.prepareStatement("INSERT INTO epg_programmes (sourceId, title) VALUES (-1, ?)").use { st ->
                    repeat(2_000) { _ -> st.setString(1, "x".repeat(400)); st.addBatch() }; st.executeBatch()
                }
                c.commit(); c.autoCommit = true
            }
        }
        assertTrue("without the reader: ${File(other.absolutePath + "-wal").length() / WalGuard.MB} MB", File(other.absolutePath + "-wal").length() < 8 * WalGuard.MB)
    }

    @Test fun `the guard ends a run whose WAL cannot be reused, and keeps every committed batch`() {
        val jdbc = TestWalGuards.JdbcWal(writer)
        val guard = guard(jdbc)
        countAgain()
        var batches = 0
        val stop = assertThrows(WalGuard.StorageGuardException::class.java) {
            repeat(30) { batch(); batches++; countAgain(); guard.afterBatch() }
        }
        assertTrue(stop.message!!, stop.message!!.contains("not being reused"))
        assertTrue("it stopped early: $batches", batches < 30)
        assertTrue("it checkpointed between batches", jdbc.checkpoints >= batches)
        reader.commit()
        assertEquals("nothing committed was lost", batches * 2_000L, writer.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM epg_programmes").use { r -> r.next(); r.getLong(1) } })
    }

    @Test fun `with no reader in the way the same run is never stopped`() {
        val guard = guard(TestWalGuards.JdbcWal(writer))
        repeat(30) { batch(); guard.afterBatch() }
        guard.finish()
        assertEquals(60_000L, writer.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM epg_programmes").use { r -> r.next(); r.getLong(1) } })
    }

    @Test fun `short reads between batches, as the Guide's own loads are, do not stop a run`() {
        val guard = guard(TestWalGuards.JdbcWal(writer))
        repeat(30) {
            batch()
            countAgain(); reader.commit(); reader.autoCommit = true // the read ends before the next batch
            guard.afterBatch()
        }
    }

    @Test fun `low storage stops a run before it starts and between batches`() {
        val jdbc = TestWalGuards.JdbcWal(writer, free = 100L * WalGuard.MB)
        val guard = guard(jdbc)
        assertTrue(assertThrows(WalGuard.StorageGuardException::class.java) { guard.beforeRun() }.message!!.contains("storage low"))
        jdbc.free = 10_000L * WalGuard.MB
        guard.beforeRun()
        batch(); guard.afterBatch()
        jdbc.free = 255L * WalGuard.MB
        batch()
        assertThrows(WalGuard.StorageGuardException::class.java) { guard.afterBatch() }
    }

    @Test fun `without checkpoint information only storage is checked`() {
        var free = Long.MAX_VALUE
        val guard = WalGuard(object : WalGuard.Wal {
            override fun checkpointPassive(): WalGuard.Checkpoint? = throw IllegalStateException("database locked")
            override fun pageSize(): Long = 4096
            override fun freeBytes(): Long = free
        })
        guard.afterBatch()
        guard.finish()
        free = 0
        assertThrows(WalGuard.StorageGuardException::class.java) { guard.afterBatch() }
    }

    @Test fun `storage failures are recognised through their causes, other failures are not`() {
        assertTrue(WalGuard.isStorageFailure(WalGuard.StorageGuardException("x")))
        assertTrue(WalGuard.isStorageFailure(RuntimeException("wrap", java.sql.SQLException("[SQLITE_FULL] database or disk is full"))))
        assertTrue(WalGuard.isStorageFailure(java.io.IOException("open failed: ENOSPC (No space left on device)")))
        assertFalse(WalGuard.isStorageFailure(java.io.IOException("connection reset")))
        assertFalse(WalGuard.isStorageFailure(IllegalStateException("database locked")))
    }
}
