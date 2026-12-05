package tv.own.owntv.core.database.recovery

import java.io.File

/**
 * DATA-001: repairs a damaged database without deleting anything, from the recovery screen (never automatically
 * in the background, never while anything else has the database open — [DatabaseRecoveryGate] is closed).
 *
 *  1. The damaged files (`owntv.db`, `-wal`, `-shm`) are RENAMED to a quarantine name in the same folder. A rename
 *     needs no free space and keeps them byte-for-byte; they are never modified or deleted by recovery.
 *  2. Free space for the copy is checked ([requiredFreeBytes]); too little restores the names and changes nothing.
 *  3. `PRAGMA quick_check` on the quarantined file: "ok" means no damage (a stale report) — names restored, done.
 *  4. A fresh database with the current schema is created beside it and [DatabaseSalvage] copies what is readable.
 *  5. The result must be readable, the same schema version, and pass `integrity_check`; only then is it renamed to
 *     `owntv.db`. Otherwise the quarantined files go back to their names and the state is [Outcome.Kind.FAILED].
 *
 * Every step is idempotent and the state is written before each irreversible-looking one, so a repair killed at
 * any point resumes from the recovery screen on the next start. At most [MAX_ATTEMPTS] repairs per damage report:
 * no repair loop, and the recovery screen (not a crash) is the stable state when repair is impossible.
 */
