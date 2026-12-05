package tv.own.owntv.core.update

import kotlinx.coroutines.CancellationException
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.update.ApkVerifier.Reason
import java.io.File
import java.security.MessageDigest

/**
 * UPD-001 on the JVM: every refusal rule, the download's completeness / integrity / transport checks over a
 * synthetic HTTP layer, the release metadata, and the install gate. The package facts here are synthetic; that
 * Android's archive parser returns them for real APKs (and its installer's own checks) needs a device.
 */
class UpdateVerificationTest {

    @get:Rule val tmp = TemporaryFolder()

    // ---- synthetic identities (no real certificates or keys) ----
    private val goatKey = ApkVerifier.fingerprint("synthetic GoatTV certificate".toByteArray())
    private val fivestarKey = ApkVerifier.fingerprint("synthetic 5Star certificate".toByteArray())
    private val rotatedKey = ApkVerifier.fingerprint("synthetic GoatTV rotated certificate".toByteArray())
    private val installed = ApkVerifier.PackageFacts("tv.own.owntv", 40602, "4.6.2", ApkVerifier.Signers(setOf(goatKey)))
    private val expected = ApkVerifier.Expected("4.6.3")
    private fun apk(
        pkg: String = "tv.own.owntv", code: Long = 40603, name: String? = "4.6.3",
        signers: ApkVerifier.Signers? = ApkVerifier.Signers(setOf(goatKey)),
    ) = ApkVerifier.PackageFacts(pkg, code, name, signers)

    // ---- package rules ----

    @Test fun `a genuine newer GoatTV update is accepted`() = assertNull(ApkVerifier.verifyPackage(apk(), installed, expected))

    @Test fun `unreadable, wrong package, other brand`() {
        assertEquals(Reason.UNREADABLE, ApkVerifier.verifyPackage(null, installed, expected))
        assertEquals(Reason.WRONG_PACKAGE, ApkVerifier.verifyPackage(apk(pkg = "tv.own.owntv.other"), installed, expected))
        // 5Star Ultra's release APK (its own applicationId and signer) can never update GoatTV…
        assertEquals(Reason.WRONG_PACKAGE, ApkVerifier.verifyPackage(apk(pkg = "tv.fivestar.ultra", signers = ApkVerifier.Signers(setOf(fivestarKey))), installed, expected))
        // …nor can an APK that claims GoatTV's package but carries another brand's signature.
        assertEquals(Reason.WRONG_SIGNER, ApkVerifier.verifyPackage(apk(signers = ApkVerifier.Signers(setOf(fivestarKey))), installed, expected))
    }

    @Test fun `same or older versions are refused - no reinstall, no downgrade`() {
        assertEquals(Reason.NOT_NEWER, ApkVerifier.verifyPackage(apk(code = 40602), installed, expected))
        assertEquals(Reason.NOT_NEWER, ApkVerifier.verifyPackage(apk(code = 40500, name = "4.5.0"), installed, ApkVerifier.Expected("4.5.0")))
    }

    @Test fun `the package must be the release it was announced as`() {
        assertEquals(Reason.VERSION_MISMATCH, ApkVerifier.verifyPackage(apk(name = "4.6.4"), installed, expected))
        assertEquals(Reason.VERSION_MISMATCH, ApkVerifier.verifyPackage(apk(name = null), installed, expected))
        assertNull(ApkVerifier.verifyPackage(apk(name = "4.6.3-diagnostic"), installed, expected))
    }

    @Test fun `unknown signatures are refused, never assumed`() {
        assertEquals(Reason.SIGNER_UNKNOWN, ApkVerifier.verifyPackage(apk(signers = null), installed, expected))
        assertEquals(Reason.SIGNER_UNKNOWN, ApkVerifier.verifyPackage(apk(signers = ApkVerifier.Signers(emptySet())), installed, expected))
        assertEquals(Reason.SIGNER_UNKNOWN, ApkVerifier.verifyPackage(apk(), installed.copy(signers = null), expected))
    }

