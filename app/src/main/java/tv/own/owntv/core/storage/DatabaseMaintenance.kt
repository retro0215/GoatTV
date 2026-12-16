package tv.own.owntv.core.storage

import android.os.CancellationSignal
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * STORAGE-003: nothing ever checkpointed the WAL, vacuumed or measured the database, so the space freed by the
 * EPG prunes (hundreds of MB on a large guide) stayed inside the file as free pages.
 *
 * What runs (from [StorageMaintenance], at most daily, never during an import or playback):
 *  1. `PRAGMA wal_checkpoint(TRUNCATE)`: folds the WAL back into the database and truncates it. PASSIVE-safe:
 *     SQLite returns "busy" instead of blocking when readers hold the WAL; that is reported, not retried.
 *  2. Measure: page size, page count, free-list pages, WAL bytes.
 *  3. `VACUUM` only when [CompactionPolicy] says so: at least [CompactionPolicy.MIN_FREE_BYTES] AND
 *     [CompactionPolicy.MIN_FREE_FRACTION] of the file is free, the last attempt was at least
 *     [CompactionPolicy.MIN_INTERVAL_MS] ago (successful or not, so it can never loop), and the volume has
 *     room for the rebuilt copy plus the WAL it passes through ([CompactionPolicy.requiredFreeBytes]).
 *     Cancellable: a stop interrupts SQLite, which rolls the VACUUM back and leaves the database as it was.
 *  4. `PRAGMA optimize`.
 *
 * The schema, journal mode (WAL) and auto_vacuum setting are unchanged: incremental vacuum would need
 * `auto_vacuum=INCREMENTAL`, which only takes effect through a full VACUUM and changes the file format's
 * pointer-map pages, so it is not worth a lifecycle change when a thresholded VACUUM achieves the same.
 */
class DatabaseMaintenance(private val sql: Sql) {

    /** The few SQLite calls maintenance needs: JDBC in tests, SupportSQLiteDatabase in the app. */
    interface Sql {
        fun pragmaLong(pragma: String): Long
        /** `PRAGMA wal_checkpoint(TRUNCATE)`: true when it completed (not busy). */
        fun checkpointTruncate(): Boolean
        /** Run VACUUM; [cancel] interrupts it. */
        fun vacuum(cancel: CancellationSignal?)
        fun optimize()
    }

    data class Stats(val pageSize: Long, val pageCount: Long, val freePages: Long, val walBytes: Long) {
        val fileBytes: Long get() = pageSize * pageCount
        val freeBytes: Long get() = pageSize * freePages
        val liveBytes: Long get() = fileBytes - freeBytes
    }

    data class Report(
        val before: Stats,
        val after: Stats,
        val checkpointed: Boolean,
        val decision: CompactionPolicy.Decision,
        val vacuumed: Boolean,
        val ms: Long,
    )

    fun stats(walFile: File?): Stats = Stats(
        pageSize = sql.pragmaLong("page_size"),
        pageCount = sql.pragmaLong("page_count"),
        freePages = sql.pragmaLong("freelist_count"),
        walBytes = walFile?.takeIf { it.exists() }?.length() ?: 0L,
    )

    /**
     * One maintenance pass. [usableBytes] is the free space of the database's volume, [lastVacuumAttemptAt]
     * the previous VACUUM attempt (0 = never); [onVacuumAttempt] records a new one BEFORE it starts.
     */
    suspend fun run(
        walFile: File?,
        usableBytes: () -> Long,
        lastVacuumAttemptAt: Long,
        now: Long,
        onVacuumAttempt: (Long) -> Unit,
        availableMemory: () -> Long = { Long.MAX_VALUE },
    ): Report = withContext(Dispatchers.IO) {
        val startedAt = System.nanoTime()
        val checkpointed = runCatching { sql.checkpointTruncate() }.getOrDefault(false)
        val before = stats(walFile)
        ensureActive()
        val decision = CompactionPolicy.decide(before, usableBytes(), lastVacuumAttemptAt, now, availableMemory())
        var vacuumed = false
        if (decision == CompactionPolicy.Decision.VACUUM) {
            onVacuumAttempt(now)
            vacuumed = vacuumCancellable()
            if (vacuumed) runCatching { sql.checkpointTruncate() }
        }
        runCatching { sql.optimize() }
        val after = stats(walFile)
        Report(before, after, checkpointed, decision, vacuumed, (System.nanoTime() - startedAt) / 1_000_000)
    }

