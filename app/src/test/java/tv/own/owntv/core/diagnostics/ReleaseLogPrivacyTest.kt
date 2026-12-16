package tv.own.owntv.core.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * SEC-004 (Phase 10A): no live pairing code, pairing session id, Supabase user id, room id, client id or
 * Firebase installation id reaches a log line (release builds keep Log calls), exception text from these
 * paths is redacted before it is logged, and the shared redactor masks such values wherever they appear.
 * Synthetic secrets only; the SEC-001 credential rules keep working.
 */
class ReleaseLogPrivacyTest {

    private val mask = SensitiveText.MASK

    // Synthetic values, shaped like the real ones.
    private val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0LXVzZXIifQ.c3ludGhldGljLXNpZ25hdHVyZQ"
    private val uuid = "11111111-2222-4333-8444-555555555555"

    @Test fun `tokens and keys are masked wherever they appear`() {
        assertFalse(SensitiveText.redact("realtime error token $jwt rejected").contains(jwt))
        assertEquals("apikey: $mask", SensitiveText.redact("apikey: $jwt"))
        assertEquals("X-OwnTV-Client: $mask", SensitiveText.redact("X-OwnTV-Client: $uuid"))
        assertEquals("Authorization: $mask", SensitiveText.redact("Authorization: Bearer $jwt"))
    }

    @Test fun `pairing and Supabase identifiers in key=value text are masked`() {
        val raw = "pairing_code=482913 qr_token=$uuid user_id=$uuid userId=$uuid session_id=$uuid " +
            "p_tv_session_id=$uuid installation_id=fid-123abc client_id=$uuid"
        val out = SensitiveText.redact(raw)
        assertFalse(out, out.contains(uuid))
        assertFalse(out.contains("482913"))
        assertFalse(out.contains("fid-123abc"))
        assertTrue(out.contains("pairing_code=$mask") && out.contains("userId=$mask") && out.contains("p_tv_session_id=$mask"))
    }

    @Test fun `exception messages are redacted, cause chain included`() {
        val e = IllegalStateException("subscribe failed", RuntimeException("GET /rest/v1/tv_pairing_sessions?session_id=$uuid apikey=$jwt"))
        val trace = SensitiveText.stackTrace(e)
        assertFalse(trace.contains(uuid))
        assertFalse(trace.contains(jwt))
        assertTrue("still says what failed", trace.contains("subscribe failed"))
    }

    @Test fun `useful diagnostics stay readable and SEC-001 credentials stay masked`() {
        assertEquals("PAIRING_RT session-created status=pending", SensitiveText.redact("PAIRING_RT session-created status=pending"))
        assertEquals("status=429 code=500 brand=goat", SensitiveText.redact("status=429 code=500 brand=goat"))
        assertEquals("http://example.invalid/live/$mask/$mask/1.ts", SensitiveText.redact("http://example.invalid/live/someuser/somepass/1.ts"))
        assertEquals("u?username=$mask&password=$mask", SensitiveText.redact("u?username=a&password=b"))
    }

    // ---- the log call sites (a grep check over the sources, as the audit asked) ----

    private val root = File("src")
    private fun read(path: String) = File(root, path).readText()

    private val pairingAndRooms = listOf(
        "main/java/tv/own/owntv/features/pairing/ConnectPhoneScreen.kt",
        "main/java/tv/own/owntv/rooms/SocialAuthRepository.kt",
        "main/java/tv/own/owntv/rooms/SupabaseRoomRepository.kt",
        "main/java/tv/own/owntv/rooms/TvPairingService.kt",
        "main/java/tv/own/owntv/rooms/RoomRealtimeSession.kt",
        "main/java/tv/own/owntv/core/channelcatalog/ChannelCatalogRepository.kt",
        "main/java/tv/own/owntv/core/promotions/HomePromotionRepository.kt",
    )
    private val pushFiles = listOf("goat", "allaccess", "fivestar", "supreme")
        .map { "$it/java/tv/own/owntv/core/notifications/PushNotifications.kt" }

    private val logCall = Regex("""(?:Log|SafeLog)\.[vdiwe]\((?:[^()]|\([^()]*\))*\)""")

    private fun logCalls(path: String) = logCall.findAll(read(path)).map { it.value }.toList()

    @Test fun `no log line carries a pairing code, session id, user id, room id, client id or installation id`() {
        val forbidden = listOf(
            "pairingCode}", "\$pairingCode", "qrToken}", // the live pairing secret
            "sessionId=", "eq.\$sessionId", "response.id", // the pairing session id
            "userId=", ".id}\"", "existing.id", "user.id", // the Supabase user id
            "\$roomId", "{roomId", // room ids
            "clientPrefix", "clientId", // the client (installation) id
            "task.result", // the Firebase installation id
            "accessToken", "anonKey", // tokens
        )
        val hits = (pairingAndRooms + pushFiles).flatMap { path ->
            logCalls(path).filter { call -> forbidden.any { call.contains(it) } }.map { "$path: $it" }
        }
        assertEquals(hits.joinToString("\n"), emptyList<String>(), hits)
    }

    @Test fun `exception text from these paths is logged only through the redactor`() {
        val raw = pairingAndRooms.flatMap { path ->
            logCalls(path).filter { it.startsWith("Log.") && (it.contains("e.message") || it.contains("\$msg") || it.contains("respBody")) }
                .map { "$path: $it" }
        }
        assertEquals(raw.joinToString("\n"), emptyList<String>(), raw)
        assertTrue(logCalls("main/java/tv/own/owntv/rooms/SupabaseRoomRepository.kt").count { it.startsWith("SafeLog.e(") } >= 12)
    }