    @Test fun `key rotation - forward with proof accepted, rollback to a retired key refused`() {
        val forward = ApkVerifier.Signers(setOf(rotatedKey), lineage = listOf(goatKey, rotatedKey))
        assertNull(ApkVerifier.verifyPackage(apk(signers = forward), installed, expected))
        val noProof = ApkVerifier.Signers(setOf(rotatedKey))
        assertEquals(Reason.WRONG_SIGNER, ApkVerifier.verifyPackage(apk(signers = noProof), installed, expected))
        val rotatedInstall = installed.copy(signers = ApkVerifier.Signers(setOf(rotatedKey), listOf(goatKey, rotatedKey)))
        assertEquals("an APK signed with the old key after rotation", Reason.WRONG_SIGNER, ApkVerifier.verifyPackage(apk(), rotatedInstall, expected))
        val forged = ApkVerifier.Signers(setOf(fivestarKey), lineage = listOf(fivestarKey))
        assertEquals(Reason.WRONG_SIGNER, ApkVerifier.verifyPackage(apk(signers = forged), installed, expected))
    }

    @Test fun `multi-signer sets must match exactly`() {
        val both = ApkVerifier.Signers(setOf(goatKey, rotatedKey))
        assertNull(ApkVerifier.verifyPackage(apk(signers = both), installed.copy(signers = both), expected))
        assertEquals(Reason.WRONG_SIGNER, ApkVerifier.verifyPackage(apk(signers = ApkVerifier.Signers(setOf(goatKey))), installed.copy(signers = both), expected))
    }

    // ---- download rules ----

    @Test fun `download completeness and checksum`() {
        val sha = "a".repeat(64)
        assertNull(ApkVerifier.verifyDownload(100, 100, ApkVerifier.Expected("4.6.3", 100, sha), sha))
        assertNull("no published checksum: completeness still checked, signature decides authenticity", ApkVerifier.verifyDownload(100, 100, ApkVerifier.Expected("4.6.3"), sha))
        assertEquals(Reason.INCOMPLETE, ApkVerifier.verifyDownload(60, 100, ApkVerifier.Expected("4.6.3"), sha))
        assertEquals(Reason.INCOMPLETE, ApkVerifier.verifyDownload(100, -1, ApkVerifier.Expected("4.6.3", 120), sha))
        assertEquals(Reason.INCOMPLETE, ApkVerifier.verifyDownload(0, 0, ApkVerifier.Expected("4.6.3"), sha))
        assertEquals(Reason.CHECKSUM_MISMATCH, ApkVerifier.verifyDownload(100, 100, ApkVerifier.Expected("4.6.3", 100, "b".repeat(64)), sha))
    }

    @Test fun `only HTTPS GitHub release hosts`() {
        assertTrue(UpdateUrlPolicy.isTrusted("https://github.com/example/releases/download/v4.6.3/GoatTV-v4.6.3.apk"))
        assertTrue(UpdateUrlPolicy.isTrusted("https://objects.githubusercontent.com/x"))
        assertTrue(UpdateUrlPolicy.isTrusted("https://release-assets.githubusercontent.com/x"))
        assertFalse(UpdateUrlPolicy.isTrusted("http://github.com/example/releases/download/v4.6.3/GoatTV.apk"))
        assertFalse(UpdateUrlPolicy.isTrusted("https://github.com.evil.invalid/x.apk"))
        assertFalse(UpdateUrlPolicy.isTrusted("https://evil.invalid/github.com/x.apk"))
        assertFalse(UpdateUrlPolicy.isTrusted("not a url"))
    }

    // ---- the downloader over a synthetic HTTP layer ----

    private val bytes = ByteArray(200_000) { (it % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val url = "https://github.com/example/releases/download/v4.6.3/GoatTV-v4.6.3.apk"
    private fun info(size: Long? = bytes.size.toLong(), digest: String? = sha, at: String = url) = UpdateManager.UpdateInfo("4.6.3", "", at, size, digest)

    /** Answers every request with [body]; [finalUrl] stands in for where redirects ended. [length] overrides Content-Length. */
    private fun client(body: ByteArray = bytes, code: Int = 200, length: Long = body.size.toLong(), finalUrl: String? = null) = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            val req = finalUrl?.let { Request.Builder().url(it).build() } ?: chain.request()
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("synthetic")
                .body(object : ResponseBody() {
                    override fun contentType() = "application/vnd.android.package-archive".toMediaType()
                    override fun contentLength() = length
                    override fun source(): BufferedSource = Buffer().write(body)
                })
                .build()
        }).build()

