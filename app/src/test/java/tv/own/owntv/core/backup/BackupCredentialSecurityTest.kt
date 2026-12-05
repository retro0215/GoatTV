package tv.own.owntv.core.backup

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.content.ProfileManagementGuard
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import java.io.File

/**
 * SEC-001: a backup made WITHOUT a passphrase used to carry working provider logins inside playlist and guide
 * links (`get.php?username=…&password=…`, `xmltv.php?…`). Those links are now left out of passwordless
 * backups; an encrypted backup still carries everything, sealed. Synthetic credentials only.
 */
class BackupCredentialSecurityTest {

    @get:Rule val folder = TemporaryFolder()

    // Synthetic values — distinctive so a leak anywhere in the output is unmistakable.
    private val user = "synthUser7731"
    private val pass = "synthPass9046"
    private val token = "synthTok55aa"
    private val host = "http://panel.example.invalid:8080"
    private val m3uUrl = "$host/get.php?username=$user&password=$pass&type=m3u_plus&output=ts"
    private val epgUrl = "$host/xmltv.php?username=$user&password=$pass"
    private val secrets = listOf(user, pass, token)

    private fun m3u(id: Long = 1, name: String = "Living room", url: String = m3uUrl) =
        SourceEntity(id = id, name = name, type = SourceType.M3U, url = url, epgUrl = epgUrl)

    private val xtream = SourceEntity(id = 2, name = "Xtream", type = SourceType.XTREAM, url = host, username = user, password = pass, epgUrl = epgUrl)