class DatabaseRecovery(
    private val dbFile: File,
    private val state: DatabaseRecoveryState,
    private val engine: Engine,
    private val usableBytes: () -> Long,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Platform pieces: Android's SQLite and Room in the app, JDBC in tests. */
    interface Engine {
        /** `PRAGMA quick_check` result ("ok" when healthy), or null when the file cannot be opened at all. */
        fun quickCheck(file: File): String?
        /** Create an empty database with the app's current schema (Room's own create path in the app). */
        fun createFresh(file: File)
        /** Open [file] for the copy, with NO delete-on-corruption handler. */
        fun open(file: File): RecoveryDb
    }

    data class Outcome(
        val kind: Kind,
        val report: DatabaseSalvage.Report? = null,
        val neededBytes: Long = 0,
    ) {
        enum class Kind {
            /** Everything was recovered. */
            RECOVERED_ALL,
            /** All customer data and the catalog recovered; guide / cached metadata rebuilt by the next refresh. */
            RECOVERED_CUSTOMER_DATA,
            /** All customer data recovered; some catalog rows are re-added by the next playlist refresh. */
            RECOVERED_CATALOG_PARTIAL,
            /** Recovered what was readable, but some customer records were lost (listed); damaged copy kept. */
            RECOVERED_PARTIAL,
            /** The report was stale: no damage, nothing changed. */
            NO_DAMAGE,
            /** Not enough free space for the copy; nothing changed. */
            LOW_STORAGE,
            /** The file cannot be read or verified; it is kept unchanged. */
            FAILED,
            /** [MAX_ATTEMPTS] reached; it is kept unchanged. */
            GAVE_UP,
        }
        val succeeded: Boolean get() = kind in setOf(Kind.RECOVERED_ALL, Kind.RECOVERED_CUSTOMER_DATA, Kind.RECOVERED_CATALOG_PARTIAL, Kind.RECOVERED_PARTIAL, Kind.NO_DAMAGE)
    }

    private val dir: File get() = dbFile.parentFile!!
    private fun quarantine(base: String) = File(dir, base)
    private fun fresh() = File(dir, dbFile.name + FRESH_SUFFIX)

    fun repair(): Outcome {
        val start = state.read()
        if (start.attempts >= MAX_ATTEMPTS) {
            state.write(start.copy(phase = DatabaseRecoveryState.Phase.FAILED, outcome = Outcome.Kind.GAVE_UP.name))
            return Outcome(Outcome.Kind.GAVE_UP)
        }
        val base = start.quarantine ?: quarantineName(clock())
        val q = quarantine(base)
        state.write(start.copy(phase = DatabaseRecoveryState.Phase.REPAIRING, attempts = start.attempts + 1, quarantine = base))

        // A previous run got as far as the swap: owntv.db is our verified copy unless proven otherwise.
        if (q.exists() && dbFile.exists()) {
            if (engine.quickCheck(dbFile) == "ok") {
                // The outcome was recorded before the swap; without it, never claim more than "partial".
                val kind = start.outcome?.let { runCatching { Outcome.Kind.valueOf(it) }.getOrNull() }
                    ?.takeIf { it.name.startsWith("RECOVERED") } ?: Outcome.Kind.RECOVERED_PARTIAL
                return finish(Outcome(kind), base, lost = start.lost)
            }
            deleteSet(fresh())
            renameSet(dbFile, fresh()) // not verifiable: treat it as an unfinished copy and build it again
        }
        // 1. Move the damaged files aside (only what is not already there).
        if (!q.exists()) {
            if (!dbFile.exists()) return fail(Outcome(Outcome.Kind.FAILED), base)
            renameSet(dbFile, q)
        }
        // 2. Space for the copy.
        val needed = requiredFreeBytes(setBytes(q))
        if (usableBytes() < needed) {
            restoreNames(q)
            // Not the repair's fault: the attempt is not counted, and the damage report stays.
            state.write(start.copy(phase = DatabaseRecoveryState.Phase.CORRUPTION_DETECTED, quarantine = null, outcome = Outcome.Kind.LOW_STORAGE.name))
            return Outcome(Outcome.Kind.LOW_STORAGE, neededBytes = needed)
        }
        // 3. Is it actually damaged?
        if (engine.quickCheck(q) == "ok") {
            restoreNames(q)
            state.clear()
            return Outcome(Outcome.Kind.NO_DAMAGE)
        }
        // 4. Fresh schema + copy.
        deleteSet(fresh()) // only ever our own unfinished copy
        val report = try {
            engine.createFresh(fresh())
            engine.open(fresh()).use { DatabaseSalvage(it).copyFrom(q) }
        } catch (e: Exception) {
            deleteSet(fresh())
            restoreNames(q)
            return fail(Outcome(Outcome.Kind.FAILED), base = null)
        }
        // 5. Verify, then swap.
        if (!report.readable || !report.versionMatches || !report.integrityOk) {
            deleteSet(fresh())
            restoreNames(q)
            return fail(Outcome(Outcome.Kind.FAILED, report), base = null)
        }
        val kind = when {
            report.permanentLosses.isNotEmpty() -> Outcome.Kind.RECOVERED_PARTIAL
            report.anchorLosses.isNotEmpty() -> Outcome.Kind.RECOVERED_CATALOG_PARTIAL
            report.replaceableLosses.isNotEmpty() -> Outcome.Kind.RECOVERED_CUSTOMER_DATA
            else -> Outcome.Kind.RECOVERED_ALL
        }
        val lost = report.permanentLosses.joinToString(",") { it.table }.ifEmpty { null }
        // Recorded BEFORE the swap, so a run killed right after it still reports what was really recovered.
        state.write(state.read().copy(outcome = kind.name, lost = lost))
        renameSet(fresh(), dbFile)
        return finish(Outcome(kind, report), base, lost)
    }

    /**
     * The explicit, twice-confirmed "start fresh" from the recovery screen: the database is MOVED aside (kept, as a
     * damaged copy is), so Room creates an empty one at the next start. Replaces the old `deleteDatabase`.
     */
    fun startFreshKeepingCopy(): String? {
        val base = quarantineName(clock(), prefix = RESET_PREFIX)
        if (dbFile.exists()) renameSet(dbFile, quarantine(base))
        state.clear()
        return if (quarantine(base).exists()) base else null
    }

    /** After the outcome has been shown once. */
    fun acknowledge() {
        if (state.read().phase == DatabaseRecoveryState.Phase.RECOVERED) state.clear()
    }

    private fun finish(outcome: Outcome, base: String, lost: String?): Outcome {
        state.write(DatabaseRecoveryState.Snapshot(phase = DatabaseRecoveryState.Phase.RECOVERED, detectedAt = state.read().detectedAt,
            quarantine = base, outcome = outcome.kind.name, lost = lost))
        return outcome
    }

    private fun fail(outcome: Outcome, base: String?): Outcome {
        val s = state.read()
        state.write(s.copy(phase = DatabaseRecoveryState.Phase.FAILED, quarantine = base, outcome = outcome.kind.name))
        return outcome
    }

    private fun restoreNames(q: File) {
        if (!dbFile.exists()) renameSet(q, dbFile)
    }

    companion object {
        const val MAX_ATTEMPTS = 3
        const val FRESH_SUFFIX = ".recovering"
        const val DAMAGED_PREFIX = "owntv-damaged-"
        const val RESET_PREFIX = "owntv-reset-"
        const val DB_SUFFIX = ".db"
        /** Room / SQLite companion files that belong to a database and must move with it. */
        val COMPANIONS = listOf("", "-wal", "-shm", "-journal")
        /** Head-room left for the rest of the device after the copy. */
        const val RESERVE_BYTES = 64L * 1024 * 1024

        /** The copy is at most the damaged set's size (free pages are not copied), plus [RESERVE_BYTES]. */
        fun requiredFreeBytes(damagedSetBytes: Long): Long = damagedSetBytes + RESERVE_BYTES

        fun quarantineName(now: Long, prefix: String = DAMAGED_PREFIX): String = "$prefix$now$DB_SUFFIX"

        fun setBytes(main: File): Long = COMPANIONS.sumOf { File(main.path + it).takeIf(File::isFile)?.length() ?: 0L }

        /** Rename a database and its companions together (so a WAL stays paired with its database). */
        fun renameSet(from: File, to: File) {
            for (suffix in COMPANIONS) {
                val src = File(from.path + suffix)
                if (!src.exists()) continue
                val dst = File(to.path + suffix)
                check(!dst.exists()) { "recovery: target exists" }
                check(src.renameTo(dst)) { "recovery: rename failed" }
            }
        }

        /** Delete a database set — only ever called on recovery's own unfinished copy. */
        private fun deleteSet(main: File) {
            for (suffix in COMPANIONS) File(main.path + suffix).delete()
        }
    }
}
