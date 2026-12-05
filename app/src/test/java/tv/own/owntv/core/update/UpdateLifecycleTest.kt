package tv.own.owntv.core.update

import android.content.pm.PackageInstaller
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * UPD-003 (release discovery across the shared four-brand feed), UPD-004 (the installer lifecycle, on a fake
 * PackageInstaller) and UPD-005 (the versionCode scheme). Synthetic releases, synthetic files; no network, no keys.
 */
class UpdateLifecycleTest {

    @get:Rule val tmp = TemporaryFolder()

    // ---------- UPD-003: discovery ----------

    private fun rel(tag: String, apk: String, draft: Boolean = false, pre: Boolean = false) = JSONObject()
        .put("tag_name", tag).put("draft", draft).put("prerelease", pre).put("body", "")
        .put("assets", JSONArray().put(JSONObject().put("name", apk).put("browser_download_url", "https://github.com/example/releases/download/$tag/$apk")))

    /** A newest-first feed: [others] releases of the other three brands, then GoatTV's [goat] releases. */
    private fun feed(others: Int, vararg goat: String): List<JSONObject> {
        val brands = listOf("5star-v" to "5Star-Ultra", "allaccess-v" to "AllAccess", "supreme-v" to "Supreme-TV")
        val list = (0 until others).map { i -> val (p, a) = brands[i % 3]; rel("${p}4.7.${i % 99}", "$a-v4.7.${i % 99}.apk") }
        return list + goat.map { rel("v$it", "GoatTV-v$it.apk") }
    }

    private fun pages(all: List<JSONObject>, perPage: Int = ReleaseDiscovery.PER_PAGE): (Int) -> String = { page ->
        JSONArray(all.drop((page - 1) * perPage).take(perPage)).toString()
    }

    private fun findBlocking(fetch: (Int) -> String, select: (String) -> UpdateManager.UpdateInfo?) =
        kotlinx.coroutines.runBlocking { ReleaseDiscovery.find({ fetch(it) }, select) }

    private fun goat(body: String) = ReleaseSelection.selectOrNull(body, "v", false, "GoatTV", false)

    @Test fun `GoatTV's release behind 45 newer releases of the other brands is found - in one request`() {
        val all = feed(45, "4.6.3", "4.6.2")
        // What the old single default page (30 releases) saw: none of GoatTV's releases.
        assertThrows(NoCompatibleApkException::class.java) { ReleaseSelection.select(JSONArray(all.take(30)).toString(), "v", false, "GoatTV", false) }
        var requests = 0
        val info = findBlocking({ requests++; pages(all)(it) }, ::goat)
        assertEquals("4.6.3", info.version)
        assertEquals(1, requests)
    }

    @Test fun `found on a later page, newest GoatTV release wins, other brands never match`() {
        val all = feed(250, "4.6.3", "4.6.2")
        var requests = 0
        assertEquals("4.6.3", findBlocking({ requests++; pages(all)(it) }, ::goat).version)
        assertEquals(3, requests)
        assertEquals("4.7.0", findBlocking(pages(all)) { ReleaseSelection.selectOrNull(it, "5star-v", false, "5Star-Ultra", false) }.version)
    }

    @Test fun `drafts and pre-releases are still skipped across pages`() {
        val all = feed(120) + rel("v4.7.0", "GoatTV-v4.7.0.apk", draft = true) + rel("v4.6.9", "GoatTV-v4.6.9.apk", pre = true) + rel("v4.6.3", "GoatTV-v4.6.3.apk")
        assertEquals("4.6.3", findBlocking(pages(all), ::goat).version)
    }

    @Test fun `the end of the feed without a match is a fact - a full bounded search is incomplete, never up to date`() {
        assertThrows(NoCompatibleApkException::class.java) { findBlocking(pages(feed(150)), ::goat) }
        var requests = 0
        assertThrows(DiscoveryIncompleteException::class.java) { findBlocking({ requests++; pages(feed(1_000))(it) }, ::goat) }
        assertEquals("bounded", ReleaseDiscovery.MAX_PAGES, requests)
    }

    @Test fun `a network error on a later page fails the whole check`() {
        val all = feed(150, "4.6.3")
        assertThrows(IOException::class.java) {
            findBlocking({ page -> if (page == 2) throw IOException("dropped") else pages(all)(page) }, ::goat)
        }
    }

