package tv.own.owntv.core.update

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * UPD-001: what an update must prove before it is handed to Android's package installer. Before this, the only
 * check was "more than 0 bytes arrived": a truncated download reached the installer as a bare "App not installed"
 * and stayed on disk; any APK at the release URL — another brand's, another signer's, an older one — was offered.
 *
 * Checks, in order (each failure keeps the installer closed and deletes the download):
 *  1. Transport ([UpdateUrlPolicy]): HTTPS only, GitHub's release hosts only, also after redirects.
 *  2. Completeness ([ApkVerifier.verifyDownload]): bytes == Content-Length == the release's asset size.
 *  3. Integrity: SHA-256 == the release asset's digest, when the release metadata carries one. This catches
 *     corruption and CDN tampering; it is NOT proof of authenticity (whoever can publish a release sets it too).
 *  4. The package itself ([ApkVerifier.verifyPackage], from Android's archive parser): readable; this app's
 *     package name (which also isolates the brands: each has its own applicationId); a versionCode above the
 *     installed one (no downgrade, no reinstall); its versionName matches the release it was announced as; and
 *     signed by this app's signing identity — the proof of authenticity — with key rotation honoured.
 * Android then applies its own checks on install, unchanged (same signer for an update, user confirmation).
 */
object ApkVerifier {

    enum class Reason {
        /** Fewer (or more) bytes than announced: an interrupted or cut download. */
        INCOMPLETE,
        /** Bytes differ from the release's published digest: corrupted or altered on the way. */
        CHECKSUM_MISMATCH,
        /** Android cannot read it as an app package. */
        UNREADABLE,
        /** Another app's (or another brand's) package. */
        WRONG_PACKAGE,
        /** Not newer than the installed app (same or lower versionCode). */
        NOT_NEWER,
        /** The package is not the version its release announced. */
        VERSION_MISMATCH,
        /** Signing certificates could not be read: authenticity cannot be established, so it is refused. */
        SIGNER_UNKNOWN,
        /** Signed by a key this app has never been signed with. */
        WRONG_SIGNER,
    }

    /**
     * Signing identity as SHA-256 fingerprints of the certificates. [current] is the set signing the APK now
     * (several only for a multi-signer APK); [lineage] is the APK Signature Scheme v3 rotation history, oldest
     * first and ending with the current key (empty when there is no rotation history).
     */
    data class Signers(val current: Set<String>, val lineage: List<String> = emptyList())

    data class PackageFacts(val packageName: String, val versionCode: Long, val versionName: String?, val signers: Signers?)

    /** What the release metadata promised. [sizeBytes] and [sha256] are absent for releases that do not carry them. */
    data class Expected(val version: String, val sizeBytes: Long? = null, val sha256: String? = null)

    fun verifyDownload(copied: Long, contentLength: Long, expected: Expected, sha256: String): Reason? = when {
        copied <= 0 -> Reason.INCOMPLETE
        contentLength > 0 && copied != contentLength -> Reason.INCOMPLETE
        expected.sizeBytes != null && expected.sizeBytes > 0 && copied != expected.sizeBytes -> Reason.INCOMPLETE
        expected.sha256 != null && !expected.sha256.equals(sha256, ignoreCase = true) -> Reason.CHECKSUM_MISMATCH
        else -> null
    }

    fun verifyPackage(apk: PackageFacts?, installed: PackageFacts, expected: Expected): Reason? = when {
        apk == null -> Reason.UNREADABLE
        apk.packageName != installed.packageName -> Reason.WRONG_PACKAGE
        apk.versionCode <= installed.versionCode -> Reason.NOT_NEWER
        !sameRelease(apk.versionName, expected.version) -> Reason.VERSION_MISMATCH
        apk.signers == null || installed.signers == null || apk.signers.current.isEmpty() || installed.signers.current.isEmpty() -> Reason.SIGNER_UNKNOWN
        !signersCompatible(apk.signers, installed.signers) -> Reason.WRONG_SIGNER
        else -> null
    }

    /**
     * The APK may update this app when it is signed by exactly the installed signer set, or — key rotation (APK
     * Signature Scheme v3, Android 9+) — when its rotation history proves the installed key handed over to the
     * new one. A history that only goes the other way (an APK signed by an OLDER key the app has since rotated
     * away from) is refused: that is a rollback to a retired key.
     */
    fun signersCompatible(apk: Signers, installed: Signers): Boolean {
        if (apk.current == installed.current) return true
        if (apk.current.size != 1 || installed.current.size != 1) return false
        val installedKey = installed.current.single()
        val apkKey = apk.current.single()
        val history = apk.lineage
        return history.isNotEmpty() && history.last() == apkKey && installedKey in history.dropLast(1)
    }

    /** "4.6.3" matches "4.6.3", "4.6.3-tutorialtest"; the X.Y.Z must be identical. */
    private fun sameRelease(versionName: String?, announced: String): Boolean {
        val x = versionName?.let { VERSION.find(it)?.value } ?: return false
        return x == VERSION.find(announced)?.value
    }

    private val VERSION = Regex("""\d+\.\d+\.\d+""")

    fun fingerprint(certificate: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(certificate).joinToString("") { "%02x".format(it) }
}

/** Where update files may come from: GitHub release downloads over HTTPS. */
object UpdateUrlPolicy {
    /** github.com serves the asset URL and redirects to GitHub's release-asset storage. */
    val TRUSTED_HOSTS = setOf("github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")

    fun isTrusted(url: HttpUrl?): Boolean = url != null && url.isHttps && url.host.lowercase() in TRUSTED_HOSTS
    fun isTrusted(url: String): Boolean = isTrusted(url.toHttpUrlOrNull())
}

/**
 * Downloads the release APK into [part] (STORAGE-006's `.part` file) and checks it is complete and intact. JVM-only
 * logic (OkHttp, files), so every failure path is testable without a device. Throws [UpdateRejected] or
 * [IOException]; on any exception the caller deletes [part].
 */
class UpdateDownloader(
    private val client: OkHttpClient,
    private val userAgent: String,
    private val usableBytes: (File) -> Long,
) {
    data class Result(val bytes: Long, val sha256: String)

    fun download(info: UpdateManager.UpdateInfo, part: File, isActive: () -> Boolean, onProgress: (Int) -> Unit): Result {
        if (!UpdateUrlPolicy.isTrusted(info.apkUrl)) throw UpdateRejected(UpdateRejected.Kind.UNTRUSTED_SOURCE)
        part.parentFile?.mkdirs()
        part.delete() // never build on top of an earlier attempt
        val request = Request.Builder().url(info.apkUrl).header("User-Agent", userAgent).build()
        client.newCall(request).execute().use { resp ->
            // Redirects are followed by OkHttp; the URL that actually answered must be trusted as well.
            if (!UpdateUrlPolicy.isTrusted(resp.request.url)) throw UpdateRejected(UpdateRejected.Kind.UNTRUSTED_SOURCE)
            if (!resp.isSuccessful) throw DownloadHttpException(resp.code)
            val body = resp.body
            val total = body.contentLength()
            val announced = info.sizeBytes ?: total
            // The download plus the installer's own staging copy: room for the APK twice.
            if (announced > 0 && usableBytes(part.parentFile ?: part) < announced * 2) {
                throw UpdateRejected(UpdateRejected.Kind.NOT_ENOUGH_SPACE, requiredBytes = announced * 2)
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            body.byteStream().use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (!isActive()) throw kotlinx.coroutines.CancellationException("update download cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        copied += n
                        if (total > 0) onProgress((copied * 100 / total).toInt().coerceIn(0, 100))
                    }
                    output.fd.sync()
                }
            }
            if (copied == 0L) throw EmptyDownloadException()
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            val expected = ApkVerifier.Expected(info.version, info.sizeBytes, info.sha256)
            ApkVerifier.verifyDownload(copied, total, expected, sha)?.let { throw UpdateRejected.of(it) }
            return Result(copied, sha)
        }
    }
}

/**
 * The only order an update may take: download (complete and intact), verify the package, finalise the file, and
 * only then open the installer. A failure at any step throws, so [install] can never run after a refusal.
 */
object UpdateInstallGate {
    fun proceed(download: () -> Unit, verify: () -> ApkVerifier.Reason?, finalize: () -> Unit, install: () -> Unit) {
        download()
        verify()?.let { throw UpdateRejected.of(it) }
        finalize()
        install()
    }
}

/** UPD-004: "install unknown apps" is not granted to this app. */
internal class InstallPermissionException : IOException()

/** A downloaded update that must not be installed, and why (shown to the customer, never retried automatically). */
class UpdateRejected(val kind: Kind, val reason: ApkVerifier.Reason? = null, val requiredBytes: Long = 0) : IOException(kind.name) {
    enum class Kind {
        /** Incomplete or corrupted: downloading again may help. */
        DAMAGED,
        /** Not this app's update (package, brand, signer or announced version): downloading again will not help. */
        NOT_THIS_APP,
        /** Not newer than the installed version. */
        NOT_NEWER,
        /** Not from GitHub's release hosts over HTTPS. */
        UNTRUSTED_SOURCE,
        NOT_ENOUGH_SPACE,
    }

    companion object {
        fun of(reason: ApkVerifier.Reason): UpdateRejected = UpdateRejected(
            when (reason) {
                ApkVerifier.Reason.INCOMPLETE, ApkVerifier.Reason.CHECKSUM_MISMATCH, ApkVerifier.Reason.UNREADABLE -> Kind.DAMAGED
                ApkVerifier.Reason.NOT_NEWER -> Kind.NOT_NEWER
                ApkVerifier.Reason.WRONG_PACKAGE, ApkVerifier.Reason.VERSION_MISMATCH,
                ApkVerifier.Reason.SIGNER_UNKNOWN, ApkVerifier.Reason.WRONG_SIGNER -> Kind.NOT_THIS_APP
            },
            reason,
        )
    }
}
