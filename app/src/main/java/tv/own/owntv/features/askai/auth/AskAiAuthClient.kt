package tv.own.owntv.features.askai.auth

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.features.askai.AskAiEngineException
import tv.own.owntv.features.askai.AskAiProblem

/** One HTTP exchange with the Ask AI service; separated so tests run without a network. */
fun interface AskAiTransport {
    /** [body] null = no body (GET). Throws [java.io.IOException] when the service cannot be reached. */
    suspend fun send(method: String, pathWithQuery: String, body: ByteArray?, headers: Map<String, String>): AskAiHttpResponse
}

class AskAiHttpResponse(val status: Int, val body: String) {
    /** The contract's error code (`{ "error": { "code" } }`), or null. */
    val errorCode: String? get() = runCatching { JSONObject(body).getJSONObject("error").getString("code") }.getOrNull()
    val retryAfterSec: Long? get() = runCatching { JSONObject(body).getJSONObject("error").getLong("retryAfterSec") }.getOrNull()
}

/** What the app knows about itself when it opens a session. */
data class AskAiIdentity(val brand: String, val packageName: String, val installId: String)

/** A live session: the service token and the Keystore key it is bound to. Kept in memory only. */
class AskAiSessionState(
    val token: String, val sessionId: String, val tier: String, val expiresAtMs: Long, val key: AskAiSessionKey,
    /** The subscription the session was opened for (its pseudonymous digest): a playlist change means a new session. */
    val subscriberRef: String? = null,
)

/**
 * Automatic Ask AI authorization (service contract v2 §2). No account, no code, nothing for the customer to type:
 *
 * 1. a one-time challenge from the service;
 * 2. a new Keystore key attested with that challenge;
 * 3. `/v1/session` with the chain, the subscription report and a proof signed by the key → a 24 h session;
 * 4. every later request signed by the key ([send]).
 *
 * A session is opened only when Ask AI is actually used, kept in memory, and reopened automatically when it expires or
 * the service ends it (once per request; a second refusal is reported, never looped).
 */
