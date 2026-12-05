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
}