    private fun download(c: OkHttpClient, i: UpdateManager.UpdateInfo = info(), free: Long = Long.MAX_VALUE, active: () -> Boolean = { true }): File {
        val part = File(tmp.newFolder(), UpdateFileCleanup.APK + UpdateFileCleanup.PART_SUFFIX)
        UpdateDownloader(c, "GoatTV", { free }).download(i, part, active) {}
        return part
    }

    @Test fun `a complete, intact download is kept as the part file`() {
        val part = download(client())
        assertEquals(bytes.size.toLong(), part.length())
    }

    @Test fun `an interrupted download is refused as damaged`() {
        val e = assertThrows(UpdateRejected::class.java) { download(client(body = bytes.copyOf(120_000), length = bytes.size.toLong())) }
        assertEquals(UpdateRejected.Kind.DAMAGED, e.kind); assertEquals(Reason.INCOMPLETE, e.reason)
    }

    @Test fun `a corrupted download is refused by the published checksum`() {
        val corrupted = bytes.copyOf().also { it[1000] = (it[1000] + 1).toByte() }
        val e = assertThrows(UpdateRejected::class.java) { download(client(body = corrupted)) }
        assertEquals(Reason.CHECKSUM_MISMATCH, e.reason)
    }

    @Test fun `without a published checksum an intact download still passes to the package checks`() {
        assertEquals(bytes.size.toLong(), download(client(), info(digest = null)).length())
    }

    @Test fun `untrusted asset URLs and redirects off GitHub over to http are refused`() {
        assertEquals(UpdateRejected.Kind.UNTRUSTED_SOURCE, assertThrows(UpdateRejected::class.java) { download(client(), info(at = "http://github.com/x.apk")) }.kind)
        assertEquals(UpdateRejected.Kind.UNTRUSTED_SOURCE, assertThrows(UpdateRejected::class.java) { download(client(finalUrl = "https://mirror.invalid/x.apk")) }.kind)
        assertEquals(UpdateRejected.Kind.UNTRUSTED_SOURCE, assertThrows(UpdateRejected::class.java) { download(client(finalUrl = "http://objects.githubusercontent.com/x.apk")) }.kind)
        assertTrue("the shared client never follows a scheme-changing redirect", !UpdateManager.updateClient(OkHttpClient()).followSslRedirects)
    }

    @Test fun `low storage is refused before writing, HTTP errors and cancellation stop the download`() {
        val space = assertThrows(UpdateRejected::class.java) { download(client(), free = bytes.size.toLong()) }
        assertEquals(UpdateRejected.Kind.NOT_ENOUGH_SPACE, space.kind); assertEquals(bytes.size * 2L, space.requiredBytes)
        assertEquals(404, assertThrows(DownloadHttpException::class.java) { download(client(code = 404)) }.code)
        assertThrows(CancellationException::class.java) { download(client(), active = { false }) }
    }

    // ---- release metadata ----

    private fun release(assetUrl: String = url, size: Long? = 123, digest: String? = "sha256:" + "c".repeat(64)) = JSONArray().put(
        JSONObject().put("tag_name", "v4.6.3").put("draft", false).put("prerelease", false).put("body", "notes")
            .put("assets", JSONArray().put(JSONObject().put("name", "GoatTV-v4.6.3.apk").put("browser_download_url", assetUrl)
                .apply { size?.let { put("size", it) }; digest?.let { put("digest", it) } })),
    ).toString()

