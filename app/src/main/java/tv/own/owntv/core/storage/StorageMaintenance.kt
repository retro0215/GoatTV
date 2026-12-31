package tv.own.owntv.core.storage

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import tv.own.owntv.core.download.DownloadFileCleanup
import java.io.File
import java.util.concurrent.TimeUnit
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * Phase 4 automatic storage management: one pass, about daily, from [StorageMaintenanceWorker].
 *
 *  1. Download files: finish an interrupted profile-deletion ledger, then sweep unreferenced files from the
 *     app's own download folder (STORAGE-004). No database lock is needed for this.
 *  2. While holding the guide import gate (so no import runs, and none starts): delete expired programmes
 *     in bounded batches (STORAGE-001), then — only while no player is open — checkpoint the WAL and VACUUM
 *     when the thresholds say so (STORAGE-003). If an import holds the gate the database part is skipped and
 *     retried at the next run; nothing waits.
 *
 * Phase 4B adds, before the database part: obsolete update APKs (STORAGE-006), deleted playlists' guides and
 * orphaned guide data (STORAGE-005, under the same gate), and the small-store retention (STORAGE-007). A VACUUM
 * that is running when a player opens is interrupted (SQLite rolls it back), so playback never waits behind it.
 *
 * It never deletes customer data: only programmes past the retention window, guide data no playlist or feed
 * owns, download and update files nothing owns, expired re-fetchable caches, reminders of deleted profiles, and
 * free pages inside the database file. Settings, playlists, profiles, favourites, history, valid reminders and
 * active downloads are untouched by construction. Each step is independent: one failing does not stop the rest.
 */
