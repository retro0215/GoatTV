package tv.own.owntv.core.diagnostics

import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.diagnostics.StoredDiagnosticsSanitizer.Outcome

/** The 4.6.6 one-time pass over diagnostics older builds stored. Synthetic values only. */
class StoredDiagnosticsSanitizerTest {
    private val dir: File = Files.createTempDirectory("diag-sanitize").toFile()

    @After fun cleanUp() { dir.deleteRecursively() }

    private val alphabet = ('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('-', '_')
    private val token = Random(42).let { r -> String(CharArray(650) { alphabet[r.nextInt(alphabet.size)] }) }
    private val leakedUrl = "https://edge7.invalid/ab12/cd34/$token/1765860000-abcdefghij0123456789abcdefgh"
    private val leakPiece = token.substring(100, 140)

    @Test fun `a live diagnostics file written by an older build is re-redacted in place`() {
        val f = File(dir, "live_diagnostics.log")
        f.writeText("12-16 10:00:00.000 play() muted=false\n12-16 10:00:01.000 load_error status=403 uri=$leakedUrl\n")
        assertEquals(Outcome.REWRITTEN, StoredDiagnosticsSanitizer.sanitizeDirectory(dir))
        val text = f.readText()
        assertFalse(text.contains(leakPiece))
        assertTrue(text.contains("play() muted=false"))
        assertTrue(text.contains("load_error status=403 uri=https://edge7.invalid/ab12/cd34/${SensitiveText.MASK}/"))
        assertFalse("no temp file left", dir.listFiles()!!.any { it.name.endsWith(".tmp") })
        // Idempotent: a second pass finds nothing to change.
        assertEquals(Outcome.CLEAN, StoredDiagnosticsSanitizer.sanitizeDirectory(dir))
    }

    @Test fun `a huge file is deleted unread and a leftover temp file is removed`() {
        val huge = File(dir, "live_diagnostics.log")
        huge.writeText("x".repeat(4096))
        File(dir, "live_diagnostics.log.sanitize.tmp").writeText(leakedUrl)
        assertEquals(Outcome.DELETED, StoredDiagnosticsSanitizer.sanitizeDirectory(dir, maxBytes = 1024))
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun `a missing directory or file is not an error`() {
        assertEquals(Outcome.ABSENT, StoredDiagnosticsSanitizer.sanitizeDirectory(File(dir, "none")))
        assertEquals(Outcome.ABSENT, StoredDiagnosticsSanitizer.sanitizeErrorLog(File(dir, "playback_errors.json")))
        assertEquals(Outcome.ABSENT, StoredDiagnosticsSanitizer.sanitizeTextFile(File(dir, "report.txt")))
    }

    @Test fun `the playback error log is re-redacted field by field and keeps its entries`() {
        val f = File(dir, "playback_errors.json")
        val entry = JSONObject()
            .put("atMs", 1765860000000L).put("engine", "exo").put("live", true).put("reason", "HTTP_403")
            .put("spec", "").put("raw", "InvalidResponseCodeException: Response code: 403 $leakedUrl")
            .put("model", "synthetic box").put("kind", "ERROR")
        // Android's org.json escapes '/' as '\/' (the JVM's does not): write the device's form.
        f.writeText(JSONArray().put(entry).toString().replace("/", "\\/"))
        assertTrue(f.readText().contains("\\/"))
        assertEquals(Outcome.REWRITTEN, StoredDiagnosticsSanitizer.sanitizeErrorLog(f))
        val text = f.readText()
        assertFalse(text.contains(leakPiece))
        val out = JSONArray(text).getJSONObject(0)
        assertEquals(1765860000000L, out.getLong("atMs"))
        assertEquals("HTTP_403", out.getString("reason"))
        assertTrue(out.getBoolean("live"))
        assertTrue(out.getString("raw").startsWith("InvalidResponseCodeException: Response code: 403 https://edge7.invalid/"))
    }

    @Test fun `a corrupt or truncated error log is deleted`() {
        val f = File(dir, "playback_errors.json")
        f.writeText("[{\"raw\":\"$leakedUrl\", \"atMs\": 12")
        assertEquals(Outcome.DELETED, StoredDiagnosticsSanitizer.sanitizeErrorLog(f))
        assertFalse(f.exists())
        f.writeBytes(ByteArray(2048) { (it % 251).toByte() })
        assertEquals(Outcome.DELETED, StoredDiagnosticsSanitizer.sanitizeErrorLog(f))
        assertFalse(f.exists())
    }

    @Test fun `an exported report is re-redacted`() {
        val f = File(dir, "owntv-playback-report.txt")
        f.writeText("OwnTV playback report\n  raw   : $leakedUrl\n--- live diagnostics (most recent) ---\n")
        assertEquals(Outcome.REWRITTEN, StoredDiagnosticsSanitizer.sanitizeTextFile(f))
        assertFalse(f.readText().contains(leakPiece))
        assertTrue(f.readText().startsWith("OwnTV playback report\n"))
    }
}