    @Test fun `the pairing screen still logs whether a code exists, not the code`() {
        val line = logCalls("main/java/tv/own/owntv/features/pairing/ConnectPhoneScreen.kt").single { it.contains("QR_DEBUG") }
        assertTrue(line.contains("codePresent=\${state.info.pairingCode.isNotBlank()}"))
    }

    // ---- 4.6.6: every raw android.util.Log call in app code, all source sets ----

    private val appSourceRoots = listOf("main", "goat", "allaccess", "fivestar", "supreme", "standard", "debug", "tutorialTest")
        .map { File(root, "$it/java") }.filter { it.isDirectory }

    /** Raw calls that may stay: the redactor itself, the ring that redacts before logging, and the start-up line that
     *  reports the redactor is unavailable (SafeLog would withhold it). */
    private val rawLogAllowed = listOf(
        "tv/own/owntv/core/diagnostics/SensitiveText.kt" to "",
        "tv/own/owntv/player/LiveDiagnosticsLog.kt" to "Log.i(TAG, message)",
        "tv/own/owntv/OwnTVApp.kt" to "\"redaction rule \$it does not compile here",
    )

    private val rawLogStart = Regex("""(?<![A-Za-z0-9_.])(?:android\.util\.)?Log\.[vdiwe]\(""")
    private val plainLiteral = Regex("""^"(?:[^"\\$]|\\.)*"$""")

    /** The call text from [start] (just after the opening parenthesis) to its closing parenthesis. */
    private fun callArgs(src: String, start: Int): String {
        var depth = 1; var inString = false; var i = start
        while (i < src.length && depth > 0) {
            val c = src[i]
            if (c == '"' && src[i - 1] != '\\') inString = !inString
            else if (!inString) { if (c == '(') depth++ else if (c == ')') depth-- }
            i++
        }
        return src.substring(start, i - 1)
    }

    private fun topLevelArgs(args: String): List<String> {
        val out = ArrayList<String>(); val cur = StringBuilder(); var depth = 0; var inString = false
        for ((i, c) in args.withIndex()) {
            if (c == '"' && (i == 0 || args[i - 1] != '\\')) inString = !inString
            if (!inString) {
                if (c in "([{") depth++ else if (c in ")]}") depth--
                else if (c == ',' && depth == 0) { out += cur.toString().trim(); cur.clear(); continue }
            }
            cur.append(c)
        }
        out += cur.toString().trim()
        return out.filter { it.isNotEmpty() }
    }

    /** Raw Log calls that pass a throwable or a message that is not a plain literal (a URL, an exception
     *  message, a request, a data class's toString() could be in it). */
    internal fun unsafeRawLogCalls(file: File, rel: String): List<String> {
        val src = file.readText()
        return rawLogStart.findAll(src).mapNotNull { m ->
            val lineStart = src.lastIndexOf('\n', m.range.first) + 1
            val before = src.substring(lineStart, m.range.first).trim()
            if (before.startsWith("//") || before.startsWith("*")) return@mapNotNull null
            val args = topLevelArgs(callArgs(src, m.range.last + 1))
            val safe = args.size == 2 && plainLiteral.matches(args[1])
            val call = src.substring(m.range.first, minOf(src.length, m.range.last + 1 + callArgs(src, m.range.last + 1).length + 1))
            val allowed = rawLogAllowed.any { (path, marker) -> rel == path && call.contains(marker) }
            if (safe || allowed) null else "$rel:${src.substring(0, m.range.first).count { it == '\n' } + 1}: ${call.take(160)}"
        }.toList()
    }

    @Test fun `no raw Log call logs a URL, an exception or any text built at run time`() {
        assertTrue(appSourceRoots.isNotEmpty())
        val hits = appSourceRoots.flatMap { srcRoot ->
            srcRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }
                .flatMap { f -> unsafeRawLogCalls(f, f.relativeTo(srcRoot).invariantSeparatorsPath) }.toList()
        }
        assertEquals("use SafeLog (it redacts URLs, tokens and exception text):\n" + hits.joinToString("\n"), emptyList<String>(), hits)
    }

    @Test fun `the guard catches the shapes it exists for`() {
        val sample = File.createTempFile("guard", ".kt").apply {
            writeText(
                "fun f(url: String, e: Exception) {\n" +
                    "    Log.d(TAG, \"open \$url\")\n" +
                    "    android.util.Log.w(TAG, \"failed\", e)\n" +
                    "    Log.e(TAG, \"x=\${e.message}\")\n" +
                    "    Log.i(TAG, msg)\n" +
                    "    Log.w(TAG, e)\n" +
                    "    Log.i(TAG, \"plain literal, \\\$5 fine\")\n" +
                    "    SafeLog.w(TAG, \"failed \$url\", e)\n" +
                    "}\n",
            )
        }
        try {
            assertEquals(5, unsafeRawLogCalls(sample, "x.kt").size)
        } finally {
            sample.delete()
        }
    }

    @Test fun `the live load_error line goes through the redactor`() {
        val engine = read("main/java/tv/own/owntv/player/LivePreviewEngine.kt")
        assertTrue(engine.contains("LiveDiagnosticsLog.event(\n                loadErrorLine("))
        assertTrue(engine.contains("uri=\${HttpClient.redactUrl(uri)}"))
    }
}