class StorageMaintenance(
    private val epg: Epg,
    private val downloads: DownloadFileCleanup,
    private val database: DatabaseMaintenance,
    private val playerOpen: () -> Boolean,
    private val walFile: () -> File?,
    private val usableBytes: () -> Long,
    private val state: State,
    private val clock: () -> Long = System::currentTimeMillis,
    /** STORAGE-005: [tv.own.owntv.core.epg.GuideStorageCleanup.sweep]. */
    private val guides: suspend () -> tv.own.owntv.core.epg.GuideStorageCleanup.SweepReport? = { null },
    /** STORAGE-007: [DataRetention.run]. */
    private val retention: suspend (playerOpen: Boolean) -> DataRetention.Report? = { null },
    /** STORAGE-006: [tv.own.owntv.core.update.UpdateManager.cleanUpDownloadedUpdates]. */
    private val updateFiles: () -> Int = { 0 },
    /** Memory available for a VACUUM's temporary copy ([CompactionPolicy.Decision.LOW_MEMORY]). */
    private val availableMemory: () -> Long = { Long.MAX_VALUE },
) {
    /** The two guide calls this needs ([tv.own.owntv.core.repository.EpgRepository] in production). */
    interface Epg {
        suspend fun <T : Any> whenNoImport(block: suspend () -> T): T?
        suspend fun pruneExpired(now: Long): Int
    }

    /** When the last VACUUM was attempted (persisted, so a failing VACUUM can never loop). */
    interface State {
        var lastVacuumAttemptAt: Long
    }

    data class Summary(
        val ledgerFilesDeleted: Int,
        val orphanFilesDeleted: Int,
        /** Null when an import held the gate and the database part was skipped. */
        val expiredProgrammesDeleted: Int?,
        val database: DatabaseMaintenance.Report?,
        val skippedForPlayback: Boolean,
        val updateFilesDeleted: Int = 0,
        val guides: tv.own.owntv.core.epg.GuideStorageCleanup.SweepReport? = null,
        val retention: DataRetention.Report? = null,
        /** A player opened while the database part ran, which was then stopped (and rolled back). */
        val stoppedForPlayback: Boolean = false,
    )

    suspend fun run(): Summary {
        val ledger = step("download ledger") { downloads.processLedger() } ?: 0
        val orphans = step("download sweep") { downloads.sweepOrphans() } ?: 0
        val updates = step("update files") { updateFiles() } ?: 0
        val guideReport = step("guide sweep") { guides() }
        val retained = step("retention") { retention(playerOpen()) }
        var report: DatabaseMaintenance.Report? = null
        var skippedForPlayback = false
        var stoppedForPlayback = false
        val pruned = epg.whenNoImport {
            // Phase 10O: a storage stop ends the prune, not maintenance: the WAL checkpoint below is what frees space.
            val n = try {
                epg.pruneExpired(clock())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!tv.own.owntv.core.database.WalGuard.isStorageFailure(e)) throw e
                SafeLog.w(TAG, "guide prune stopped for storage; continuing with the database checkpoint", e)
                0
            }
            if (playerOpen()) {
                skippedForPlayback = true
            } else {
                report = stopIfPlaybackStarts(onStopped = { stoppedForPlayback = true }) {
                    database.run(
                        walFile = walFile(),
                        usableBytes = usableBytes,
                        lastVacuumAttemptAt = state.lastVacuumAttemptAt,
                        now = clock(),
                        onVacuumAttempt = { state.lastVacuumAttemptAt = it },
                        availableMemory = availableMemory,
                    )
                }
            }
            n
        }
        return Summary(ledger, orphans, pruned, report, skippedForPlayback, updates, guideReport, retained, stoppedForPlayback)
            .also(::log)
    }

    /**
     * Phase 4B safety review: the player check above happens once, but a VACUUM can take seconds to minutes on
     * eMMC and holds the database's write connection meanwhile, so a player opened during it waited for every
     * progress save. Watch for a player while [block] runs and cancel it when one opens: the cancellation reaches
     * SQLite's interrupt and the VACUUM rolls back. Returns null when stopped that way.
     */
    private suspend fun <T : Any> stopIfPlaybackStarts(onStopped: () -> Unit, block: suspend () -> T): T? = coroutineScope {
        var stopped = false
        val work = async { block() }
        val watch = launch {
            while (isActive) {
                delay(PLAYBACK_POLL_MS)
                if (playerOpen()) { stopped = true; onStopped(); work.cancel(); break }
            }
        }
        try {
            work.await()
        } catch (c: CancellationException) {
            if (stopped && isActive) null else throw c
        } finally {
            watch.cancel()
        }
    }

    private suspend fun <T> step(name: String, block: suspend () -> T): T? = try {
        block()
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        SafeLog.w(TAG, "maintenance step failed: $name", e)
        null
    }

    private fun log(s: Summary) {
        val db = s.database
        val dbLine = if (db == null) "db=skipped" else
            "decision=${db.decision} vacuumed=${db.vacuumed} checkpointed=${db.checkpointed} " +
                "file=${db.before.fileBytes}->${db.after.fileBytes} free=${db.before.freeBytes}->${db.after.freeBytes} " +
                "wal=${db.before.walBytes}->${db.after.walBytes} ms=${db.ms}"
        val g = s.guides
        val r = s.retention
        SafeLog.i(TAG, "storage maintenance ledger=${s.ledgerFilesDeleted} orphans=${s.orphanFilesDeleted} " +
            "updates=${s.updateFilesDeleted} guides=${g?.orphanGuides ?: "skipped"} guideRows=${g?.programmesRemoved ?: 0} " +
            "guideCaches=${g?.expiredCaches ?: 0} metadata=${r?.metadata ?: "skipped"} providerMetadata=${r?.providerMetadata ?: 0} " +
            "reminders=${r?.orphanReminders ?: 0} subShift=${r?.subtitleShiftFiles ?: 0} " +
            "expired=${s.expiredProgrammesDeleted ?: "skipped"} playback=${s.skippedForPlayback} " +
            "stoppedForPlayback=${s.stoppedForPlayback} $dbLine")
    }

    companion object {
        private const val TAG = "StorageMaintenance"
        const val WORK_NAME = "storage-maintenance"
        const val INTERVAL_HOURS = 24L
        const val FLEX_HOURS = 6L
        /** How often a running database pass checks whether a player opened. */
        const val PLAYBACK_POLL_MS = 1_000L

        /** Keep exactly one daily schedule (unique + UPDATE: re-registering on every start adds nothing). */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<StorageMaintenanceWorker>(INTERVAL_HOURS, TimeUnit.HOURS, FLEX_HOURS, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}

/** [StorageMaintenance.State] in a private SharedPreferences file. */
class SharedPrefsMaintenanceState(context: Context) : StorageMaintenance.State {
    private val prefs: SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    override var lastVacuumAttemptAt: Long
        get() = prefs.getLong(KEY_VACUUM, 0L)
        set(value) = prefs.edit(commit = true) { putLong(KEY_VACUUM, value) }

    private companion object {
        const val FILE = "storage_maintenance"
        const val KEY_VACUUM = "last_vacuum_attempt_at"
    }
}

/** Daily storage maintenance. Never fails: a stopped or broken run simply waits for the next period. */
class StorageMaintenanceWorker(
    context: Context,
    params: WorkerParameters,
    private val maintenance: StorageMaintenance,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        try {
            maintenance.run()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            SafeLog.w("StorageMaintenance", "maintenance failed", e)
        }
        return Result.success()
    }
}
