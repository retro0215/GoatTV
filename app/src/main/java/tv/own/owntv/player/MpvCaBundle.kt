package tv.own.owntv.player

import android.content.Context
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * The certificate authorities mpv verifies HTTPS servers against (`tls-ca-file`).
 *
 * mpv 0.42 (libmpv 1.1.0) verifies peer certificates by default, and its TLS stack (FFmpeg + Mbed TLS)
 * cannot read Android's trust store, so the app hands it a PEM file with the same trust the Java side
 * uses: the platform's system CAs (no user-installed CAs, which targetSdk >= 24 does not trust by
 * default either) plus the Let's Encrypt roots in `res/raw/isrg_extra_roots.pem` ([tv.own.owntv.core.network.ExtraTrustAnchors]).
 *
 * FFmpeg fails every TLS open if Mbed TLS cannot parse even one certificate in the file
 * (`mbedtls_x509_crt_parse_file` reports partial failures as an error), so [MpvCaFilter] keeps only
 * certificates Mbed TLS 3.6 parses. Leaving a root out can only make mpv trust less, never more.
 *
 * Built once per process, off the main thread when [prewarm] runs first.
 */
internal class MpvCaBundle(private val context: Context) {
    @Volatile private var built = false
    @Volatile private var path: String? = null

    /** Absolute path of the bundle, building it on first use; null only if nothing could be written. */
    fun path(): String? {
        if (built) return path
        synchronized(this) {
            if (!built) {
                path = build()
                built = true
            }
            return path
        }
    }

    fun prewarm() {
        path()
    }

    private fun build(): String? = try {
        val system = systemCertificates()
        val bundled = bundledRoots()
        val picked = MpvCaFilter.select(system + bundled)
        val dir = File(context.noBackupFilesDir, "mpv").apply { mkdirs() }
        val target = File(dir, FILE_NAME)
        val tmp = File(dir, "$FILE_NAME.tmp")
        tmp.writeText(MpvCaFilter.toPem(picked.accepted))
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "rename failed" }
        }
        SafeLog.i(
            TAG,
            "tls ca bundle: ${picked.accepted.size} certificates (system ${system.size}, bundled ${bundled.size}, " +
                "duplicates ${picked.duplicates}, skipped ${picked.skipped.size} ${picked.skipped})",
        )
        target.absolutePath
    } catch (e: Exception) {
        // mpv keeps verification on regardless: without a bundle HTTPS on mpv fails closed, it is never trusted blindly.
        SafeLog.e(TAG, "tls ca bundle could not be built: ${e.javaClass.simpleName}")
        null
    }

    private fun systemCertificates(): List<X509Certificate> {
        val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        return store.aliases().toList()
            .filter { it.startsWith("system:") }
            .mapNotNull { store.getCertificate(it) as? X509Certificate }
    }

    private fun bundledRoots(): List<X509Certificate> =
        context.resources.openRawResource(tv.own.owntv.R.raw.isrg_extra_roots).use { input ->
            CertificateFactory.getInstance("X.509").generateCertificates(input).map { it as X509Certificate }
        }

    private companion object {
        const val TAG = "OwnTVPlayer"
        const val FILE_NAME = "ca-bundle.pem"
    }
}

/** Which certificates go into mpv's CA file, and its PEM encoding. Pure, so it is unit-tested on the JVM. */
internal object MpvCaFilter {
    data class Selection(val accepted: List<X509Certificate>, val duplicates: Int, val skipped: List<String>)

    /** Signature algorithms Mbed TLS 3.6 (default config) parses: RSA PKCS#1 v1.5 (MD5, SHA-1/224/256/384/512),
     *  RSASSA-PSS, and ECDSA with SHA-1/224/256/384/512. */
    private val SIGNATURE_OIDS = setOf(
        "1.2.840.113549.1.1.4", "1.2.840.113549.1.1.5", "1.2.840.113549.1.1.14", "1.2.840.113549.1.1.11",
        "1.2.840.113549.1.1.12", "1.2.840.113549.1.1.13", "1.2.840.113549.1.1.10",
        "1.2.840.10045.4.1", "1.2.840.10045.4.3.1", "1.2.840.10045.4.3.2", "1.2.840.10045.4.3.3", "1.2.840.10045.4.3.4",
    )

    /** Extensions Mbed TLS 3.6 understands when marked critical. Anything else critical (name constraints,
     *  policy constraints, critical certificate policies) makes it reject the certificate. */
    private val CRITICAL_OK = setOf(
        "2.5.29.19", // basicConstraints
        "2.5.29.15", // keyUsage
        "2.5.29.37", // extKeyUsage
        "2.5.29.17", // subjectAltName
        "2.5.29.14", // subjectKeyIdentifier
        "2.5.29.35", // authorityKeyIdentifier
    )

    fun reasonToSkip(cert: X509Certificate): String? = when {
        cert.publicKey.algorithm !in setOf("RSA", "EC") -> "key:${cert.publicKey.algorithm}"
        cert.sigAlgOID !in SIGNATURE_OIDS -> "sig:${cert.sigAlgOID}"
        !CRITICAL_OK.containsAll(cert.criticalExtensionOIDs.orEmpty()) ->
            "critical:${(cert.criticalExtensionOIDs.orEmpty() - CRITICAL_OK).sorted().joinToString("+")}"
        else -> null
    }

    fun select(certs: List<X509Certificate>): Selection {
        val seen = HashSet<String>()
        val accepted = ArrayList<X509Certificate>()
        val skipped = ArrayList<String>()
        var duplicates = 0
        for (c in certs) {
            if (!seen.add(fingerprint(c))) { duplicates++; continue }
            val why = reasonToSkip(c)
            if (why == null) accepted += c else skipped += why
        }
        return Selection(accepted, duplicates, skipped)
    }

    fun toPem(certs: List<X509Certificate>): String = buildString {
        for (c in certs) {
            append("-----BEGIN CERTIFICATE-----\n")
            base64(c.encoded).chunked(64).forEach { append(it).append('\n') }
            append("-----END CERTIFICATE-----\n")
        }
    }

    private fun fingerprint(c: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(c.encoded).joinToString("") { "%02x".format(it) }

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** Standard Base64 with padding; java.util.Base64 needs API 26 and the app supports API 24. */
    internal fun base64(data: ByteArray): String = buildString((data.size + 2) / 3 * 4) {
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xff
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xff else 0
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xff else 0
            append(ALPHABET[b0 shr 2])
            append(ALPHABET[((b0 and 0x03) shl 4) or (b1 shr 4)])
            append(if (i + 1 < data.size) ALPHABET[((b1 and 0x0f) shl 2) or (b2 shr 6)] else '=')
            append(if (i + 2 < data.size) ALPHABET[b2 and 0x3f] else '=')
            i += 3
        }
    }
}
