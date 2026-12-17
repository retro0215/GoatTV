package tv.own.owntv.core.update

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File

/**
 * UPD-001: reads [ApkVerifier.PackageFacts] with the platform's own package APIs — for a downloaded APK through
 * `getPackageArchiveInfo` (Android's archive parser and signature verifier), and for this installed app through
 * `getPackageInfo`. Signing identity:
 *  - Android 9+ (API 28): `GET_SIGNING_CERTIFICATES` → `SigningInfo`: the current signer set, plus the v3 rotation
 *    history when the APK was signed with a rotated key.
 *  - Android 7–8.1 (API 24–27, the oldest supported): `GET_SIGNATURES` (deprecated, but the only API there).
 *    Its known weakness — only the first signer was checked by some old platform versions — concerns
 *    multi-signer APKs; OwnTV's releases have one signer, and Android's installer re-verifies on install anyway.
 */
class PackageFactsReader(private val context: Context) {

    fun archive(apk: File): ApkVerifier.PackageFacts? {
        val pm = context.packageManager
        val info = runCatching { archiveInfo(pm, apk.absolutePath) }.getOrNull() ?: return null
        return facts(info)
    }

    fun installed(): ApkVerifier.PackageFacts {
        val pm = context.packageManager
        val info = installedInfo(pm, context.packageName)
        return facts(info) ?: ApkVerifier.PackageFacts(context.packageName, Long.MAX_VALUE, null, null)
    }

    private fun facts(info: PackageInfo): ApkVerifier.PackageFacts? {
        val name = info.packageName ?: return null
        @Suppress("DEPRECATION")
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        return ApkVerifier.PackageFacts(name, code, info.versionName, signers(info))
    }

    private fun signers(info: PackageInfo): ApkVerifier.Signers? {
        if (Build.VERSION.SDK_INT >= 28) {
            val s = info.signingInfo ?: return null
            return if (s.hasMultipleSigners()) {
                ApkVerifier.Signers(s.apkContentsSigners.orEmpty().map { ApkVerifier.fingerprint(it.toByteArray()) }.toSet())
            } else {
                val history = s.signingCertificateHistory.orEmpty().map { ApkVerifier.fingerprint(it.toByteArray()) }
                val current = history.lastOrNull() ?: return null
                ApkVerifier.Signers(setOf(current), if (history.size > 1) history else emptyList())
            }
        }
        @Suppress("DEPRECATION")
        val sigs = info.signatures ?: return null
        return ApkVerifier.Signers(sigs.map { ApkVerifier.fingerprint(it.toByteArray()) }.toSet())
    }

    @SuppressLint("PackageManagerGetSignatures") // API 24–27 has no other API; see the class comment.
    @Suppress("DEPRECATION")
    private fun archiveInfo(pm: PackageManager, path: String): PackageInfo? = when {
        Build.VERSION.SDK_INT >= 33 -> pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        Build.VERSION.SDK_INT >= 30 -> pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES)
        // UPD-003: on Android 9–10 getPackageArchiveInfo collects (and verifies, skipVerify=false) an archive's
        // certificates only when GET_SIGNATURES is set; GET_SIGNING_CERTIFICATES alone leaves signingInfo null and
        // every update was refused as SIGNER_UNKNOWN. Android 11 also accepts GET_SIGNING_CERTIFICATES there.
        // With both flags signingInfo is filled from the same verified certificates; signers() still reads only it.
        Build.VERSION.SDK_INT >= 28 -> pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES)
        else -> pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNATURES)
    }

    @SuppressLint("PackageManagerGetSignatures")
    @Suppress("DEPRECATION")
    private fun installedInfo(pm: PackageManager, name: String): PackageInfo = when {
        Build.VERSION.SDK_INT >= 33 -> pm.getPackageInfo(name, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        Build.VERSION.SDK_INT >= 28 -> pm.getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES)
        else -> pm.getPackageInfo(name, PackageManager.GET_SIGNATURES)
    }
}
