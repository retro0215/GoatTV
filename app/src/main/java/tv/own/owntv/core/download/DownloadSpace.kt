package tv.own.owntv.core.download

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException

/** How full the download volume is (a seam: tests use a fake volume, never the computer's real disk). */
interface DownloadSpace {
    /** Bytes an app may still write on the volume holding [dir]. */
    fun usableBytes(dir: File): Long
    /** The volume's size; 0 when it cannot be read (then nothing is known about the free space either). */
    fun totalBytes(dir: File): Long
}

/**
 * The real volume: java.io.File's own figures for the folder the download is written to (a removable card or USB drive
 * included). Deliberately NOT StorageManager.getAllocatableBytes: that counts other apps' clearable caches, and a guard
 * that plans on Android evicting them to fit a film would run the TV's own storage down further than it should.
 */
object FileDownloadSpace : DownloadSpace {
    @android.annotation.SuppressLint("UsableSpace")
    override fun usableBytes(dir: File): Long = runCatching { dir.usableSpace }.getOrDefault(0L)
    override fun totalBytes(dir: File): Long = runCatching { dir.totalSpace }.getOrDefault(0L)
}

/**
 * BUG-044: downloads had no free-space check, so a large film could fill the device (Android and every other app
 * then misbehave), retries kept writing partial files, and a disk-full write was retried like a network error.
 *
 * The rule, checked on the volume the download is actually written to (a removable card or USB drive included):
 *  - a [RESERVE_BYTES] reserve is always left free for Android and the rest of the device (the same reserve the
 *    database maintenance keeps);
 *  - with a known size, what is still to come (total minus the bytes already on disk, so a resume only needs the
 *    remainder) plus the reserve must fit before the transfer starts;
 *  - with an unknown size (no Content-Length), only the reserve can be checked; it is checked again every
 *    [CHECK_EVERY_BYTES] while writing, for every download, because other apps use the same disk meanwhile;
 *  - a volume that cannot report its size (some storage providers) is [Verdict.UNKNOWN]: the download is not blocked
 *    on a guess, and a real disk-full write still stops it ([isDiskFull]). Nothing promises an exact guarantee.
 * Downloads run one at a time ([DownloadEngine.drainQueue]), so a queued download is checked when its turn comes.
 * Nothing is ever deleted to make room.
 */
object DownloadSpaceGuard {
    const val RESERVE_BYTES = 256L * 1024 * 1024
    const val CHECK_EVERY_BYTES = 16L * 1024 * 1024

    enum class Verdict { OK, INSUFFICIENT, UNKNOWN }

    fun check(usableBytes: Long, volumeBytes: Long, remainingBytes: Long?): Verdict {
        if (volumeBytes <= 0L) return Verdict.UNKNOWN
        val need = (remainingBytes ?: 0L).coerceAtLeast(0L) + RESERVE_BYTES
        return if (usableBytes >= need) Verdict.OK else Verdict.INSUFFICIENT
    }

    /** True when a write failed because the volume is full (ENOSPC / EDQUOT), not because the network did. */
    fun isDiskFull(e: Throwable): Boolean {
        var t: Throwable? = e
        var hops = 0
        while (t != null && hops++ < 6) {
            val m = t.message.orEmpty()
            if (t is IOException && (m.contains("ENOSPC") || m.contains("No space left", ignoreCase = true) || m.contains("EDQUOT"))) return true
            t = t.cause
        }
        return false
    }
}

/**
 * BUG-044: why a download failed, when the customer can act on it ("not enough storage"), kept without a database
 * migration in a small preference file keyed by download id. The Downloads screen shows the storage message for
 * these, and Retry then resumes the partial file instead of starting over. Cleared when the download is retried,
 * resumed, completed or deleted.
 */
open class DownloadFailureReasons {
    protected val _storageFailures = MutableStateFlow<Set<Long>>(emptySet())
    val storageFailures: StateFlow<Set<Long>> = _storageFailures.asStateFlow()

    open fun markStorage(id: Long) { _storageFailures.value = _storageFailures.value + id }
    open fun clear(id: Long) { if (id in _storageFailures.value) _storageFailures.value = _storageFailures.value - id }
    fun isStorage(id: Long): Boolean = id in _storageFailures.value

    /** Production: survives an app restart. */
    class Persistent(context: Context) : DownloadFailureReasons() {
        private val prefs = context.getSharedPreferences("download_failure_reasons", Context.MODE_PRIVATE)

        init {
            _storageFailures.value = prefs.getStringSet(KEY, emptySet()).orEmpty().mapNotNull { it.toLongOrNull() }.toSet()
        }

        override fun markStorage(id: Long) { super.markStorage(id); save() }
        override fun clear(id: Long) { super.clear(id); save() }
        private fun save() = prefs.edit { putStringSet(KEY, _storageFailures.value.map { it.toString() }.toSet()) }

        private companion object { const val KEY = "storage" }
    }
}
