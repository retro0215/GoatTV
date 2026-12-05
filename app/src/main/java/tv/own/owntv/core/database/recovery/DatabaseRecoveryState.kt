package tv.own.owntv.core.database.recovery

import java.io.File
import java.util.Properties

/**
 * DATA-001: the database recovery state, a tiny properties file next to the database. It must be readable before
 * Room, Koin or WorkManager start (it decides whether anything may open the database at all), so it is a plain
 * file, written atomically (temp + rename): a torn write reads as [Phase.NONE]'s neighbour, never as garbage.
 */
open class DatabaseRecoveryState(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {

    enum class Phase {
        /** Healthy, nothing pending. */
        NONE,
        /** SQLite reported corruption; the file is kept as it is and the recovery screen comes first. */
        CORRUPTION_DETECTED,
        /** A repair started: the damaged files may be in quarantine. Resumed (idempotently) on the next start. */
        REPAIRING,
        /** A repair finished; [Snapshot.outcome] is shown once, then the state goes back to NONE. */
        RECOVERED,
        /** Repair could not complete; the database is kept unchanged and the recovery screen stays. */
        FAILED,
    }

    data class Snapshot(
        val phase: Phase = Phase.NONE,
        val detectedAt: Long = 0,
        val reason: String? = null,
        /** Repair attempts since the corruption was detected (bounded by [DatabaseRecovery.MAX_ATTEMPTS]). */
        val attempts: Int = 0,
        /** Base name of the quarantined damaged files, once moved aside. */
        val quarantine: String? = null,
        val outcome: String? = null,
        /** Comma-separated permanent tables with rows that could not be recovered. */
        val lost: String? = null,
    ) {
        /** Whether anything may open the database: never while damaged or mid-repair (it would recreate it empty). */
        val blocksOpen: Boolean get() = phase == Phase.CORRUPTION_DETECTED || phase == Phase.REPAIRING || phase == Phase.FAILED
    }

    fun read(): Snapshot = runCatching {
        if (!file.isFile) return Snapshot()
        val p = Properties().apply { file.inputStream().use { load(it) } }
        Snapshot(
            phase = p.getProperty(K_PHASE)?.let { runCatching { Phase.valueOf(it) }.getOrNull() } ?: Phase.NONE,
            detectedAt = p.getProperty(K_AT)?.toLongOrNull() ?: 0,
            reason = p.getProperty(K_REASON),
            attempts = p.getProperty(K_ATTEMPTS)?.toIntOrNull() ?: 0,
            quarantine = p.getProperty(K_QUARANTINE),
            outcome = p.getProperty(K_OUTCOME),
            lost = p.getProperty(K_LOST),
        )
    }.getOrDefault(Snapshot())

    @Synchronized
    open fun write(s: Snapshot) {
        val p = Properties()
        p.setProperty(K_PHASE, s.phase.name)
        p.setProperty(K_AT, s.detectedAt.toString())
        p.setProperty(K_ATTEMPTS, s.attempts.toString())
        s.reason?.let { p.setProperty(K_REASON, it.take(MAX_REASON)) }
        s.quarantine?.let { p.setProperty(K_QUARANTINE, it) }
        s.outcome?.let { p.setProperty(K_OUTCOME, it) }
        s.lost?.let { p.setProperty(K_LOST, it) }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + TMP)
        java.io.FileOutputStream(tmp).use { out -> p.store(out, null); out.fd.sync() }
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "recovery state not written" }
        }
    }

    /**
     * Called from SQLite's corruption callback (any thread). Records the first report; a repeat while already
     * pending keeps the original time and attempt count, so a damaged file reporting on every query cannot reset
     * the retry limit.
     */
    @Synchronized
    fun markCorruption(reason: String?) {
        val s = read()
        if (s.phase == Phase.CORRUPTION_DETECTED || s.phase == Phase.REPAIRING || s.phase == Phase.FAILED) return
        write(Snapshot(phase = Phase.CORRUPTION_DETECTED, detectedAt = clock(), reason = reason, attempts = 0))
    }

    fun clear() = write(Snapshot())

    companion object {
        const val FILE_NAME = "owntv-recovery.properties"
        private const val TMP = ".tmp"
        private const val MAX_REASON = 300
        private const val K_PHASE = "phase"
        private const val K_AT = "detectedAt"
        private const val K_REASON = "reason"
        private const val K_ATTEMPTS = "attempts"
        private const val K_QUARANTINE = "quarantine"
        private const val K_OUTCOME = "outcome"
        private const val K_LOST = "lost"

        fun forDatabase(dbFile: File): DatabaseRecoveryState = DatabaseRecoveryState(File(dbFile.parentFile, FILE_NAME))
    }
}

/**
 * Whether this process may open the database. Decided once at process start (OwnTVApp, before Koin and WorkManager)
 * from [DatabaseRecoveryState], and closed for the duration of a repair: while the file is damaged or moved aside,
 * an open from a worker or a background job would otherwise let Room create a new, EMPTY database in its place.
 */
object DatabaseRecoveryGate {
    @Volatile var openAllowed: Boolean = true
        private set

    fun initAtProcessStart(state: DatabaseRecoveryState) {
        openAllowed = !state.read().blocksOpen
    }

    fun close() { openAllowed = false }
}