class AskAiAuthClient(
    private val transport: AskAiTransport,
    private val keys: AskAiKeyFactory,
    private val identity: suspend () -> AskAiIdentity,
    /** The current subscription report, checked with the provider where possible; null = no playlist. */
    private val claim: suspend () -> SubscriptionClaim?,
    private val now: () -> Long = System::currentTimeMillis,
    /** Is there a playlist at all? Answered on the device only: without one the service is never contacted. */
    private val hasPlaylist: suspend () -> Boolean = { claim() != null },
) {
    private val mutex = Mutex()

    @Volatile
    private var session: AskAiSessionState? = null

    /** Counts [reset]: a session that was still being opened for the previous subscription is never kept. */
    private val generation = java.util.concurrent.atomic.AtomicInteger()

    /** The live session's tier ("verified" / "limited"), or null before the first use. */
    val tier: String? get() = session?.tier

    /**
     * Sends a signed request, opening (or reopening) the session as needed. Non-2xx answers other than an ended
     * session are returned to the caller, which maps the contract's error codes.
     */
    suspend fun send(method: String, pathWithQuery: String, body: ByteArray?): AskAiHttpResponse {
        var s = ensureSession(forceNew = false)
        var r = signed(s, method, pathWithQuery, body)
        if (r.status == 401) {
            s = ensureSession(forceNew = true, stale = s)
            r = signed(s, method, pathWithQuery, body)
        }
        return r
    }

    /** Forgets the session (for example after a sign-out or a playlist change). */
    fun reset() {
        generation.incrementAndGet()
        session = null
    }

    /**
     * RI stage 5: the subscription report checked again now (live with the provider where possible), sent with
     * questions that need ownership-specific support. If the customer has switched to another playlist since the
     * session opened, the session is dropped here, so the request opens a new session for the new subscription and
     * nothing of the previous subscription's support information can follow it.
     */
    suspend fun freshClaim(): SubscriptionClaim? {
        val c = claim()
        val s = session
        if (s != null && s.subscriberRef != null && c?.subscriberRef != s.subscriberRef) {
            mutex.withLock { if (session === s) session = null }
        }
        return c
    }

    private suspend fun signed(s: AskAiSessionState, method: String, path: String, body: ByteArray?): AskAiHttpResponse =
        transport.send(method, path, body, AskAiSigning.headers(s.token, s.sessionId, s.key, method, path, body ?: ByteArray(0), now()))

    private suspend fun ensureSession(forceNew: Boolean, stale: AskAiSessionState? = null): AskAiSessionState = mutex.withLock {
        val current = session
        val usable = current != null && current.expiresAtMs - now() > RENEW_MARGIN_MS
        // After a 401, another request may already have opened a new session: use it rather than open a third.
        if (usable && (!forceNew || current !== stale)) return@withLock current!!
        session = null
        val asked = generation.get()
        val opened = openWithRetry()
        session = opened
        // After the store, so that a reset at any moment is seen here or clears it itself.
        if (generation.get() != asked) {
            session = null
            throw AskAiEngineException(AskAiProblem.FAILED, retryable = true)
        }
        opened
    }

    /** A challenge/stale-report refusal is retried once with a fresh challenge and a fresh report. */
    private suspend fun openWithRetry(): AskAiSessionState {
        val first = open()
        if (first is Opened.Ok) return first.state
        val code = (first as Opened.Refused).code
        if (code == CHALLENGE_INVALID || code == CLAIM_STALE) {
            val second = open()
            if (second is Opened.Ok) return second.state
            throw problemFor((second as Opened.Refused).code, second.status)
        }
        throw problemFor(code, first.status)
    }

    private sealed interface Opened {
        class Ok(val state: AskAiSessionState) : Opened
        class Refused(val status: Int, val code: String?) : Opened
    }

    private suspend fun open(): Opened {
        if (!hasPlaylist()) throw AskAiEngineException(AskAiProblem.NO_PLAYLIST, retryable = false)
        val me = identity()
        // The challenge comes before the subscription check: while Ask AI is off for the brand the service refuses it, and nothing else happens
        // (no key is made, the customer's provider is not asked, no device or account detail is sent).
        val c = transport.send("POST", PATH_CHALLENGE, JSONObject().put("brand", me.brand).toString().toByteArray(), JSON)
        if (c.status != 200) return Opened.Refused(c.status, c.errorCode)
        val challengeB64 = JSONObject(c.body).getString("challenge")
        val challenge = java.util.Base64.getUrlDecoder().decode(challengeB64)
        val report = claim() ?: throw AskAiEngineException(AskAiProblem.NO_PLAYLIST, retryable = false)
        val key = keys.create(challenge)
        val body = JSONObject()
            .put("brand", me.brand)
            .put("packageName", me.packageName)
            .put("installId", me.installId)
            .put("challenge", challengeB64)
            .put("keyChain", JSONArray(key.chain.map(AskAiSigning::b64)))
            .put("publicKey", if (key.chain.isEmpty()) AskAiSigning.b64(key.publicKeySpki) else JSONObject.NULL)
            .put("subscription", report.toJson())
            .toString().toByteArray(Charsets.UTF_8)
        val proof = AskAiSigning.b64(key.sign(AskAiSigning.sessionProofInput(body)))
        val r = transport.send("POST", PATH_SESSION, body, JSON + (AskAiSigning.HEADER_PROOF to proof))
        if (r.status != 200) return Opened.Refused(r.status, r.errorCode)
        val o = JSONObject(r.body)
        return Opened.Ok(
            AskAiSessionState(
                token = o.getString("token"),
                sessionId = o.getString("sessionId"),
                tier = o.getString("tier"),
                expiresAtMs = java.time.Instant.parse(o.getString("expiresAt")).toEpochMilli(),
                key = key,
                subscriberRef = report.subscriberRef,
            ),
        )
    }

    companion object {
        const val PATH_CHALLENGE = "/v1/session/challenge"
        const val PATH_SESSION = "/v1/session"
        private val JSON = mapOf("content-type" to "application/json")
        private const val RENEW_MARGIN_MS = 5 * 60_000L
        private const val CHALLENGE_INVALID = "CHALLENGE_INVALID"
        private const val CLAIM_STALE = "CLAIM_STALE"

        /** Contract error codes → what the Ask AI screen shows. */
        fun problemFor(code: String?, status: Int): AskAiEngineException = when (code) {
            "QUOTA_EXCEEDED" -> AskAiEngineException(AskAiProblem.DAILY_LIMIT, retryable = false)
            "RATE_LIMITED", "BUDGET_EXHAUSTED", "BREAKER_OPEN", "MODEL_UNAVAILABLE" -> AskAiEngineException(AskAiProblem.BUSY, retryable = true)
            "MODEL_TIMEOUT" -> AskAiEngineException(AskAiProblem.TIMEOUT, retryable = true)
            "SUBSCRIPTION_INACTIVE" -> AskAiEngineException(AskAiProblem.SUBSCRIPTION_INACTIVE, retryable = false)
            "DISABLED", "APP_NOT_GENUINE", "ATTESTATION_REJECTED", "INSTALL_LIMIT", "BLOCKED", "UNAUTHENTICATED" ->
                AskAiEngineException(AskAiProblem.SERVICE_UNAVAILABLE, retryable = false)
            else -> AskAiEngineException(if (status >= 500) AskAiProblem.BUSY else AskAiProblem.FAILED, retryable = status >= 500)
        }
    }
}
