package tv.own.owntv.features.askai.auth

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.features.askai.AskAiEngineException
import tv.own.owntv.features.askai.AskAiProblem
import tv.own.owntv.features.askai.SubscriptionStatus
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** A software P-256 key standing in for the Keystore (JVM tests have no Android Keystore). */
private class SoftwareKey(override val chain: List<ByteArray> = emptyList()) : AskAiSessionKey {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    override val publicKeySpki: ByteArray = pair.public.encoded
    override fun sign(data: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(data); sign() }
}

private fun verify(spki: ByteArray, data: ByteArray, sigB64: String): Boolean {
    val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
    return Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(data); verify(Base64.getUrlDecoder().decode(sigB64)) }
}

private fun sha256Hex(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

/**
 * A minimal stand-in for the Ask AI service: issues challenges, checks the session proof and every request signature
 * exactly as `src/core/tokens.ts` does, and can be told to refuse.
 */
private class FakeService(private val now: () -> Long) : AskAiTransport {
    val calls = mutableListOf<String>()
    var sessionBodies = mutableListOf<JSONObject>()
    var sessionRefusals = ArrayDeque<Pair<Int, String>>()
    var requestRefusals = ArrayDeque<Int>()
    private var spki: ByteArray? = null
    private var sessionCount = 0
    private var issued = 0
    private val challenges = mutableSetOf<String>()
    private val nonces = mutableSetOf<String>()

    override suspend fun send(method: String, pathWithQuery: String, body: ByteArray?, headers: Map<String, String>): AskAiHttpResponse {
        calls += "$method $pathWithQuery"
        return when (pathWithQuery) {
            AskAiAuthClient.PATH_CHALLENGE -> {
                val c = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (issued * 31 + it).toByte() }.also { issued++ })
                    .also { challenges += it }
                AskAiHttpResponse(200, JSONObject().put("challenge", c).put("expiresAt", "2026-12-18T15:05:00Z").toString())
            }
            AskAiAuthClient.PATH_SESSION -> {
                val o = JSONObject(String(body!!))
                sessionBodies += o
                sessionRefusals.removeFirstOrNull()?.let { (s, code) -> return err(s, code) }
                if (!challenges.remove(o.getString("challenge"))) return err(409, "CHALLENGE_INVALID")
                val key = if (o.getJSONArray("keyChain").length() == 0) Base64.getUrlDecoder().decode(o.getString("publicKey")) else error("chain")
                if (!verify(key, AskAiSigning.sessionProofInput(body), headers.getValue("x-askai-proof"))) return err(401, "UNAUTHENTICATED")
                spki = key
                sessionCount++
                AskAiHttpResponse(
                    200,
                    JSONObject().put("token", "v2.token$sessionCount.sig").put("sessionId", "sid-$sessionCount").put("tier", "limited")
                        .put("expiresAt", java.time.Instant.ofEpochMilli(now() + 86_400_000L).toString()).toString(),
                )
            }
            else -> {
                requestRefusals.removeFirstOrNull()?.let { return err(it, "UNAUTHENTICATED") }
                val auth = headers.getValue("authorization")
                assertTrue(auth.startsWith("AskAI v2.token$sessionCount."))
                val nonce = headers.getValue("x-askai-nonce")
                assertTrue("nonce reused", nonces.add(nonce))
                val input = AskAiSigning.requestInput(method, pathWithQuery, headers.getValue("x-askai-time").toLong(), nonce, body ?: ByteArray(0), "sid-$sessionCount")
                if (!verify(spki!!, input, headers.getValue("x-askai-signature"))) return err(401, "UNAUTHENTICATED")
                AskAiHttpResponse(200, """{"ok":true}""")
            }
        }
    }

    private fun err(status: Int, code: String) = AskAiHttpResponse(status, """{"error":{"code":"$code","retryAfterSec":30}}""")
}

class AskAiAuthTest {
    private var now = 1_766_070_000_000L
    private val claim = SubscriptionClaim(
        SubscriptionClaim.Kind.XTREAM, SubscriptionClaim.State.ACTIVE, 1_780_000_000_000L, now, 5, "a".repeat(64), "b".repeat(64),
    )

    private fun client(service: FakeService, claimOf: () -> SubscriptionClaim? = { claim }) = AskAiAuthClient(
        transport = service,
        keys = { SoftwareKey() },
        identity = { AskAiIdentity("goat", "tv.own.owntv", "install-0123456789abcdef") },
        claim = { claimOf() },
        now = { now },
    )

