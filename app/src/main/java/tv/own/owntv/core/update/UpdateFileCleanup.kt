package tv.own.owntv.core.update

import java.io.File

/**
 * STORAGE-006: the in-app update APK (`filesDir/updates/update.apk`, tens of MB) was never deleted — not after it
 * was installed, not after a failed or cancelled download.
 *
 * The rule needs no bookkeeping: the APK itself says which version it is ([archiveVersion], from the package
 * manager's archive parser — a version read, not a signature or integrity check; that is UPD-001). Only regular
 * files directly in the app's own update folder are considered, and only by these names:
 *
 * - `*.apk` whose version is NEWER than the installed one: a pending update the customer has not installed — kept
 *   (it is also the file a running installer reads).
 * - `*.apk` at or below the installed version: installed (or superseded) — deleted.
 * - `*.apk` that does not parse as a package: an interrupted download from before downloads were written to a
 *   `.part` file — deleted.
 * - `*.part`: a download that never finished — deleted, but never while a download is running (the caller passes
 *   [busy] under the same lock that starts one).
 *
 * Anything else in the folder is left alone. The installed app lives elsewhere and is never touched.
 */
object UpdateFileCleanup {
    const val DIR = "updates"
    const val APK = "update.apk"
    const val PART_SUFFIX = ".part"

    enum class Verdict { KEEP_PENDING, DELETE_INSTALLED, DELETE_UNREADABLE, DELETE_PARTIAL, KEEP_UNKNOWN }

    fun verdict(file: File, currentVersion: String, archiveVersion: (File) -> String?): Verdict = when {
        !file.isFile -> Verdict.KEEP_UNKNOWN
        file.name.endsWith(PART_SUFFIX) -> Verdict.DELETE_PARTIAL
        !file.name.endsWith(".apk") -> Verdict.KEEP_UNKNOWN
        else -> when (val v = runCatching { archiveVersion(file) }.getOrNull()) {
            null -> Verdict.DELETE_UNREADABLE
            else -> if (ReleaseSelection.isNewer(v, currentVersion)) Verdict.KEEP_PENDING else Verdict.DELETE_INSTALLED
        }
    }

    /** Apply [verdict] to every file in [dir] (not recursive). Nothing at all while [busy]. Returns files deleted. */
    fun sweep(dir: File, busy: Boolean, currentVersion: String, archiveVersion: (File) -> String?): Int {
        if (busy) return 0
        val files = dir.listFiles() ?: return 0
        return files.count { f ->
            when (verdict(f, currentVersion, archiveVersion)) {
                Verdict.DELETE_INSTALLED, Verdict.DELETE_UNREADABLE, Verdict.DELETE_PARTIAL -> f.delete()
                Verdict.KEEP_PENDING, Verdict.KEEP_UNKNOWN -> false
            }
        }
    }
}
