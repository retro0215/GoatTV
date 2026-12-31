package tv.own.owntv.features.askai.auth

import org.json.JSONObject
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.features.askai.SubscriptionStatus
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale

/**
 * The subscription report the app sends when it opens an Ask AI session (service contract v2 §2.1).
 *
 * Privacy: no provider host, username, password, MAC or playlist URL leaves the device. The account and the provider
 * are sent only as SHA-256 digests (the account digest is also salted with the brand, so it cannot be matched with
 * any other service), and the service stores only its own keyed hash of those. The report is never proof on its own:
 * the service decides the tier from what it verifies itself (key attestation) and caps everything else.
 */
data class SubscriptionClaim(
    val kind: Kind,
    val state: State,
    val expiresAtMs: Long?,
    val checkedAtMs: Long,
    val maxConnections: Int?,
    val subscriberRef: String,
    val providerRef: String?,
) {
    enum class Kind(val wire: String) { XTREAM("xtream"), M3U("m3u"), STALKER("stalker") }
    enum class State(val wire: String) { ACTIVE("active"), EXPIRED("expired"), UNKNOWN("unknown") }

    fun toJson(): JSONObject = JSONObject()
        .put("kind", kind.wire)
        .put("state", state.wire)
        .put("expiresAt", expiresAtMs?.let { Instant.ofEpochMilli(it).toString() } ?: JSONObject.NULL)
        .put("checkedAt", Instant.ofEpochMilli(checkedAtMs).toString())
        .put("maxConnections", maxConnections ?: JSONObject.NULL)
        .put("subscriberRef", subscriberRef)
        .put("providerRef", providerRef ?: JSONObject.NULL)
}

object AskAiClaims {
    /**
     * The report for [source] after the subscription reader produced [status] (the reader asks an Xtream provider
     * live). Null when there is nothing to report (no playlist, or a source without any identity).
     */
    fun from(brand: String, source: SourceEntity?, status: SubscriptionStatus, nowMs: Long): SubscriptionClaim? {
        if (source == null || status is SubscriptionStatus.NoPlaylist) return null
        val kind = when (source.type) {
            SourceType.XTREAM -> SubscriptionClaim.Kind.XTREAM
            SourceType.STALKER -> SubscriptionClaim.Kind.STALKER
            SourceType.M3U -> SubscriptionClaim.Kind.M3U
            else -> return null
        }
        val host = hostOf(source.url) ?: return null
        val identity = when (kind) {
            SubscriptionClaim.Kind.XTREAM -> source.username?.trim()?.takeIf { it.isNotEmpty() }?.let { "$host|$it" }
            SubscriptionClaim.Kind.STALKER -> source.mac?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { "$host|$it" }
            SubscriptionClaim.Kind.M3U -> source.url.trim()
        } ?: return null
        val subscriberRef = sha256Hex("$SUBSCRIBER_SALT|$brand|${kind.wire}|$identity")
        // The provider digest is of the bare host (no port), so it matches the host the owner enters in the admin
        // allow-list, which the service hashes the same way.
        val providerRef = sha256Hex(host.substringBefore(':'))
        return when (status) {
            is SubscriptionStatus.Verified -> SubscriptionClaim(
                kind, SubscriptionClaim.State.ACTIVE, status.expiryMs, status.checkedAtMs, status.maxConnections.takeIf { it in 1..50 },
                subscriberRef, providerRef,
            )
            is SubscriptionStatus.Expired -> SubscriptionClaim(
                kind, SubscriptionClaim.State.EXPIRED, status.expiryMs, nowMs, null, subscriberRef, providerRef,
            )
            // Nothing confirmed just now: reported as unknown (the service gives such sessions the Limited tier), unless
            // the last known end date has already passed.
            is SubscriptionStatus.NotRefreshed -> SubscriptionClaim(
                kind,
                if (status.expiryMs != null && status.expiryMs <= nowMs) SubscriptionClaim.State.EXPIRED else SubscriptionClaim.State.UNKNOWN,
                status.expiryMs, nowMs, source.maxConnections.takeIf { it in 1..50 }, subscriberRef, providerRef,
            )
            is SubscriptionStatus.NoAccountInfo -> SubscriptionClaim(
                kind, SubscriptionClaim.State.UNKNOWN, null, nowMs, null, subscriberRef, providerRef,
            )
            SubscriptionStatus.NoPlaylist -> null
        }
    }

    /** Lowercase host[:port] of a playlist or portal address; null when it has none. */
    internal fun hostOf(url: String): String? = runCatching {
        val u = URI(url.trim().let { if ("://" in it) it else "http://$it" })
        val h = u.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        if (u.port > 0) "$h:${u.port}" else h
    }.getOrNull()

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private const val SUBSCRIBER_SALT = "askai-subscriber-v1"
}
