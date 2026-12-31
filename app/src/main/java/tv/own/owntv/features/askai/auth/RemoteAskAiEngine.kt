package tv.own.owntv.features.askai.auth

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.features.askai.AskAiAction
import tv.own.owntv.features.askai.AskAiActionCheck
import tv.own.owntv.features.askai.AskAiActionKind
import tv.own.owntv.features.askai.AskAiCandidates
import tv.own.owntv.features.askai.AskAiContextTurn
import tv.own.owntv.features.askai.AskAiEngineChoice
import tv.own.owntv.features.askai.AskAiQuality
import tv.own.owntv.features.askai.AskAiSection
import tv.own.owntv.features.askai.AskAiVolume
import tv.own.owntv.features.askai.AskAiContactReply
import tv.own.owntv.features.askai.AskAiDeviceFacts
import tv.own.owntv.features.askai.AskAiSupportReply
import tv.own.owntv.features.askai.AskAiTitlePrefs
import tv.own.owntv.features.askai.SupportContact
import tv.own.owntv.features.askai.AskAiEngine
import tv.own.owntv.features.askai.AskAiEngineException
import tv.own.owntv.features.askai.AskAiIntent
import tv.own.owntv.features.askai.AskAiMediaType
import tv.own.owntv.features.askai.AskAiPick
import tv.own.owntv.features.askai.AskAiProblem
import tv.own.owntv.features.askai.AskAiRanking
import tv.own.owntv.features.askai.RecentWindow
import tv.own.owntv.features.askai.SubscriptionTopic
import tv.own.owntv.features.askai.SuggestedTitle
import tv.own.owntv.features.askai.SupportArea
import tv.own.owntv.features.askai.UnsupportedReason
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * The assistant served by the Ask AI service (contract v2 `/v1/interpret`, `/v1/rank`), through the automatic session
 * of [AskAiAuthClient]. The rank call that follows an interpret reuses its requestId, so one customer question counts
 * once. Only the question, locale, the kids flag and the candidates this device chose leave the device.
 */
