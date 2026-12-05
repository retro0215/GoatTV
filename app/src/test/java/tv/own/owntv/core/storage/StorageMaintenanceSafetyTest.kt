package tv.own.owntv.core.storage

import android.os.CancellationSignal
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.download.DownloadFileCleanup
import tv.own.owntv.core.epg.GuideStorageCleanup
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Phase 4B safety review of the Phase 4 maintenance: playback starting during a VACUUM, the memory a VACUUM's
 * temporary copy needs, independent steps, and the new steps' order (all before the database part).
 */
class StorageMaintenanceSafetyTest {

    private val mb = 1024L * 1024
    /** 200 MB file, 100 MB free: a VACUUM by the free-space rules. */
    private val stats = DatabaseMaintenance.Stats(pageSize = 4096, pageCount = 200 * mb / 4096, freePages = 100 * mb / 4096, walBytes = 0)
    private val interrupted = CountDownLatch(1)

    @Before fun setUp() {
        // SQLite's interrupt: what CancellationSignal.cancel() reaches on a device.
        mockkConstructor(CancellationSignal::class)
        every { anyConstructed<CancellationSignal>().cancel() } answers { interrupted.countDown() }
    }

    @After fun tearDown() = unmockkConstructor(CancellationSignal::class)

    /** A database whose VACUUM runs until interrupted (or 10 s, failing the test). */
    private inner class SlowSql : DatabaseMaintenance.Sql {
        var vacuumStarted = CountDownLatch(1)
        var vacuumCompleted = false
        override fun pragmaLong(pragma: String): Long = when (pragma) {
            "page_size" -> stats.pageSize; "page_count" -> stats.pageCount; "freelist_count" -> stats.freePages; else -> 0
        }
        override fun checkpointTruncate() = true
        override fun vacuum(cancel: CancellationSignal?) {
            vacuumStarted.countDown()
            if (interrupted.await(10, TimeUnit.SECONDS)) throw RuntimeException("interrupted")
            vacuumCompleted = true
        }
        override fun optimize() = Unit
    }

    private class MemState : StorageMaintenance.State { override var lastVacuumAttemptAt: Long = 0 }

    private class IdleEpg : StorageMaintenance.Epg {
        override suspend fun <T : Any> whenNoImport(block: suspend () -> T): T? = block()
        override suspend fun pruneExpired(now: Long): Int = 0
    }

    @Test fun `a player opening during a VACUUM interrupts it - playback never waits behind compaction`() = runBlocking {
        val sql = SlowSql()
        var player = false
        val state = MemState()
        val m = StorageMaintenance(IdleEpg(), mockk<DownloadFileCleanup>(relaxed = true), DatabaseMaintenance(sql), { player }, { null },
            { 10_000 * mb }, state, clock = { 1_000L })
        val opener = Thread { sql.vacuumStarted.await(10, TimeUnit.SECONDS); player = true }.apply { start() }
        val started = System.nanoTime()
        val s = m.run()
        opener.join()
        assertTrue(s.stoppedForPlayback)
        assertNull(s.database)
        assertFalse(sql.vacuumCompleted)
        assertTrue("stopped within a few polls", (System.nanoTime() - started) / 1_000_000 < 5_000)
        assertEquals("the attempt still counts: no daily retry loop", 1_000L, state.lastVacuumAttemptAt)
    }

    @Test fun `not enough memory for the temporary copy - no VACUUM`() {
        val live = stats.liveBytes
        assertEquals(CompactionPolicy.Decision.LOW_MEMORY,
            CompactionPolicy.decide(stats, 10_000 * mb, 0, 1, availableMemoryBytes = live + CompactionPolicy.MEMORY_RESERVE_BYTES - 1))
        assertEquals(CompactionPolicy.Decision.VACUUM,
            CompactionPolicy.decide(stats, 10_000 * mb, 0, 1, availableMemoryBytes = live + CompactionPolicy.MEMORY_RESERVE_BYTES))
        assertEquals("a system low-memory state reads as 0", CompactionPolicy.Decision.LOW_MEMORY,
            CompactionPolicy.decide(stats, 10_000 * mb, 0, 1, availableMemoryBytes = 0))
        assertEquals("disk is still checked first", CompactionPolicy.Decision.LOW_STORAGE,
            CompactionPolicy.decide(stats, 1, 0, 1, availableMemoryBytes = 0))
    }