    @Test fun `release metadata - size and digest read, missing ones tolerated, untrusted URLs refused`() {
        val i = ReleaseSelection.select(release(), "v", false, "GoatTV", false)
        assertEquals(123L, i.sizeBytes); assertEquals("c".repeat(64), i.sha256)
        val bare = ReleaseSelection.select(release(size = null, digest = null), "v", false, "GoatTV", false)
        assertNull(bare.sizeBytes); assertNull(bare.sha256)
        assertNull("malformed digest ignored", ReleaseSelection.select(release(digest = "md5:abc"), "v", false, "GoatTV", false).sha256)
        assertThrows(InvalidReleaseResponseException::class.java) { ReleaseSelection.select(release(assetUrl = "http://github.com/x.apk"), "v", false, "GoatTV", false) }
        assertThrows(InvalidReleaseResponseException::class.java) { ReleaseSelection.select(release(assetUrl = "https://evil.invalid/GoatTV.apk"), "v", false, "GoatTV", false) }
    }

    // ---- the install gate ----

    @Test fun `the installer is never opened after a failed check - and is after a passing one`() {
        val steps = mutableListOf<String>()
        fun run(downloadFails: Boolean = false, refuse: Reason? = null) = runCatching {
            UpdateInstallGate.proceed(
                download = { steps += "download"; if (downloadFails) throw UpdateRejected.of(Reason.INCOMPLETE) },
                verify = { steps += "verify"; refuse },
                finalize = { steps += "finalize" },
                install = { steps += "install" },
            )
        }
        for (r in Reason.values()) {
            steps.clear()
            assertTrue(run(refuse = r).isFailure)
            assertFalse("installer opened after $r", "install" in steps)
            assertFalse("a refused file is never finalised as the update", "finalize" in steps)
        }
        steps.clear(); run(downloadFails = true); assertEquals(listOf("download"), steps)
        steps.clear(); assertTrue(run().isSuccess); assertEquals(listOf("download", "verify", "finalize", "install"), steps)
    }

    @Test fun `refusals map to customer messages, and the not-this-app ones are never re-downloaded in a loop`() {
        assertEquals(UpdateRejected.Kind.DAMAGED, UpdateRejected.of(Reason.CHECKSUM_MISMATCH).kind)
        assertEquals(UpdateRejected.Kind.NOT_THIS_APP, UpdateRejected.of(Reason.WRONG_SIGNER).kind)
        assertEquals(UpdateRejected.Kind.NOT_THIS_APP, UpdateRejected.of(Reason.WRONG_PACKAGE).kind)
        assertEquals(UpdateRejected.Kind.NOT_NEWER, UpdateRejected.of(Reason.NOT_NEWER).kind)
        val um = source("core/update/UpdateManager.kt")
        val retry = um.substringAfter("fun retry()").substringBefore("fun reset()")
        for (f in listOf("Failure.NotThisApp", "Failure.NotNewer", "Failure.UntrustedSource")) assertTrue(f, retry.contains("failed.failure !is $f"))
        val text = source("features/update/UpdateFailureText.kt")
        for (f in listOf("NotEnoughSpace", "DamagedDownload", "NotThisApp", "NotNewer", "UntrustedSource")) assertTrue(f, text.contains("Failure.$f"))
    }

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `wiring - every update goes through the gate with Android's own package and signature data`() {
        val dl = source("core/update/UpdateManager.kt").substringAfter("fun downloadAndInstall()").substringBefore("private val fileLock")
        assertTrue(dl.contains("UpdateInstallGate.proceed("))
        assertTrue(dl.contains("ApkVerifier.verifyPackage(facts.archive(part), facts.installed()"))
        assertTrue("install only inside the gate", dl.indexOf("installVerified(out") > dl.indexOf("UpdateInstallGate.proceed("))
        assertTrue("an old APK is never what gets installed", dl.indexOf("out.delete()") in 0 until dl.indexOf("UpdateInstallGate.proceed("))
        assertTrue(dl.substringAfter(".onFailure").contains("out.delete()"))
        val reader = source("core/update/PackageFactsReader.kt")
        assertTrue(reader.contains("GET_SIGNING_CERTIFICATES") && reader.contains("GET_SIGNATURES") && reader.contains("signingCertificateHistory"))
    }
}