class RemoteAskAiEngine(
    private val auth: AskAiAuthClient,
    private val locale: () -> String = { Locale.getDefault().toLanguageTag() },
    private val clock: () -> Long = System::currentTimeMillis,
) : AskAiEngine, tv.own.owntv.features.askai.AskAiPremiumVoiceSource {

    @Volatile
    private var lastInterpret: Pair<AskAiIntent, String>? = null

    private var supportOff = false

    /** The last question sent (its content and requestId) and whether any call of it failed: what Try again repeats. */
    private class Asked(val content: String, val requestId: String, val firstAtMs: Long)
    @Volatile private var lastAsked: Asked? = null
    @Volatile private var lastFailed = false
    @Volatile private var repeatArmed = false

    /** RI stage 5: a playlist change ends the session; the next request opens one for the new subscription. */
    override fun forgetSubscription() {
        lastInterpret = null
        lastAsked = null
        generation.incrementAndGet()
        capabilityCache = null
        auth.reset()
    }

    override fun repeatLastFailed() {
        repeatArmed = true
    }

    /**
     * The requestId for a question: the failed one's when Try again repeats it (same content, within the service's
     * one-question window), otherwise a new one. Asking the same words again without Try again is a new question.
     */
    private fun requestIdFor(content: String): String {
        val now = clock()
        val repeat = lastAsked?.takeIf { repeatArmed && lastFailed && it.content == content && now - it.firstAtMs <= RETRY_WINDOW_MS }
        repeatArmed = false
        lastFailed = false
        val asked = repeat ?: Asked(content, UUID.randomUUID().toString(), now)
        lastAsked = asked
        return asked.requestId
    }

    override suspend fun interpret(question: String, kidsProfile: Boolean): AskAiIntent = interpret(question, kidsProfile, emptyList())

    override suspend fun interpret(question: String, kidsProfile: Boolean, context: List<AskAiContextTurn>): AskAiIntent {
        val body = JSONObject()
            .put("text", question)
            .put("locale", locale())
            .put("profile", JSONObject().put("kids", kidsProfile))
        if (context.isNotEmpty()) {
            body.put("conversation", JSONArray(context.map { JSONObject().put("role", if (it.user) "user" else "assistant").put("text", it.text) }))
        }
        body.put("requestId", requestIdFor(body.toString()))
        val o = call(PATH_INTERPRET, body)
        val requestId = body.getString("requestId")
        val available = o.optBoolean("available", true)
        val intent = if (available) parse { AskAiWire.intentOf(o.getJSONObject("intent")) }
        else runCatching { AskAiWire.intentOf(o.getJSONObject("intent")) }.getOrNull()
        // Support switched off for this brand: the question is still a support question, and the session shows the
        // general help message for it (found on the onn: the whole screen said "Ask AI isn't available").
        supportOff = !available && intent is AskAiIntent.Support
        // App control switched off: the screen says it cannot do that here, and the rest of Ask AI keeps working.
        if (!available && intent is AskAiIntent.Action) return intent.copy(available = false).also { lastInterpret = it to requestId }
        if (!available && !supportOff) throw AskAiEngineException(AskAiProblem.SERVICE_UNAVAILABLE, retryable = false)
        lastInterpret = intent!! to requestId
        return intent
    }

    @Volatile
    private var capabilityCache: Pair<Long, Set<String>>? = null

    @Volatile
    override var unanswered: Boolean = false
        private set

    /** Counts the subscriptions: an answer asked for before a change of playlist is not kept for the new one. */
    private val generation = java.util.concurrent.atomic.AtomicInteger()

    /**
     * The brand's switched-on features from the grant (free, no question used), kept for [CAPABILITY_TTL_MS].
     *
     * When a refresh fails for a passing reason (offline, busy, rate limited, timeout, server error), the last grant
     * the service confirmed is kept for up to [CAPABILITY_STALE_MS]: a local command such as "unmute" never asks the
     * cloud anything, so it must not stop working because a session could not be renewed (seen on the onn when the
     * staging session limit was reached). An explicit answer from the service (switched off, revoked, no grant)
     * clears it at once, and a device that never had a grant has nothing to keep: it stays closed.
     */
    override suspend fun capabilities(): Set<String> {
        val now = clock()
        val asked = generation.get()
        capabilityCache?.let { (at, set) -> if (now - at < CAPABILITY_TTL_MS) return set }
        unanswered = false
        fun stale(): Set<String> = capabilityCache.also { unanswered = true }?.takeIf { now - it.first < CAPABILITY_STALE_MS }?.second ?: emptySet()
        val set = try {
            val r = auth.send("GET", PATH_GRANT, null)
            when {
                r.status == 200 -> {
                    val o = JSONObject(r.body)
                    val f = o.optJSONObject("features")
                    // Refused (expired, suspended, revoked): the next check opens a new session with a fresh subscription
                    // report, so a renewal is noticed; the old session carries the old expiry date.
                    val on = o.optBoolean("enabled", false)
                    if (!on) auth.reset()
                    if (!on || f == null) emptySet() else f.keys().asSequence().filter { f.optBoolean(it, false) }.toSet()
                }
                r.status == 429 || r.status >= 500 -> return stale()
                else -> emptySet() // 401/403/404: the service says no
            }
        } catch (e: IOException) {
            return stale()
        } catch (e: JSONException) {
            return stale()
        } catch (e: AskAiEngineException) {
            return when (e.problem) {
                AskAiProblem.BUSY, AskAiProblem.TIMEOUT, AskAiProblem.OFFLINE, AskAiProblem.DAILY_LIMIT -> stale()
                AskAiProblem.SERVICE_UNAVAILABLE, AskAiProblem.SUBSCRIPTION_INACTIVE -> { capabilityCache = null; emptySet() }
                else -> emptySet() // an answer we do not understand: closed, but the last grant is not forgotten
            }
        }
        if (generation.get() != asked) return emptySet() // another playlist by now: asked again for it
        capabilityCache = now to set
        return set
    }

    override suspend fun rank(intent: AskAiIntent, candidates: AskAiCandidates, kidsProfile: Boolean): AskAiRanking {
        val requestId = lastInterpret?.takeIf { it.first == intent }?.second ?: UUID.randomUUID().toString()
        lastInterpret = null
        val body = JSONObject()
            .put("requestId", requestId)
            .put("intent", AskAiWire.intentJson(intent))
            .put("locale", locale())
            .put("profile", JSONObject().put("kids", kidsProfile))
            .put("candidates", AskAiWire.candidatesJson(candidates))
        val o = call(PATH_RANK, body)
        return parse {
            val picks = o.optJSONArray("picks") ?: JSONArray()
            AskAiRanking(
                message = o.optString("message").takeIf { it.isNotBlank() },
                picks = (0 until picks.length()).map { picks.getJSONObject(it) }.map { AskAiPick(it.getString("ref"), it.optString("reason")) },
            )
        }
    }

    override suspend fun support(question: String, area: SupportArea, facts: AskAiDeviceFacts): AskAiSupportReply {
        // Same requestId as the interpret that classified it: one customer question.
        val continued = lastInterpret?.takeIf { it.first == AskAiIntent.Support(area) }
        val requestId = continued?.second ?: UUID.randomUUID().toString()
        lastInterpret = null
        if (continued != null && supportOff) throw AskAiEngineException(AskAiProblem.SERVICE_UNAVAILABLE, retryable = false)
        val device = JSONObject().put("network", facts.network)
        if (facts.appVersion.isNotBlank()) device.put("appVersion", facts.appVersion)
        if (facts.androidSdk > 0) device.put("androidSdk", facts.androidSdk)
        val body = JSONObject()
            .put("requestId", requestId)
            .put("text", question)
            .put("area", area.name.lowercase(Locale.ROOT))
            .put("locale", locale())
            .put("device", device)
        // RI stage 5: support may need ownership-specific help, so the subscription is checked again now (and a
        // playlist change opens a new session before this request).
        freshSubscription()?.let { body.put("subscription", it) }
        val o = call(PATH_SUPPORT, body)
        return parse {
            val c = o.optJSONObject("contact")?.let { parsedContact(it) }
            AskAiSupportReply(
                steps = if (o.optBoolean("escalate", true) || o.isNull("answer")) null else o.optString("answer").takeIf { it.isNotBlank() },
                contact = c,
                neutralContact = c == null && !o.isNull("contactText") && o.optString("contactText").isNotBlank(),
                // An older service does not say: help questions are technical unless told otherwise.
                technicalContact = o.optString("contactTopic") != "subscription",
            )
        }
    }

    /**
     * RI stage 5 (contract: POST /v1/support/contact): the authorized contact for "who do I contact", renewal and
     * upgrade, always asked with a fresh subscription check (a contact on an interpret answer is never reused). No AI
     * question is used. Any failure is the neutral message (null), never a remembered contact.
     */
    override suspend fun supportContact(topic: SubscriptionTopic): AskAiContactReply {
        val wire = when (topic) {
            SubscriptionTopic.RENEW -> "renew"
            SubscriptionTopic.UPGRADE -> "upgrade"
            else -> "contact"
        }
        val body = JSONObject().put("requestId", UUID.randomUUID().toString()).put("topic", wire)
        freshSubscription()?.let { body.put("subscription", it) }
        return try {
            val o = send(PATH_CONTACT, body)
            AskAiContactReply(o.optJSONObject("contact")?.let { parsedContact(it) })
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AskAiContactReply(null)
        }
    }

    /** The subscription report checked now, as JSON; null when there is none (no playlist) or the check failed. */
    private suspend fun freshSubscription(): JSONObject? = try {
        auth.freshClaim()?.toJson()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * Premium AI Voice (contract: POST /v1/speak). Never throws: any refusal, limit, slow or broken reply is a miss, and
     * the reply is then spoken by Standard Voice. It does not use up an Ask AI question.
     */
    override suspend fun speech(
        text: String,
        language: String,
        voice: tv.own.owntv.features.askai.AskAiPremiumVoice,
    ): tv.own.owntv.features.askai.AskAiPremiumAudio {
        val miss = { why: tv.own.owntv.features.askai.AskAiPremiumMiss -> tv.own.owntv.features.askai.AskAiPremiumAudio.Missed(why) }
        val body = JSONObject()
            .put("requestId", UUID.randomUUID().toString())
            .put("text", text)
            .put("lang", language.takeIf { it in SPEECH_LANGUAGES } ?: "en")
            .put("voice", voice.wire)
        val r = try {
            auth.send("POST", PATH_SPEAK, body.toString().toByteArray(Charsets.UTF_8))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return miss(tv.own.owntv.features.askai.AskAiPremiumMiss.NETWORK)
        }
        if (r.status != 200) {
            return miss(
                when (r.errorCode) {
                    "VOICE_LIMIT" -> tv.own.owntv.features.askai.AskAiPremiumMiss.LIMIT
                    "TOO_LONG" -> tv.own.owntv.features.askai.AskAiPremiumMiss.TOO_LONG
                    "VOICE_OFF", "DISABLED" -> tv.own.owntv.features.askai.AskAiPremiumMiss.OFF
                    else -> tv.own.owntv.features.askai.AskAiPremiumMiss.NETWORK
                },
            )
        }
        return try {
            val o = JSONObject(r.body)
            if (o.optString("format") != "wav") return miss(tv.own.owntv.features.askai.AskAiPremiumMiss.BAD_AUDIO)
            val wav = android.util.Base64.decode(o.getString("audio"), android.util.Base64.DEFAULT)
            if (wav.size < 44) miss(tv.own.owntv.features.askai.AskAiPremiumMiss.BAD_AUDIO)
            else tv.own.owntv.features.askai.AskAiPremiumAudio.Ready(wav, cached = o.optBoolean("cached", false))
        } catch (e: JSONException) {
            miss(tv.own.owntv.features.askai.AskAiPremiumMiss.BAD_AUDIO)
        } catch (e: IllegalArgumentException) {
            miss(tv.own.owntv.features.askai.AskAiPremiumMiss.BAD_AUDIO)
        }
    }

    /**
     * A question call; any failure marks the question as one Try again may repeat. The service never pays twice for one
     * requestId: when it says this one is spent (its answer was lost), the customer's Try again is a new question.
     */
    private suspend fun call(path: String, body: JSONObject): JSONObject = try {
        try {
            send(path, body)
        } catch (e: RequestSpentException) {
            val fresh = UUID.randomUUID().toString()
            lastAsked = lastAsked?.let { Asked(it.content, fresh, clock()) }
            body.put("requestId", fresh)
            try { send(path, body) } catch (again: RequestSpentException) { throw AskAiEngineException(AskAiProblem.BUSY, retryable = true) }
        }
    } catch (e: Exception) {
        lastFailed = true
        throw e
    }

    private suspend fun send(path: String, body: JSONObject): JSONObject {
        val r = try {
            auth.send("POST", path, body.toString().toByteArray(Charsets.UTF_8))
        } catch (e: IOException) {
            throw AskAiEngineException(AskAiProblem.OFFLINE, retryable = true)
        } catch (e: JSONException) {
            throw AskAiEngineException(AskAiProblem.FAILED, retryable = true)
        }
        if (r.errorCode == "REQUEST_SPENT") throw RequestSpentException()
        if (r.errorCode == "DISABLED") capabilityCache = null // the next access check asks the service, not the cache
        if (r.status != 200) throw AskAiAuthClient.problemFor(r.errorCode, r.status)
        return parse { JSONObject(r.body) }
    }

    private inline fun <T> parse(block: () -> T): T = try {
        block()
    } catch (e: JSONException) {
        throw AskAiEngineException(AskAiProblem.FAILED, retryable = true)
    }

    private class RequestSpentException : Exception()

    companion object {
        const val PATH_INTERPRET = "/v1/interpret"
        const val PATH_RANK = "/v1/rank"
        const val PATH_SUPPORT = "/v1/support/answer"
        const val PATH_CONTACT = "/v1/support/contact"
        const val PATH_GRANT = "/v1/grant"
        const val PATH_SPEAK = "/v1/speak"
        private val SPEECH_LANGUAGES = setOf("en", "es", "fr")
        const val CAPABILITY_TTL_MS = 5 * 60_000L
        const val CAPABILITY_STALE_MS = 24 * 60 * 60_000L
        /**
         * Try again repeats the failed request for up to 9 minutes: inside the service's 10-minute one-question window
         * and its 10-minute stored-answer retention (counted from later events than this), so a late Try again never
         * uses a second question.
         */
        const val RETRY_WINDOW_MS = 9 * 60_000L
    }
}

/** Contract §5 intent and §4.4 candidate JSON. */
internal object AskAiWire {
    fun intentOf(o: JSONObject): AskAiIntent = when (o.getString("kind")) {
        "title_lookup" -> AskAiIntent.TitleLookup(
            o.getString("query"), mediaTypes(o),
            year = o.optInt("year", 0).takeIf { it in AskAiTitlePrefs.YEARS },
        )
        "discover" -> AskAiIntent.Discover(suggested(o), mediaTypes(o), strings(o, "genres"), year(o, "yearFrom"), year(o, "yearTo"))
        // "More like this" with a seed is started on the device; a question phrased that way searches by suggestions.
        "more_like_this" -> AskAiIntent.Discover(suggested(o), emptySet(), strings(o, "genres"))
        "recently_added" -> AskAiIntent.RecentlyAdded(enumOf(o.getString("window"), RecentWindow.WEEK), mediaTypes(o))
        "live_now" -> AskAiIntent.LiveNow(o.optStringOrNull("query"))
        "sports" -> AskAiIntent.Sports(o.optStringOrNull("team"), o.optStringOrNull("league"))
        "channel" -> AskAiIntent.Channel(o.getString("name"))
        "subscription" -> AskAiIntent.Subscription(enumOf(o.getString("topic"), SubscriptionTopic.EXPIRY))
        "support" -> AskAiIntent.Support(enumOf(o.getString("area"), SupportArea.OTHER))
        "unsupported" -> AskAiIntent.Unsupported(enumOf(o.getString("reason"), UnsupportedReason.UNCLEAR))
        "action" -> actionOf(o)?.let { AskAiIntent.Action(it) } ?: AskAiIntent.Unsupported(UnsupportedReason.UNCLEAR)
        else -> AskAiIntent.Unsupported(UnsupportedReason.UNCLEAR)
    }

    /** Contract §5.1, checked again here: an unknown action or a missing parameter is "unclear", never run. */
    fun actionOf(o: JSONObject): AskAiAction? {
        val kind = AskAiActionKind.ofWire(o.optString("action")) ?: return null
        fun int(k: String) = if (o.has(k) && !o.isNull(k)) o.optInt(k, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } else null
        fun text(k: String) = o.optStringOrNull(k)?.trim()?.take(AskAiActionCheck.TARGET_CHARS)?.ifBlank { null }
        val a = AskAiAction(
            kind = kind,
            section = AskAiSection.ofWire(o.optStringOrNull("section")),
            seconds = int("seconds"),
            position = int("position"),
            language = o.optStringOrNull("language")?.lowercase(Locale.ROOT),
            engine = o.optStringOrNull("engine")?.let { e -> AskAiEngineChoice.entries.firstOrNull { it.name.equals(e, ignoreCase = true) } },
            quality = o.optStringOrNull("quality")?.let { q -> AskAiQuality.entries.firstOrNull { it.name.equals(q, ignoreCase = true) } },
            volume = o.optStringOrNull("volume")?.let { v -> AskAiVolume.entries.firstOrNull { it.name.equals(v, ignoreCase = true) } },
            speed = if (o.has("speed") && !o.isNull("speed")) o.optDouble("speed").toFloat() else null,
            minutes = int("minutes"),
            target = text("target"),
            tile = int("tile"),
        )
        return a.takeIf(AskAiActionCheck::valid)
    }

    fun intentJson(intent: AskAiIntent): JSONObject = when (intent) {
        is AskAiIntent.Discover -> JSONObject()
            .put("kind", "discover")
            .put("mediaTypes", JSONArray(intent.mediaTypes.map(::wire)))
            .put("genres", JSONArray(intent.genres))
            .put("people", JSONArray())
            .put("mood", JSONObject.NULL)
            .put("yearFrom", intent.yearFrom ?: JSONObject.NULL)
            .put("yearTo", intent.yearTo ?: JSONObject.NULL)
            .put("suggestedTitles", suggestedJson(intent.suggestedTitles))
        is AskAiIntent.MoreLikeThis -> JSONObject()
            .put("kind", "more_like_this")
            .put("seedRef", JSONObject.NULL)
            .put("genres", JSONArray())
            .put("suggestedTitles", suggestedJson(intent.suggestedTitles))
        else -> throw AskAiEngineException(AskAiProblem.FAILED, retryable = false) // only these two are ranked
    }

    fun candidatesJson(c: AskAiCandidates): JSONArray = JSONArray(
        c.cards.mapIndexed { i, card ->
            JSONObject()
                .put("ref", c.ref(i))
                .put("kind", wire(card.type))
                .put("title", card.title)
                .put("year", card.year ?: JSONObject.NULL)
                .put("rating", card.rating?.takeIf { it in 0.0..10.0 } ?: JSONObject.NULL)
        },
    )

    private fun wire(t: AskAiMediaType): String = t.name.lowercase(Locale.ROOT)

    private fun suggestedJson(list: List<SuggestedTitle>) =
        JSONArray(list.map { JSONObject().put("title", it.title).put("year", it.year ?: JSONObject.NULL) })

    private fun mediaTypes(o: JSONObject): Set<AskAiMediaType> =
        strings(o, "mediaTypes").mapNotNull { m -> AskAiMediaType.entries.firstOrNull { it.name.equals(m, ignoreCase = true) } }.toSet()

    /** A plausible release year, or null (absent, null or nonsense). */
    private fun year(o: JSONObject, key: String): Int? =
        if (o.isNull(key)) null else o.optInt(key, 0).takeIf { it in 1900..2100 }

    private fun suggested(o: JSONObject): List<SuggestedTitle> {
        val a = o.optJSONArray("suggestedTitles") ?: return emptyList()
        return (0 until a.length()).map { a.getJSONObject(it) }.map { SuggestedTitle(it.getString("title"), if (it.isNull("year")) null else it.optInt("year")) }
    }

    private fun strings(o: JSONObject, key: String): List<String> {
        val a = o.optJSONArray(key) ?: return emptyList()
        return (0 until a.length()).map { a.getString(it) }
    }

    private fun JSONObject.optStringOrNull(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private inline fun <reified E : Enum<E>> enumOf(wire: String, fallback: E): E =
        enumValues<E>().firstOrNull { it.name.equals(wire, ignoreCase = true) } ?: fallback
}

/** The class above has a supportContact(topic) member: this alias keeps the JSON parser unambiguous inside it. */
private fun parsedContact(o: JSONObject): SupportContact? = supportContact(o)

/**
 * The support contact the service sent, keeping only the methods it carries (each a non-blank string of at most 200
 * characters). No label or no method means no contact: the app then shows its general help text.
 */
internal fun supportContact(o: JSONObject): SupportContact? {
    fun field(name: String): String? =
        o.optString(name).trim().takeIf { it.isNotEmpty() && it.length <= CONTACT_CHARS && !o.isNull(name) }
    val contact = SupportContact(
        label = field("label") ?: return null,
        phone = field("phone"),
        whatsapp = field("whatsapp"),
        email = field("email"),
        telegram = field("telegram"),
        website = field("website")?.takeIf { it.startsWith("https://") },
        renewal = o.optString("renewal").trim().takeIf { it.isNotEmpty() && it.length <= RENEWAL_CHARS && !o.isNull("renewal") },
    )
    return contact.takeIf { it.methods.isNotEmpty() }
}

private const val CONTACT_CHARS = 200
private const val RENEWAL_CHARS = 600