    @Test
    fun opensASessionAutomaticallyAndSignsEveryRequest() = runTest {
        val service = FakeService { now }
        val c = client(service)
        assertEquals(200, c.send("POST", "/v1/interpret", """{"requestId":"r","text":"q"}""".toByteArray()).status)
        assertEquals(200, c.send("GET", "/v1/grant", null).status)
        assertEquals(listOf("POST /v1/session/challenge", "POST /v1/session", "POST /v1/interpret", "GET /v1/grant"), service.calls)
        val body = service.sessionBodies.single()
        assertEquals("goat", body.getString("brand"))
        assertEquals("tv.own.owntv", body.getString("packageName"))
        assertEquals("xtream", body.getJSONObject("subscription").getString("kind"))
        assertEquals("limited", c.tier)
    }

    @Test
    fun aPlaylistChangeDropsTheSessionSoTheNextRequestOpensOneForTheNewSubscription() = runTest {
        val service = FakeService { now }
        var current = claim
        val c = client(service) { current }
        c.send("GET", "/v1/grant", null)
        assertEquals(current, c.freshClaim())
        c.send("GET", "/v1/grant", null)
        assertEquals("same playlist: the same session", 1, service.sessionBodies.size)
        current = claim.copy(subscriberRef = "c".repeat(64))
        assertEquals(current, c.freshClaim())
        assertEquals(200, c.send("POST", "/v1/support/contact", "{}".toByteArray()).status)
        assertEquals(2, service.sessionBodies.size)
        assertEquals("c".repeat(64), service.sessionBodies.last().getJSONObject("subscription").getString("subscriberRef"))
    }

    @Test
    fun anEndedSessionIsReopenedOnceThenReported() = runTest {
        val service = FakeService { now }
        val c = client(service)
        c.send("GET", "/v1/grant", null)
        service.requestRefusals += 401
        assertEquals(200, c.send("GET", "/v1/grant", null).status)
        assertEquals(2, service.sessionBodies.size)
        service.requestRefusals += 401
        service.requestRefusals += 401
        assertEquals("a second refusal is returned, not looped", 401, c.send("GET", "/v1/grant", null).status)
        assertEquals(3, service.sessionBodies.size)
    }

    @Test
    fun anExpiringSessionIsRenewedBeforeUse() = runTest {
        val service = FakeService { now }
        val c = client(service)
        c.send("GET", "/v1/grant", null)
        now += 86_400_000L - 60_000L
        c.send("GET", "/v1/grant", null)
        assertEquals(2, service.sessionBodies.size)
    }

    @Test
    fun aStaleReportOrChallengeIsRetriedOnceWithAFreshOne() = runTest {
        val service = FakeService { now }
        service.sessionRefusals += 409 to "CLAIM_STALE"
        val c = client(service)
        assertEquals(200, c.send("GET", "/v1/grant", null).status)
        assertEquals(2, service.sessionBodies.size)
        assertNotEquals(service.sessionBodies[0].getString("challenge"), service.sessionBodies[1].getString("challenge"))
    }

    @Test
    fun refusalsMapToWhatTheScreenShows() = runTest {
        val cases = mapOf(
            "SUBSCRIPTION_INACTIVE" to AskAiProblem.SUBSCRIPTION_INACTIVE,
            "APP_NOT_GENUINE" to AskAiProblem.SERVICE_UNAVAILABLE,
            "INSTALL_LIMIT" to AskAiProblem.SERVICE_UNAVAILABLE,
            "DISABLED" to AskAiProblem.SERVICE_UNAVAILABLE,
        )
        for ((code, problem) in cases) {
            val service = FakeService { now }
            service.sessionRefusals += 403 to code
            try {
                client(service).send("GET", "/v1/grant", null)
                fail(code)
            } catch (e: AskAiEngineException) {
                assertEquals(code, problem, e.problem)
                assertFalse(e.retryable)
            }
        }
        assertEquals(AskAiProblem.DAILY_LIMIT, AskAiAuthClient.problemFor("QUOTA_EXCEEDED", 429).problem)
        assertEquals(AskAiProblem.BUSY, AskAiAuthClient.problemFor("BUDGET_EXHAUSTED", 429).problem)
        assertTrue(AskAiAuthClient.problemFor("MODEL_TIMEOUT", 504).retryable)
    }