    @Test fun `version scheme - tags outside X_Y_Z with Y and Z up to 99 are never offered (UPD-005)`() {
        val all = listOf(rel("v4.100.0", "GoatTV-v4.100.0.apk"), rel("v4.06.1", "GoatTV-v4.06.1.apk"), rel("v4.6.3", "GoatTV-v4.6.3.apk"))
        assertEquals("4.6.3", findBlocking(pages(all), ::goat).version)
        assertEquals(40603, VersionScheme.versionCode("4.6.3"))
        assertEquals(null, VersionScheme.versionCode("4.100.0"))
        assertFalse(VersionScheme.isValid("4.6.3-rc1"))
    }

    private fun answering(code: Int, vararg headers: Pair<String, String>, body: String = "[]") = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("synthetic")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .body(body.toResponseBody()).build()
    }).build()

    @Test fun `GitHub rate limits are named, not retried, and not mistaken for other errors`() {
        val limited = assertThrows(RateLimitedException::class.java) {
            ReleaseDiscovery.fetchPage(answering(403, "X-RateLimit-Remaining" to "0", "X-RateLimit-Reset" to "1900000000"), "owner/repo", "GoatTV", 1)
        }
        assertEquals(1_900_000_000L, limited.resetEpochSeconds)
        assertThrows(RateLimitedException::class.java) { ReleaseDiscovery.fetchPage(answering(429), "owner/repo", "GoatTV", 1) }
        assertEquals(403, assertThrows(CheckHttpException::class.java) { ReleaseDiscovery.fetchPage(answering(403), "owner/repo", "GoatTV", 1) }.code)
        assertFalse(UpdateManager.isTransient(RateLimitedException(null)))
        assertFalse(UpdateManager.isTransient(DiscoveryIncompleteException()))
        assertEquals("https://api.github.com/repos/owner/repo/releases?per_page=100&page=2", ReleaseDiscovery.pageUrl("owner/repo", 2))
    }

    // ---------- UPD-004: installer lifecycle ----------

    private class FakeBackend(var permission: Boolean = true, var createFails: Boolean = false) : UpdateInstaller.Backend {
        val sessions = linkedSetOf<Int>()
        val written = HashMap<Int, ByteArray>()
        val committed = mutableListOf<Int>()
        val abandoned = mutableListOf<Int>()
        var tamper: ((ByteArray) -> ByteArray)? = null
        private var next = 100
        override fun canInstall() = permission
        override fun ownSessions() = sessions.toList()
        override fun abandon(sessionId: Int) { sessions -= sessionId; abandoned += sessionId }
        override fun create(sizeBytes: Long): Int { if (createFails) throw SecurityException("no sessions here"); return (next++).also { sessions += it } }
        override fun write(sessionId: Int, input: InputStream, sizeBytes: Long) { written[sessionId] = input.readBytes() }
        override fun commit(sessionId: Int) { committed += sessionId }
    }

    private val apkBytes = ByteArray(50_000) { (it % 211).toByte() }
    private fun verifiedApk(): Pair<File, String> {
        val f = File(tmp.newFolder(), UpdateFileCleanup.APK).apply { writeBytes(apkBytes) }
        return f to MessageDigest.getInstance("SHA-256").digest(apkBytes).joinToString("") { "%02x".format(it) }
    }

    @Test fun `the exact verified bytes are staged and committed once`() {
        val b = FakeBackend(); val (apk, sha) = verifiedApk()
        val r = UpdateInstaller(b).install(apk, sha)
        assertTrue(r is UpdateInstaller.Result.Committed)
        val id = (r as UpdateInstaller.Result.Committed).sessionId
        assertTrue(apkBytes.contentEquals(b.written.getValue(id)))
        assertEquals(listOf(id), b.committed)
        assertTrue("a pending update stays on disk until it is installed", apk.exists())
    }

    @Test fun `a file changed after verification is never committed`() {
        val b = FakeBackend(); val (apk, sha) = verifiedApk()
        apk.writeBytes(apkBytes.copyOf().also { it[10] = 99 }) // replaced between verification and hand-off
        assertEquals(UpdateInstaller.Result.BytesChanged, UpdateInstaller(b).install(apk, sha))
        assertTrue(b.committed.isEmpty()); assertEquals(1, b.abandoned.size)
        assertEquals(UpdateInstaller.Result.BytesChanged, UpdateInstaller(FakeBackend()).install(verifiedApk().first, "0".repeat(64)))
    }

    @Test fun `no permission - nothing is staged`() {
        val b = FakeBackend(permission = false); val (apk, sha) = verifiedApk()
        assertEquals(UpdateInstaller.Result.PermissionNeeded, UpdateInstaller(b).install(apk, sha))
        assertTrue(b.sessions.isEmpty() && b.committed.isEmpty())
    }

    @Test fun `never two sessions - a repeat request and a killed process's leftovers are abandoned first`() {
        val b = FakeBackend(); val (apk, sha) = verifiedApk()
        b.sessions += 7 // left by a killed process
        val installer = UpdateInstaller(b)
        val first = (installer.install(apk, sha) as UpdateInstaller.Result.Committed).sessionId
        val second = (installer.install(apk, sha) as UpdateInstaller.Result.Committed).sessionId
        assertEquals(listOf(7, first), b.abandoned)
        assertEquals(setOf(second), b.sessions)
        b.sessions += 8
        assertEquals("start-up cleanup", 2, installer.abandonOwnSessions())
    }

    @Test fun `a failed write abandons its session, and no session support falls back with the same verified file`() {
        val failing = object : UpdateInstaller.Backend by FakeBackend() {
            val inner = FakeBackend()
            override fun create(sizeBytes: Long) = inner.create(sizeBytes)
            override fun abandon(sessionId: Int) = inner.abandon(sessionId)
            override fun ownSessions() = inner.ownSessions()
            override fun write(sessionId: Int, input: InputStream, sizeBytes: Long) = throw IOException("disk full")
        }
        val (apk, sha) = verifiedApk()
        assertThrows(IOException::class.java) { UpdateInstaller(failing).install(apk, sha) }
        assertTrue(failing.inner.sessions.isEmpty())
        assertEquals(UpdateInstaller.Result.UseFallback, UpdateInstaller(FakeBackend(createFails = true)).install(apk, sha))
    }

    @Test fun `installer results - confirmation is Android's, cancel is a choice, refusals are failures, success is the installer's`() {
        assertEquals(UpdateInstaller.Outcome.NEEDS_CONFIRMATION, UpdateInstaller.outcome(PackageInstaller.STATUS_PENDING_USER_ACTION))
        assertEquals(UpdateInstaller.Outcome.INSTALLED, UpdateInstaller.outcome(PackageInstaller.STATUS_SUCCESS))
        assertEquals(UpdateInstaller.Outcome.CANCELLED, UpdateInstaller.outcome(PackageInstaller.STATUS_FAILURE_ABORTED))
        for (s in listOf(PackageInstaller.STATUS_FAILURE, PackageInstaller.STATUS_FAILURE_BLOCKED, PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, PackageInstaller.STATUS_FAILURE_INVALID, PackageInstaller.STATUS_FAILURE_STORAGE)) {
            assertEquals(UpdateInstaller.Outcome.FAILED, UpdateInstaller.outcome(s))
        }
    }

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `wiring - check pages the feed, installs go through the verified session, results are reported`() {
        val um = source("core/update/UpdateManager.kt")
        val check = um.substringAfter("fun check()").substringBefore("fun downloadAndInstall()")
        assertTrue(check.contains("ReleaseDiscovery.find(") && check.contains("ReleaseSelection.selectOrNull("))
        assertFalse("the single default page is gone", um.contains("/releases\")"))
        val dl = um.substringAfter("fun downloadAndInstall()").substringBefore("private val fileLock")
        assertTrue(dl.contains("install = { installVerified(out, verifiedSha256, info) }"))
        assertTrue(dl.contains("verifiedSha256 = UpdateDownloader("))
        val iv = um.substringAfter("private fun installVerified(").substringBefore("private fun registerInstallReceiver")
        assertTrue(iv.indexOf("registerInstallReceiver()") < iv.indexOf("installer.install(apk, verifiedSha256)"))
        assertTrue(um.contains("UpdateInstaller.Outcome.FAILED ->") && um.contains("Failure.InstallRejected(message)"))
        assertTrue(source("OwnTVApp.kt").contains("abandonStaleInstallSessions()"))
    }

    @Test fun `UPD-005 - the build, the workflow's RC check and the app use one version rule`() {
        val gradle = (File("build.gradle.kts").takeIf { it.readText().contains("checkReleaseVersionScheme") } ?: File("app/build.gradle.kts")).readText()
        val workflow = listOf(File("../.github/workflows/android.yml"), File(".github/workflows/android.yml")).first(File::exists).readText()
        val rule = VersionScheme.PATTERN.pattern
        assertTrue(gradle.contains("Regex(\"\"\"$rule\"\"\")"))
        assertTrue(gradle.contains("checkReleaseVersionScheme(System.getenv(\"VERSION_NAME\"), System.getenv(\"VERSION_CODE\"))"))
        assertTrue("same pattern as the RC check", workflow.contains("^${rule.replace(".", "\\.").replace("\\\\.", "\\.")}$") || workflow.contains("=~ ^$rule$".replace(".", "\\.")))
    }
}