    @Test fun `low memory reaches the decision and no attempt is recorded`() = runBlocking {
        val sql = SlowSql()
        val state = MemState()
        val m = StorageMaintenance(IdleEpg(), mockk(relaxed = true), DatabaseMaintenance(sql), { false }, { null }, { 10_000 * mb }, state,
            clock = { 1_000L }, availableMemory = { 64 * mb })
        val s = m.run()
        assertEquals(CompactionPolicy.Decision.LOW_MEMORY, s.database?.decision)
        assertEquals(0L, state.lastVacuumAttemptAt)
        assertEquals(1L, sql.vacuumStarted.count)
    }

    @Test fun `each step is independent - a failing one does not stop the rest, and all run before the database part`() = runBlocking {
        val order = mutableListOf<String>()
        val epg = object : StorageMaintenance.Epg {
            override suspend fun <T : Any> whenNoImport(block: suspend () -> T): T? { order += "db"; return block() }
            override suspend fun pruneExpired(now: Long): Int = 0
        }
        val m = StorageMaintenance(epg, mockk(relaxed = true), DatabaseMaintenance(SlowSql()), { false }, { null }, { 0L }, MemState(),
            guides = { order += "guides"; error("guide sweep broke") },
            retention = { order += "retention"; DataRetention.Report(1, 2, 3, 4) },
            updateFiles = { order += "updates"; 1 },
        )
        val s = m.run()
        assertEquals(listOf("updates", "guides", "retention", "db"), order)
        assertNull(s.guides)
        assertEquals(DataRetention.Report(1, 2, 3, 4), s.retention)
        assertEquals(1, s.updateFilesDeleted)
        assertEquals(CompactionPolicy.Decision.LOW_STORAGE, s.database?.decision)
    }

    /** Phase 10O: a storage stop ends the guide prune, not maintenance; the WAL checkpoint after it is what frees space. */
    @Test fun `a storage stop in the guide prune still runs the database checkpoint`() = runBlocking {
        var checkpoints = 0
        val sql = object : DatabaseMaintenance.Sql by SlowSql() {
            override fun checkpointTruncate(): Boolean { checkpoints++; return true }
        }
        val epg = object : StorageMaintenance.Epg {
            override suspend fun <T : Any> whenNoImport(block: suspend () -> T): T? = block()
            override suspend fun pruneExpired(now: Long): Int = throw tv.own.owntv.core.database.WalGuard.StorageGuardException("storage low: 10 MB free")
        }
        val m = StorageMaintenance(epg, mockk(relaxed = true), DatabaseMaintenance(sql), { false }, { null }, { 0L }, MemState())
        val s = m.run()
        assertEquals(1, checkpoints)
        assertTrue(s.database != null)
    }

    @Test fun `any other guide prune failure still ends maintenance, as before`() {
        val epg = object : StorageMaintenance.Epg {
            override suspend fun <T : Any> whenNoImport(block: suspend () -> T): T? = block()
            override suspend fun pruneExpired(now: Long): Int = error("database locked")
        }
        val m = StorageMaintenance(epg, mockk(relaxed = true), DatabaseMaintenance(SlowSql()), { false }, { null }, { 0L }, MemState())
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { runBlocking { m.run() } }
    }

    @Test fun `the guide sweep report is carried through`() = runBlocking {
        val m = StorageMaintenance(IdleEpg(), mockk(relaxed = true), DatabaseMaintenance(SlowSql()), { true }, { null }, { 0L }, MemState(),
            guides = { GuideStorageCleanup.SweepReport(2, 900, 1) })
        val s = m.run()
        assertEquals(GuideStorageCleanup.SweepReport(2, 900, 1), s.guides)
        assertTrue("player open: database part skipped as before", s.skippedForPlayback)
    }
}
