package tv.own.owntv.core.database

/**
 * Keeps a long run of write batches (a guide import, the expired-programme prune, removing a guide) from filling the
 * device. Phase 10O on the onn: while the Guide's programme count re-ran after every committed batch, a reader always
 * held an old snapshot, so SQLite could never restart its WAL. It grew from 124 MB to 3.5 GB in ten minutes and used
 * up the last of the storage, and the import kept writing.
 *
 * [afterBatch] runs between batches, outside any transaction:
 *  1. a PASSIVE checkpoint, which never waits for readers or writers, also reports how much of the WAL is in use;
 *  2. the run stops ([StorageGuardException]) when free storage falls below [Limits.minFreeBytes], or when the WAL
 *     in use passes [Limits.maxWalBytes] because a reader keeps it from being reused.
 * What was committed stays; nothing is deleted or rolled back here.
 */
class WalGuard(private val wal: Wal, private val limits: Limits = Limits()) {

    /** The SQLite and storage reads the guard needs: Android's database in the app, JDBC in tests. */
    interface Wal {
        /** `PRAGMA wal_checkpoint(PASSIVE)`; null when it could not run (the guard then checks storage only). */
        fun checkpointPassive(): Checkpoint?
        fun pageSize(): Long
        /** Bytes still free on the volume that holds the database. */
        fun freeBytes(): Long
    }

    /** One `wal_checkpoint` result: [logFrames] in the WAL since it last restarted, [checkpointedFrames] copied back. */
    data class Checkpoint(val busy: Boolean, val logFrames: Long, val checkpointedFrames: Long)

    data class Limits(
        val minFreeBytes: Long = 256L * MB,
        val maxWalBytes: Long = 512L * MB,
    )

    /** Continuing could exhaust storage. Deliberately not an IOException, so it is never retried as network trouble. */
    class StorageGuardException(message: String) : IllegalStateException(message)

    /** Checks before a run starts: refuses to begin on a volume that is already short of space. */
    fun beforeRun() = checkFree()

    fun afterBatch() {
        val cp = runCatching { wal.checkpointPassive() }.getOrNull()
        checkFree()
        if (cp != null) {
            val inUse = cp.logFrames * runCatching { wal.pageSize() }.getOrDefault(DEFAULT_PAGE_SIZE)
            if (inUse > limits.maxWalBytes) {
                throw StorageGuardException("database log is not being reused: wal=${inUse / MB} MB, copied back ${cp.checkpointedFrames} of ${cp.logFrames} frames")
            }
        }
    }

    /** After the run: one more checkpoint, so the next write can restart the WAL. Never throws. */
    fun finish() {
        runCatching { wal.checkpointPassive() }
    }

    /** Free space on the database volume now; 0 when it cannot be read, so callers treat that as short. */
    fun freeBytes(): Long = runCatching { wal.freeBytes() }.getOrDefault(0L)

    private fun checkFree() {
        val free = runCatching { wal.freeBytes() }.getOrDefault(Long.MAX_VALUE)
        if (free < limits.minFreeBytes) throw StorageGuardException("storage low: ${free / MB} MB free")
    }

    companion object {
        const val MB = 1024L * 1024
        private const val DEFAULT_PAGE_SIZE = 4096L

        /** A guard stop, SQLite's "database or disk is full", or the system's "no space left on device". */
        fun isStorageFailure(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any {
            it is StorageGuardException ||
                it.javaClass.name == "android.database.sqlite.SQLiteFullException" ||
                it.message?.contains("ENOSPC") == true ||
                it.message?.contains("SQLITE_FULL") == true
        }
    }
}
