package tv.own.owntv.core.download

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import tv.own.owntv.core.database.dao.DownloadDao
import tv.own.owntv.core.database.entity.DownloadEntity
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * STORAGE-004: download files whose owning rows are gone.
 *
 * Deleting a profile cascades its `downloads` rows, but the files stayed on disk — gigabytes no screen can show
 * or delete. Ownership is the database: a file is a download while any `downloads` row (any profile, any status)
 * names its path. Two profiles that download the same title share one path (`Movies/<name>.<ext>`), so a file
 * is only ever removed once NO row references it.
 *
 * Two mechanisms, both idempotent:
 *  - Profile deletion: the profile's transfers are stopped, its paths are written to a small pending-deletion
 *    ledger, the profile is deleted, then each ledger path no longer referenced is deleted. A crash in between
 *    leaves the ledger, which the next maintenance run finishes. The ledger only ever holds paths that came
 *    from this app's own download rows, so it may cover a user-chosen download folder too.
 *  - Orphan sweep: inside the app's OWN download folder only (`<app external files>/OwnTV/Movies` and
 *    `/Series`, the layout downloads are written in), regular files that no row references and that have not
 *    been written for [MIN_ORPHAN_AGE_MS] (so a transfer that has just been queued, or a file another app
 *    process is still writing, is never touched). A user-chosen folder is never swept: it can hold the
 *    customer's own files. Nothing is chosen by name or age alone.
 */
class DownloadFileCleanup(
    private val downloadDao: DownloadDao,
    private val transfers: Transfers,
    private val ledger: Ledger,
    /** The app's own download root (`StorageAccess.defaultRoot`), or null when unavailable. */
    private val appRoot: () -> File?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Stop / release a transfer (the [DownloadEngine] in production). */
    interface Transfers {
        suspend fun stop(id: Long)
        fun release(id: Long)
    }

    /** Paths waiting to be deleted, kept across process death. */
    interface Ledger {
        fun add(paths: Collection<String>)
        fun all(): Set<String>
        fun remove(path: String)
    }

    /**
     * Before [profileId] is deleted: stop its transfers (so nothing keeps writing into a file about to go) and
     * record its files in the ledger. Returns the download ids to hand back to [afterProfileDeleted].
     */
    suspend fun beforeProfileDeleted(profileId: Long): List<Long> = withContext(Dispatchers.IO) {
        val rows = downloadDao.forProfile(profileId)
        rows.forEach { transfers.stop(it.id) }
        ledger.add(rows.mapNotNull { it.filePath?.takeIf(String::isNotBlank) })
        rows.map { it.id }
    }

    /** After the profile (and so its rows) is gone: release the stopped transfers and finish the ledger. */
    suspend fun afterProfileDeleted(stoppedIds: List<Long>): Int {
        stoppedIds.forEach(transfers::release)
        return processLedger()
    }

    /**
     * Delete every ledger file no row references any more; a referenced one (another profile's copy of the same
     * title) is kept. Each entry leaves the ledger once decided. Returns files deleted.
     */
    suspend fun processLedger(): Int = withContext(Dispatchers.IO) {
        val pending = ledger.all()
        if (pending.isEmpty()) return@withContext 0
        val owned = ownedPaths()
        var deleted = 0
        for (path in pending) {
            ensureActive()
            val file = File(path)
            if (canonical(file) !in owned && file.isFile && file.delete()) deleted++
            ledger.remove(path)
        }
        deleted
    }

    /** Remove unreferenced, settled files from the app's own download folder. Returns files deleted. */
    suspend fun sweepOrphans(): Int = withContext(Dispatchers.IO) {
        val root = appRoot() ?: return@withContext 0
        val owned = ownedPaths()
        val now = clock()
        var deleted = 0
        for (sub in DOWNLOAD_SUBDIRS) {
            val dir = File(root, sub)
            if (!dir.isDirectory) continue
            for (file in dir.walkBottomUp()) {
                coroutineContext.ensureActive()
                when {
                    file.isFile -> {
                        val settled = now - file.lastModified() >= MIN_ORPHAN_AGE_MS
                        if (settled && canonical(file) !in owned && file.delete()) deleted++
                    }
                    // Empty show/season folders left behind; never the Movies/Series folder itself.
                    file.isDirectory && file != dir && file.list()?.isEmpty() == true -> file.delete()
                }
            }
        }
        deleted
    }

    private suspend fun ownedPaths(): Set<String> = downloadDao.ownedFilePaths().mapTo(HashSet()) { canonical(File(it)) }

    companion object {
        private fun canonical(f: File): String = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)

        /**
         * Whether [path] is used by more than ONE download row, i.e. by another profile's download of the same
         * title too. [ownedPaths] is [DownloadDao.ownedFilePaths], which still includes the row being deleted.
         */
        /**
         * STORAGE-009: another profile's COMPLETED download of this very file, when the file is still there. Such a
         * file is finished and may be playing: a second profile's download of it (or a retry) must adopt it, never
         * rewrite it — a server that ignores the resume Range answers 200 and the transfer truncates it from zero.
         */
        fun completedSibling(others: List<DownloadEntity>, file: File): DownloadEntity? =
            others.firstOrNull { it.status == tv.own.owntv.core.model.DownloadStatus.COMPLETED }
                ?.takeIf { file.isFile && file.length() > 0L }

        fun isShared(ownedPaths: List<String>, path: String): Boolean {
            val target = canonical(File(path))
            return ownedPaths.count { canonical(File(it)) == target } > 1
        }

        /** The folders downloads are written in under a download root (see DownloadManager.enqueue callers). */
        val DOWNLOAD_SUBDIRS = listOf("Movies", "Series")
        const val MIN_ORPHAN_AGE_MS = 24L * 60 * 60 * 1000
    }
}

/** [DownloadFileCleanup.Ledger] in a private SharedPreferences file (a few paths at most). */
class SharedPrefsDownloadLedger(context: Context) : DownloadFileCleanup.Ledger {
    private val prefs: SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    @Synchronized override fun add(paths: Collection<String>) {
        if (paths.isEmpty()) return
        prefs.edit(commit = true) { putStringSet(KEY, all() + paths) }
    }

    @Synchronized override fun all(): Set<String> = prefs.getStringSet(KEY, emptySet())?.toSet() ?: emptySet()

    @Synchronized override fun remove(path: String) {
        prefs.edit(commit = true) { putStringSet(KEY, all() - path) }
    }

    private companion object {
        const val FILE = "download_cleanup"
        const val KEY = "pending_deletions"
    }
}

/** [DownloadFileCleanup.Transfers] backed by the download engine. */
class EngineTransfers(private val engine: DownloadEngine) : DownloadFileCleanup.Transfers {
    override suspend fun stop(id: Long) = engine.suspendTransfer(id)
    override fun release(id: Long) = engine.release(id)
}