    /** VACUUM with a coroutine cancellation wired to SQLite's interrupt. False when it failed or was stopped. */
    private suspend fun vacuumCancellable(): Boolean {
        val signal = CancellationSignal()
        return suspendCancellableCoroutine { cont ->
            // Runs on the cancelling thread while VACUUM blocks this one: SQLite stops and rolls back.
            cont.invokeOnCancellation { runCatching { signal.cancel() } }
            val ok = runCatching { sql.vacuum(signal) }
                .onFailure { SafeLog.w(TAG, "VACUUM did not complete (${it.javaClass.simpleName}); database unchanged") }
                .isSuccess
            if (cont.isActive) cont.resumeWith(Result.success(ok))
        }
    }

    private companion object {
        const val TAG = "DbMaintenance"
    }
}

/** When a VACUUM is worth it and safe. Pure, so the thresholds are tested exactly. */
object CompactionPolicy {
    enum class Decision { VACUUM, TOO_LITTLE_FREE, TOO_SOON, LOW_STORAGE, LOW_MEMORY }

    /** Free pages worth reclaiming: at least 64 MB … */
    const val MIN_FREE_BYTES = 64L * 1024 * 1024
    /** … and at least a fifth of the file (a 2 GB file with 64 MB free is not worth rewriting). */
    const val MIN_FREE_FRACTION = 0.20
    /** At most one attempt a week, whatever happened to the last one. */
    const val MIN_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000
    /** Space left for everything else on the device after the VACUUM's worst case. */
    const val RESERVE_BYTES = 256L * 1024 * 1024

    /**
     * Worst case on disk while a WAL-mode VACUUM runs: a temporary copy of the live pages, and the same pages
     * again in the WAL before the checkpoint, plus [RESERVE_BYTES].
     */
    fun requiredFreeBytes(stats: DatabaseMaintenance.Stats): Long = 2 * stats.liveBytes + RESERVE_BYTES

    /** Memory left for everything else after a VACUUM's temporary copy. */
    const val MEMORY_RESERVE_BYTES = 128L * 1024 * 1024

    /**
     * Phase 4B safety review: Android's platform SQLite is commonly built to keep temporary databases in memory,
     * and a VACUUM builds its copy of the live pages as one. Where that holds, the copy costs RAM, not disk, so a
     * VACUUM also needs the live size plus [MEMORY_RESERVE_BYTES] of available memory. (Not verifiable on the JVM:
     * if the device keeps temp files on disk, this only makes the decision more conservative.)
     */
    fun requiredMemoryBytes(stats: DatabaseMaintenance.Stats): Long = stats.liveBytes + MEMORY_RESERVE_BYTES

    /**
     * Free bytes on [dir]'s volume, deliberately WITHOUT the cache the system could clear on demand
     * (StorageManager.getAllocatableBytes): a VACUUM must never depend on the OS evicting other apps' caches.
     */
    @android.annotation.SuppressLint("UsableSpace")
    fun volumeFreeBytes(dir: File?): Long = dir?.usableSpace ?: 0L

    /** Memory the system reports available, 0 while it is in a low-memory state (then no VACUUM). */
    fun availableMemoryBytes(context: android.content.Context): Long {
        val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return 0L
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return if (info.lowMemory) 0L else info.availMem
    }

    fun decide(
        stats: DatabaseMaintenance.Stats,
        usableBytes: Long,
        lastAttemptAt: Long,
        now: Long,
        availableMemoryBytes: Long = Long.MAX_VALUE,
    ): Decision = when {
        stats.freeBytes < MIN_FREE_BYTES || stats.fileBytes <= 0 ||
            stats.freeBytes.toDouble() / stats.fileBytes < MIN_FREE_FRACTION -> Decision.TOO_LITTLE_FREE
        lastAttemptAt > 0 && now - lastAttemptAt in 0 until MIN_INTERVAL_MS -> Decision.TOO_SOON
        usableBytes < requiredFreeBytes(stats) -> Decision.LOW_STORAGE
        availableMemoryBytes < requiredMemoryBytes(stats) -> Decision.LOW_MEMORY
        else -> Decision.VACUUM
    }
}

/** [DatabaseMaintenance.Sql] on Room's open database. */
class SupportSql(private val db: () -> SupportSQLiteDatabase) : DatabaseMaintenance.Sql {
    override fun pragmaLong(pragma: String): Long =
        db().query("PRAGMA $pragma").use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    override fun checkpointTruncate(): Boolean =
        // Columns: busy (0/1), log frames, checkpointed frames.
        db().query("PRAGMA wal_checkpoint(TRUNCATE)").use { c -> c.moveToFirst() && c.getInt(0) == 0 }

    override fun vacuum(cancel: CancellationSignal?) {
        // A query (not execSQL) so the CancellationSignal reaches sqlite3_interrupt; stepping the cursor runs it.
        db().query(SimpleSQLiteQuery("VACUUM"), cancel).use { it.moveToFirst() }
    }

    override fun optimize() {
        db().query("PRAGMA optimize").use { it.moveToFirst() }
    }
}