    private val profileDao = mockk<ProfileDao>(relaxed = true)
    private val sourceDao = mockk<SourceDao>(relaxed = true)
    private val guard = mockk<ProfileManagementGuard> { coEvery { mayRestore() } returns true }
    private val manager = BackupManager(
        profileDao, sourceDao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), mockk(relaxed = true), File("unused-backgrounds"), File("unused-subtitles"), guard,
    )

    // android.util.Base64 is a stub on the JVM; the real container code runs over java.util.Base64 here.
    @Before fun base64() {
        mockkStatic(android.util.Base64::class)
        every { android.util.Base64.encodeToString(any(), any()) } answers { java.util.Base64.getEncoder().encodeToString(firstArg()) }
        every { android.util.Base64.decode(any<String>(), any()) } answers { java.util.Base64.getDecoder().decode(firstArg<String>()) }
    }

    @After fun unmock() = unmockkStatic(android.util.Base64::class)

    private fun assertNoSecrets(text: String) = secrets.forEach { assertFalse("leaked ${it.take(5)}…", text.contains(it)) }

    // ---- What counts as a login-bearing link ----

    @Test fun `links with a login are recognised, plain hosts are not`() {
        assertTrue(BackupSecrets.carriesCredentials(m3uUrl))
        assertTrue(BackupSecrets.carriesCredentials(epgUrl))
        assertTrue(BackupSecrets.carriesCredentials("$host/live/$user/$pass/1234.ts"))
        assertTrue(BackupSecrets.carriesCredentials("http://$user:$pass@panel.example.invalid/list.m3u"))
        assertTrue(BackupSecrets.carriesCredentials("https://cdn.example.invalid/list.m3u?token=$token"))
        assertFalse(BackupSecrets.carriesCredentials(host))
        assertFalse(BackupSecrets.carriesCredentials("https://lists.example.invalid/free.m3u"))
        assertFalse(BackupSecrets.carriesCredentials(null))
        assertFalse(BackupSecrets.carriesCredentials(""))
    }

    @Test fun `the restore hint keeps the provider but never the login`() {
        val hint = BackupSecrets.urlHint(m3uUrl)!!
        assertNoSecrets(hint)
        assertTrue(hint.startsWith(host))
        assertEquals("stable for the same link", hint, BackupSecrets.urlHint(m3uUrl))
    }

    // ---- Passwordless backups ----

    @Test fun `a passwordless backup holds no login from an M3U playlist or its guide`() {
        val json = manager.sourceJson(m3u(), seal = null)
        assertNoSecrets(json.toString())
        assertEquals("", json.getString("url"))
        assertTrue(json.getBoolean(OmittedLinkKeys.URL_OMITTED))
        assertTrue(json.isNull("epgUrl"))
        assertTrue(json.getBoolean(OmittedLinkKeys.EPG_URL_OMITTED))
        assertTrue(json.isNull("password"))
    }

    @Test fun `a passwordless Xtream backup keeps the server and username but no password or guide login`() {
        val json = manager.sourceJson(xtream, seal = null)
        assertEquals(host, json.getString("url"))
        assertFalse(json.has(OmittedLinkKeys.URL_OMITTED))
        assertTrue(json.isNull("password"))
        assertTrue(json.isNull("epgUrl"))
        assertEquals(user, json.getString("username")) // identifies the account for re-entry; not a secret
        assertFalse(json.toString().contains(pass))
    }

    @Test fun `standalone guide feeds with a login stay out, others keep their error text masked`() {
        val raw = JSONArray()
            .put(JSONObject().put("id", -1).put("name", "Provider guide").put("url", epgUrl))
            .put(JSONObject().put("id", -2).put("name", "Free guide").put("url", "https://epg.example.invalid/guide.xml")
                .put("err", "HTTP 403 for $host/xmltv.php?username=$user&password=$pass"))
            .toString()
        val out = BackupSecrets.sanitizeEpgSources(raw)
        assertNoSecrets(out)
        val list = JSONArray(out)
        assertEquals(1, list.length())
        assertEquals("Free guide", list.getJSONObject(0).getString("name"))
    }

    @Test fun `link settings with a login stay out, everything else is kept`() {
        val s = JSONObject()
            .put("METADATA_SERVER_URL", "https://meta.example.invalid/api?key=$token")
            .put("OPEN_SUBTITLES_SERVER_URL", "https://subs.example.invalid")
            .put("THEME_MODE", "dark")
            .put("RECENT_SEARCHES", "news")
        val out = BackupSecrets.sanitizeSettings(s)
        assertNoSecrets(out.toString())
        assertFalse(out.has("METADATA_SERVER_URL"))
        assertEquals("https://subs.example.invalid", out.getString("OPEN_SUBTITLES_SERVER_URL"))
        assertEquals("dark", out.getString("THEME_MODE"))
        assertEquals("news", out.getString("RECENT_SEARCHES"))
    }

    // ---- Encrypted backups ----

    @Test fun `an encrypted backup keeps the links and seals the password`() {
        val sealer: (String) -> JSONObject = { JSONObject().put("ct", "sealed") }
        val json = manager.sourceJson(m3u(), seal = sealer)
        assertEquals(m3uUrl, json.getString("url")) // inside a fully encrypted container
        assertEquals(epgUrl, json.getString("epgUrl"))
        assertFalse(json.has(OmittedLinkKeys.URL_OMITTED))
        val withPassword = manager.sourceJson(xtream, seal = sealer)
        assertEquals("sealed", withPassword.getJSONObject("password").getString("ct"))
        assertFalse("the password field is never plaintext", withPassword.get("password").toString().contains(pass))
    }

    @Test fun `an encrypted container round-trips and shows no login in its bytes`() {
        val payload = BackupContainer.Payload(json = JSONObject().put("sources", JSONArray().put(JSONObject().put("url", m3uUrl))).toString(), wallpaper = null)
        val bytes = BackupContainer.pack(payload, "correct horse battery")
        assertNoSecrets(String(bytes, Charsets.ISO_8859_1))
        val file = folder.newFile("b.own").apply { writeBytes(bytes) }
        assertEquals(payload.json, BackupContainer.open(file, "correct horse battery").json)
    }

    @Test fun `a wrong or missing password opens nothing`() {
        val file = folder.newFile("b.own").apply { writeBytes(BackupContainer.pack(BackupContainer.Payload("{}", null), "right one")) }
        assertTrue(runCatching { BackupContainer.open(file, "wrong one") }.exceptionOrNull() is BackupManager.WrongPasswordException)
        assertTrue(runCatching { BackupContainer.open(file, null) }.exceptionOrNull() is BackupManager.WrongPasswordException)
    }

    @Test fun `a tampered or corrupted file opens nothing`() {
        val bytes = BackupContainer.pack(BackupContainer.Payload("{}", null), "right one")
        bytes[bytes.size - 3] = (bytes[bytes.size - 3].toInt() xor 0x5A).toByte() // flip ciphertext bits (GCM tag fails)
        val tampered = folder.newFile("t.own").apply { writeBytes(bytes) }
        assertTrue(runCatching { BackupContainer.open(tampered, "right one") }.isFailure)
        // Unknown bytes are handed on as legacy JSON and rejected when parsed, as restore does.
        val garbage = folder.newFile("g.own").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        assertTrue(runCatching { JSONObject(BackupContainer.open(garbage, null).json) }.isFailure)
    }

    @Test fun `a wrong password or a corrupted file restores nothing at all`() = runBlocking {
        val sealed = folder.newFile("s.own").apply { writeBytes(BackupContainer.pack(BackupContainer.Payload("{\"profiles\":[]}", null), "right one")) }
        assertTrue(manager.import(sealed, backupPassword = "wrong one").exceptionOrNull() is BackupManager.WrongPasswordException)
        val corrupted = folder.newFile("c.own").apply { writeBytes(ByteArray(10)) }
        assertTrue(manager.import(corrupted).isFailure)
        coVerify(exactly = 0) { profileDao.insert(any()) }
        coVerify(exactly = 0) { profileDao.update(any()) }
        coVerify(exactly = 0) { sourceDao.insert(any()) }
        coVerify(exactly = 0) { sourceDao.update(any()) }
    }

    // ---- Restore ----

    @Test fun `an omitted link merges onto the same playlist on this device and keeps its login`() {
        val fromBackup = manager.sourceFrom(manager.sourceJson(m3u(id = 9), seal = null), unseal = { null })!!
        assertEquals("", fromBackup.url)
        val hint = manager.sourceJson(m3u(id = 9), seal = null).optString(OmittedLinkKeys.URL_HINT)
        val device = m3u(id = 40)
        val other = m3u(id = 41, name = "Bedroom", url = "http://other.example.invalid/get.php?username=a&password=b")
        assertEquals(device, matchOmittedSourceForRestore(listOf(other, device), fromBackup, hint))
        assertEquals(m3uUrl, device.url) // the device row (and its login) is what stays
    }

    @Test fun `an omitted link never guesses between two accounts on the same provider`() {
        val fromBackup = m3u(id = 9, url = "")
        val hint = BackupSecrets.urlHint(m3uUrl)
        val a = m3u(id = 40, name = "Kids line", url = "$host/get.php?username=u1&password=p1&type=m3u_plus&output=ts")
        val b = m3u(id = 41, name = "Sports line", url = "$host/get.php?username=u2&password=p2&type=m3u_plus&output=ts")
        assertNull(matchOmittedSourceForRestore(listOf(a, b), fromBackup.copy(name = "Living room"), hint))
        assertEquals(b, matchOmittedSourceForRestore(listOf(a, b), fromBackup.copy(name = "Sports line"), hint))
        assertNull("a different type never matches", matchOmittedSourceForRestore(listOf(xtream), fromBackup, hint))
    }

    @Test fun `older backups that still carry the full link restore as before`() {
        val legacy = JSONObject().put("id", 3).put("name", "Old").put("type", "M3U").put("url", m3uUrl).put("epgUrl", epgUrl)
        val parsed = manager.sourceFrom(legacy, unseal = { null })!!
        assertEquals(m3uUrl, parsed.url)
        assertEquals(epgUrl, parsed.epgUrl)
        assertEquals(parsed.copy(id = 40), matchSourceForRestore(listOf(parsed.copy(id = 40)), parsed))
    }
}