    @Test
    fun noPlaylistMeansNoSessionIsEvenRequested() = runTest {
        val service = FakeService { now }
        try {
            client(service) { null }.send("GET", "/v1/grant", null)
            fail()
        } catch (e: AskAiEngineException) {
            assertEquals(AskAiProblem.NO_PLAYLIST, e.problem)
        }
        assertTrue(service.calls.isEmpty())
    }

    @Test
    fun signingInputsMatchTheServiceByteForByte() {
        val body = """{"a":1}""".toByteArray()
        val input = String(AskAiSigning.requestInput("post", "/v1/rank?x=1", 1_766_070_000L, "nonce-abcdefghijkl", body, "sid"))
        assertEquals("ASKAI-REQ-V1\nPOST\n/v1/rank?x=1\n1766070000\nnonce-abcdefghijkl\n${sha256Hex(body)}\nsid", input)
        assertEquals("ASKAI-SESSION-V1\n${sha256Hex(body)}", String(AskAiSigning.sessionProofInput(body)))
        val nonces = (1..50).map { AskAiSigning.newNonce() }.toSet()
        assertEquals(50, nonces.size)
        assertTrue(nonces.all { it.length == 24 && it.matches(Regex("[A-Za-z0-9_-]+")) })
    }
}

class AskAiClaimsTest {
    private val now = 1_766_070_000_000L
    private val xtream = SourceEntity(name = "Main", type = SourceType.XTREAM, url = "http://Line.Example.net:8080", username = "customer1", password = "hunter2")

    @Test
    fun noHostUsernamePasswordOrUrlLeavesTheDevice() {
        val c = AskAiClaims.from("goat", xtream, SubscriptionStatus.Verified("Main", 1_780_000_000_000L, 5, now), now)!!
        val json = c.toJson().toString()
        for (secret in listOf("example", "Example", "customer1", "hunter2", "8080", "http")) assertFalse(secret, json.contains(secret))
        assertEquals(SubscriptionClaim.State.ACTIVE, c.state)
        assertEquals(5, c.maxConnections)
        assertEquals(AskAiClaims.sha256Hex("line.example.net"), c.providerRef)
        assertTrue(c.subscriberRef.matches(Regex("[0-9a-f]{64}")))
        val other = AskAiClaims.from("supreme", xtream, SubscriptionStatus.Verified("Main", null, 5, now), now)!!
        assertNotEquals("the account digest differs per brand", c.subscriberRef, other.subscriberRef)
        assertEquals(JSONObject.NULL, other.toJson().get("expiresAt"))
    }

    @Test
    fun statesFollowWhatTheReaderCouldConfirm() {
        assertEquals(SubscriptionClaim.State.EXPIRED, AskAiClaims.from("goat", xtream, SubscriptionStatus.Expired("Main", now - 1), now)!!.state)
        val offline = AskAiClaims.from("goat", xtream, SubscriptionStatus.NotRefreshed("Main", now + 86_400_000, now - 3_600_000, SubscriptionStatus.NotRefreshed.Reason.OFFLINE), now)!!
        assertEquals(SubscriptionClaim.State.UNKNOWN, offline.state)
        assertEquals(now, offline.checkedAtMs)
        val lapsed = AskAiClaims.from("goat", xtream, SubscriptionStatus.NotRefreshed("Main", now - 1, now - 3_600_000, SubscriptionStatus.NotRefreshed.Reason.UNREACHABLE), now)!!
        assertEquals(SubscriptionClaim.State.EXPIRED, lapsed.state)
        val m3u = xtream.copy(type = SourceType.M3U, url = "http://list.example.net/get.php?username=a&password=b", username = null, password = null)
        val m = AskAiClaims.from("goat", m3u, SubscriptionStatus.NoAccountInfo("Main"), now)!!
        assertEquals(SubscriptionClaim.Kind.M3U, m.kind)
        assertFalse(m.toJson().toString().contains("password"))
        assertNull(AskAiClaims.from("goat", null, SubscriptionStatus.NoPlaylist, now))
        assertNull(AskAiClaims.from("goat", xtream.copy(username = " "), SubscriptionStatus.NoAccountInfo("Main"), now))
    }
}
