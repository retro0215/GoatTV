package tv.own.owntv.core.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest

/**
 * UPD-004: the verified update was opened with `ACTION_VIEW` on a FileProvider URI. Android said nothing back: a
 * missing "install unknown apps" permission left TV users stuck on a screen with no way to the setting, a refused
 * package showed only "App not installed", and the dialog returned to "Available" the instant the intent was sent.
 *
 * Now (after UPD-001's verification, which is unchanged):
 *  1. Permission first: without "install unknown apps" for this app (Android 8+), nothing is staged; the customer
 *     is told where to allow it.
 *  2. One session at a time: any earlier session of ours (abandoned by a killed process, or a previous attempt) is
 *     abandoned before a new one is created — never two installer sessions.
 *  3. The exact bytes: the APK is streamed into the PackageInstaller session while being hashed, and the session is
 *     committed only if those bytes are the ones verified (the download's SHA-256). Anything else abandons it.
 *  4. Android's confirmation is kept: committing from a normal app always ends in STATUS_PENDING_USER_ACTION, whose
 *     system screen the customer must accept. The result ([outcome]) is reported back: success is never claimed by
 *     us (the app is replaced when it succeeds), a cancel is a choice, a refusal carries the installer's reason.
 * If the platform cannot open a session at all ([Backend.create] throws: some older or vendor installers), the same
 * verified file falls back to the previous `ACTION_VIEW` route ([Result.UseFallback]); verification is never relaxed.
 */
class UpdateInstaller(private val backend: Backend) {

    interface Backend {
        /** "Install unknown apps" granted to this app (always true before Android 8, where it is install-time). */
        fun canInstall(): Boolean
        /** Ids of this app's own open installer sessions. */
        fun ownSessions(): List<Int>
        fun abandon(sessionId: Int)
        fun create(sizeBytes: Long): Int
        /** Write [input] into the session as its single APK. */
        fun write(sessionId: Int, input: InputStream, sizeBytes: Long)
        /** Commit; the result arrives as a status broadcast (see [outcome]). */
        fun commit(sessionId: Int)
    }

    sealed interface Result {
        /** Committed; Android now asks the customer to confirm. */
        data class Committed(val sessionId: Int) : Result
        data object PermissionNeeded : Result
        /** The bytes reaching the installer were not the verified ones: abandoned, nothing installed. */
        data object BytesChanged : Result
        /** No session could be created on this device: use the legacy route with the same verified file. */
        data object UseFallback : Result
    }

    /** Serialised: a second request waits, then replaces the first one's session (never two at once). */
    @Synchronized
    fun install(apk: File, verifiedSha256: String): Result {
        if (!backend.canInstall()) return Result.PermissionNeeded
        abandonOwnSessions()
        val id = try {
            backend.create(apk.length())
        } catch (e: Exception) {
            return Result.UseFallback
        }
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestInputStream(apk.inputStream(), digest).use { backend.write(id, it, apk.length()) }
            val written = digest.digest().joinToString("") { "%02x".format(it) }
            if (!written.equals(verifiedSha256, ignoreCase = true)) {
                backend.abandon(id)
                return Result.BytesChanged
            }
            backend.commit(id)
            return Result.Committed(id)
        } catch (e: Exception) {
            runCatching { backend.abandon(id) }
            throw e
        }
    }

    /** Sessions left by a killed process or an earlier attempt (called before staging and at start-up). */
    fun abandonOwnSessions(): Int {
        val ids = runCatching { backend.ownSessions() }.getOrDefault(emptyList())
        ids.forEach { runCatching { backend.abandon(it) } }
        return ids.size
    }

    enum class Outcome { NEEDS_CONFIRMATION, INSTALLED, CANCELLED, FAILED }

    companion object {
        /** What a PackageInstaller status broadcast means for the customer. */
        fun outcome(status: Int): Outcome = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> Outcome.NEEDS_CONFIRMATION
            PackageInstaller.STATUS_SUCCESS -> Outcome.INSTALLED
            PackageInstaller.STATUS_FAILURE_ABORTED -> Outcome.CANCELLED
            else -> Outcome.FAILED
        }

        const val STATUS_ACTION_SUFFIX = ".UPDATE_INSTALL_STATUS"
        private const val SESSION_ENTRY = "update"
    }

    /** [Backend] on the platform PackageInstaller. */
    class AndroidBackend(private val context: Context) : Backend {
        private val installer get() = context.packageManager.packageInstaller

        override fun canInstall(): Boolean =
            Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

        override fun ownSessions(): List<Int> = installer.mySessions.map { it.sessionId }

        override fun abandon(sessionId: Int) = installer.abandonSession(sessionId)

        override fun create(sizeBytes: Long): Int {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(sizeBytes)
            }
            return installer.createSession(params)
        }

        override fun write(sessionId: Int, input: InputStream, sizeBytes: Long) {
            installer.openSession(sessionId).use { session ->
                session.openWrite(SESSION_ENTRY, 0, sizeBytes).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
        }

        override fun commit(sessionId: Int) {
            val intent = Intent(context.packageName + STATUS_ACTION_SUFFIX).setPackage(context.packageName)
            // MUTABLE: the installer fills in the status extras. The intent is explicit to this package.
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
            installer.openSession(sessionId).use { it.commit(pending.intentSender) }
        }
    }
}
