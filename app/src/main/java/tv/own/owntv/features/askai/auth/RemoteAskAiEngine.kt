package tv.own.owntv.features.askai.auth

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.features.askai.AskAiCandidates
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
) : AskAiEngine {

    @Volatile
    private var lastInterpret: Pair<AskAiIntent, String>? = null
    private var supportOff = false

    override suspend fun interpret(question: String, kidsProfile: Boolean): AskAiIntent {
        val requestId = UUID.randomUUID().toString()
        val body = JSONObject()
            .put("requestId", requestId)
            .put("text", question)
            .put("locale", locale())
            .put("profile", JSONObject().put("kids", kidsProfile))
        val o = call(PATH_INTERPRET, body)
        val available = o.optBoolean("available", true)
        val intent = if (available) parse { AskAiWire.intentOf(o.getJSONObject("intent")) }
        else runCatching { AskAiWire.intentOf(o.getJSONObject("intent")) }.getOrNull()
        // Support switched off for this brand: the question is still a support question, and the session shows the
        // general help message for it (found on the onn: the whole screen said "Ask AI isn't available").
        supportOff = !available && intent is AskAiIntent.Support
        if (!available && !supportOff) throw AskAiEngineException(AskAiProblem.SERVICE_UNAVAILABLE, retryable = false)
        lastInterpret = intent!! to requestId
        return intent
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
        val o = call(PATH_SUPPORT, body)
        return parse {
            val c = o.optJSONObject("contact")
            AskAiSupportReply(
                steps = if (o.optBoolean("escalate", true) || o.isNull("answer")) null else o.optString("answer").takeIf { it.isNotBlank() },
                contact = c?.let(::supportContact),
            )
        }
    }

    private suspend fun call(path: String, body: JSONObject): JSONObject {
        val r = try {
            auth.send("POST", path, body.toString().toByteArray(Charsets.UTF_8))
        } catch (e: IOException) {
            throw AskAiEngineException(AskAiProblem.OFFLINE, retryable = true)
        } catch (e: JSONException) {
            throw AskAiEngineException(AskAiProblem.FAILED, retryable = true)
        }
        if (r.status != 200) throw AskAiAuthClient.problemFor(r.errorCode, r.status)
        return parse { JSONObject(r.body) }
    }

    private inline fun <T> parse(block: () -> T): T = try {
        block()
    } catch (e: JSONException) {
        throw AskAiEngineException(AskAiProblem.FAILED, retryable = true)
    }

    companion object {
        const val PATH_INTERPRET = "/v1/interpret"
        const val PATH_RANK = "/v1/rank"
        const val PATH_SUPPORT = "/v1/support/answer"
    }
}

/** Contract §5 intent and §4.4 candidate JSON. */
internal object AskAiWire {
    fun intentOf(o: JSONObject): AskAiIntent = when (o.getString("kind")) {
        "title_lookup" -> AskAiIntent.TitleLookup(
            o.getString("query"), mediaTypes(o),
            year = o.optInt("year", 0).takeIf { it in AskAiTitlePrefs.YEARS },
        )
        "discover" -> AskAiIntent.Discover(suggested(o), mediaTypes(o), strings(o, "genres"))
        // "More like this" with a seed is started on the device; a question phrased that way searches by suggestions.
        "more_like_this" -> AskAiIntent.Discover(suggested(o), emptySet(), strings(o, "genres"))
        "recently_added" -> AskAiIntent.RecentlyAdded(enumOf(o.getString("window"), RecentWindow.WEEK), mediaTypes(o))
        "live_now" -> AskAiIntent.LiveNow(o.optStringOrNull("query"))
        "sports" -> AskAiIntent.Sports(o.optStringOrNull("team"), o.optStringOrNull("league"))
        "channel" -> AskAiIntent.Channel(o.getString("name"))
        "subscription" -> AskAiIntent.Subscription(enumOf(o.getString("topic"), SubscriptionTopic.EXPIRY))
        "support" -> AskAiIntent.Support(enumOf(o.getString("area"), SupportArea.OTHER))
        "unsupported" -> AskAiIntent.Unsupported(enumOf(o.getString("reason"), UnsupportedReason.UNCLEAR))
        else -> AskAiIntent.Unsupported(UnsupportedReason.UNCLEAR)
    }

    fun intentJson(intent: AskAiIntent): JSONObject = when (intent) {
        is AskAiIntent.Discover -> JSONObject()
            .put("kind", "discover")
            .put("mediaTypes", JSONArray(intent.mediaTypes.map(::wire)))
            .put("genres", JSONArray(intent.genres))
            .put("people", JSONArray())
            .put("mood", JSONObject.NULL)
            .put("yearFrom", JSONObject.NULL)
            .put("yearTo", JSONObject.NULL)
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
    )
    return contact.takeIf { it.methods.isNotEmpty() }
}

private const val CONTACT_CHARS = 200
