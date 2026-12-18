package tv.own.owntv.features.askai.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * The exact byte strings the Ask AI service verifies (service `src/core/tokens.ts`). Any change here must change there.
 */
object AskAiSigning {
    private val b64url = Base64.getUrlEncoder().withoutPadding()
    private val random = SecureRandom()

    fun requestInput(method: String, pathWithQuery: String, timeSec: Long, nonce: String, body: ByteArray, sessionId: String): ByteArray =
        listOf(REQUEST_PREFIX, method.uppercase(), pathWithQuery, timeSec.toString(), nonce, sha256Hex(body), sessionId)
            .joinToString("\n").toByteArray(Charsets.UTF_8)

    fun sessionProofInput(rawBody: ByteArray): ByteArray = "$SESSION_PREFIX\n${sha256Hex(rawBody)}".toByteArray(Charsets.UTF_8)

    /** Headers for one signed request. A fresh 144-bit nonce each time. */
    fun headers(token: String, sessionId: String, key: AskAiSessionKey, method: String, pathWithQuery: String, body: ByteArray, nowMs: Long): Map<String, String> {
        val time = nowMs / 1000
        val nonce = newNonce()
        val signature = key.sign(requestInput(method, pathWithQuery, time, nonce, body, sessionId))
        return mapOf(
            HEADER_AUTHORIZATION to "$AUTH_SCHEME $token",
            HEADER_TIME to time.toString(),
            HEADER_NONCE to nonce,
            HEADER_SIGNATURE to b64(signature),
        )
    }

    fun newNonce(): String = ByteArray(18).also(random::nextBytes).let(::b64)

    fun b64(bytes: ByteArray): String = b64url.encodeToString(bytes)

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private const val REQUEST_PREFIX = "ASKAI-REQ-V1"
    private const val SESSION_PREFIX = "ASKAI-SESSION-V1"
    const val AUTH_SCHEME = "AskAI"
    const val HEADER_AUTHORIZATION = "authorization"
    const val HEADER_TIME = "x-askai-time"
    const val HEADER_NONCE = "x-askai-nonce"
    const val HEADER_SIGNATURE = "x-askai-signature"
    const val HEADER_PROOF = "x-askai-proof"
}
