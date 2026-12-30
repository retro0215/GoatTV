package tv.own.owntv.features.askai

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.BuildConfig
import tv.own.owntv.core.diagnostics.SafeLog
import java.time.Instant
import java.util.Locale

/**
 * A brand-wide announcement (Ask AI expansion, Phase 5): a push message the owner marked as meant for every customer of
 * this brand. Its text is shown and read exactly as sent, with the TV's own voice; nothing is sent anywhere.
 */
data class AskAiAnnouncement(
    val id: String, val title: String, val body: String,
    /** The language to read it in; null: recognised from the text. */
    val language: String?,
    /** May be read without being asked, for customers who turned that on. */
    val important: Boolean,
    val receivedAt: Long, val expiresAt: Long,
) {
    val text: String get() = listOf(title, body).filter { it.isNotBlank() }.joinToString("\n")
}

/** When automatic announcements stay silent (this TV's own time). */
enum class AskAiQuietHours(val wire: String, val from: Int, val to: Int) {
    LATE("22-8", 22, 8), EARLY("20-9", 20, 9), OFF("off", 0, 0);

    fun covers(hour: Int): Boolean = if (from > to) hour >= from || hour < to else hour in from until to

    companion object {
        fun of(wire: String?): AskAiQuietHours = entries.firstOrNull { it.wire == wire } ?: LATE
    }
}

object AskAiAnnouncementRules {
    const val MAX_KEPT = 5
    const val MAX_TITLE = 120
    const val MAX_BODY = 600
    const val DEFAULT_LIFE_MS = 24 * 3_600_000L
    const val MAX_LIFE_MS = 7 * 24 * 3_600_000L
    private val ID = Regex("[A-Za-z0-9_-]{1,64}")

    /**
     * The announcement in a push message's custom data, or null. Only a message that says so itself is one:
     *
     *     {"announcement": {"scope": "brand", "brand": "goat", "id": "2027-01-maintenance",
     *                       "important": true, "expires": "2027-01-05T18:00:00Z", "lang": "en"}}
     *
     * A message for one customer or a reseller's customers, one of another brand, an expired one, or one with anything
     * missing or malformed is never kept, so it can never be read aloud.
     */
    fun parse(customData: String?, title: String?, body: String?, brand: String, now: Long): AskAiAnnouncement? {
        val a = try {
            JSONObject(customData.orEmpty()).optJSONObject("announcement")
        } catch (e: org.json.JSONException) {
            null
        } ?: return null
        if (a.opt("scope") != "brand" || a.opt("brand") != brand) return null
        val id = (a.opt("id") as? String)?.takeIf { ID.matches(it) } ?: return null
        val text = body?.trim().orEmpty()
        val head = title?.trim().orEmpty()
        // Never cut: an announcement is read word for word or not at all.
        if (text.isEmpty() || text.length > MAX_BODY || head.length > MAX_TITLE) return null
        val expires = if (!a.has("expires")) now + DEFAULT_LIFE_MS else try {
            Instant.parse(a.opt("expires") as? String ?: return null).toEpochMilli()
        } catch (e: java.time.format.DateTimeParseException) {
            return null
        }
        if (expires <= now) return null
        return AskAiAnnouncement(
            id = id, title = head, body = text,
            language = (a.opt("lang") as? String)?.takeIf { it in ASK_AI_VOICE_LANGUAGES },
            important = a.opt("important") == true, receivedAt = now, expiresAt = minOf(expires, now + MAX_LIFE_MS),
        )
    }

    fun valid(a: AskAiAnnouncement, now: Long): Boolean =
        now < a.expiresAt && now >= a.receivedAt - CLOCK_SLACK_MS // a clock set back must not revive old news

    /** What to read without being asked: the oldest important one this profile has not heard, outside its quiet hours. */
    fun automatic(items: List<AskAiAnnouncement>, heard: Set<String>, prefs: AskAiProfileSettings, now: Long, hour: Int): AskAiAnnouncement? =
        if (!prefs.announcements || prefs.quietHours.covers(hour)) null
        else items.filter { it.important && valid(it, now) && it.id !in heard }.minByOrNull { it.receivedAt }

    fun latest(items: List<AskAiAnnouncement>, now: Long): AskAiAnnouncement? = items.filter { valid(it, now) }.maxByOrNull { it.receivedAt }

    private const val CLOCK_SLACK_MS = 10 * 60_000L
}

interface AskAiAnnouncementStore {
    val items: StateFlow<List<AskAiAnnouncement>>
    fun add(a: AskAiAnnouncement)
    fun heard(profile: AskAiProfileRef): Set<String>
    fun markHeard(profile: AskAiProfileRef, id: String)
}

class InMemoryAskAiAnnouncementStore : AskAiAnnouncementStore {
    private val state = MutableStateFlow<List<AskAiAnnouncement>>(emptyList())
    private val heard = HashMap<String, Set<String>>()
    override val items: StateFlow<List<AskAiAnnouncement>> = state.asStateFlow()
    override fun add(a: AskAiAnnouncement) { state.value = kept(state.value, a) }
    override fun heard(profile: AskAiProfileRef) = heard[profile.key].orEmpty()
    override fun markHeard(profile: AskAiProfileRef, id: String) { heard[profile.key] = heard(profile) + id }

    companion object {
        /** The same message delivered twice stays one, with its first arrival time (so it is not heard twice). */
        fun kept(all: List<AskAiAnnouncement>, a: AskAiAnnouncement): List<AskAiAnnouncement> =
            if (all.any { it.id == a.id }) all else (all.filter { it.expiresAt > a.receivedAt } + a).takeLast(AskAiAnnouncementRules.MAX_KEPT)
    }
}

/** On this device only: the last few announcements and which profile heard which. Works before the rest of the app starts. */
class PrefsAskAiAnnouncementStore private constructor(context: Context) : AskAiAnnouncementStore {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val state = MutableStateFlow(read())
    override val items: StateFlow<List<AskAiAnnouncement>> = state.asStateFlow()

    @Synchronized override fun add(a: AskAiAnnouncement) {
        val next = InMemoryAskAiAnnouncementStore.kept(state.value, a)
        if (next === state.value) return
        val json = JSONArray()
        next.forEach {
            json.put(JSONObject().put("id", it.id).put("title", it.title).put("body", it.body).put("lang", it.language)
                .put("important", it.important).put("received", it.receivedAt).put("expires", it.expiresAt))
        }
        prefs.edit().putString(ITEMS, json.toString()).apply()
        state.value = next
    }

    @Synchronized override fun heard(profile: AskAiProfileRef): Set<String> =
        prefs.getString(HEARD + profile.key, null).orEmpty().split(',').filter { it.isNotEmpty() }.toSet()

    @Synchronized override fun markHeard(profile: AskAiProfileRef, id: String) {
        val next = (heard(profile) - id).toList().takeLast(MAX_HEARD - 1) + id
        prefs.edit().putString(HEARD + profile.key, next.joinToString(",")).apply()
    }

    private fun read(): List<AskAiAnnouncement> = try {
        val json = JSONArray(prefs.getString(ITEMS, null) ?: "[]")
        (0 until json.length()).map { json.getJSONObject(it) }.map {
            AskAiAnnouncement(it.getString("id"), it.getString("title"), it.getString("body"), it.optString("lang").ifEmpty { null },
                it.getBoolean("important"), it.getLong("received"), it.getLong("expires"))
        }
    } catch (e: org.json.JSONException) {
        emptyList()
    }

    companion object {
        private const val FILE = "ask_ai_announcements"
        private const val ITEMS = "items"
        private const val HEARD = "heard."
        private const val MAX_HEARD = 50

        @Volatile private var instance: PrefsAskAiAnnouncementStore? = null
        fun get(context: Context): PrefsAskAiAnnouncementStore =
            instance ?: synchronized(this) { instance ?: PrefsAskAiAnnouncementStore(context).also { instance = it } }

        /** A push message arrived (any brand's extension, on a background thread, also while the app is closed). */
        fun received(context: Context, customData: String?, title: String?, body: String?) {
            try {
                val a = AskAiAnnouncementRules.parse(customData, title, body, BuildConfig.FLAVOR_brand, System.currentTimeMillis()) ?: return
                get(context).add(a)
                SafeLog.i("AskAi", "announcement kept important=${a.important}")
            } catch (e: RuntimeException) {
                SafeLog.w("AskAi", "announcement not kept", e) // the notification itself is shown as always
            }
        }
    }
}

/** The TV's own voice, installed on this TV: announcements never use Premium AI Voice or a network voice. */
internal fun announcementVoice(s: AskAiVoiceSettings) = s.copy(mode = AskAiVoiceMode.STANDARD, localOnly = true)

internal fun announcementLocale(a: AskAiAnnouncement, app: Locale): Locale =
    a.language?.let { if (it == app.language) app else Locale(it) } ?: AskAiSpeech.localeFor(a.text, app)

/**
 * Reads important announcements by itself, for a profile that turned this on: only while the app is on screen, never
 * while Ask AI is open ([busy]), once per profile. A muted TV stays silent and the announcement waits.
 */
@Composable
internal fun AskAiAnnouncer(vm: AskAiViewModel, speaker: AskAiSpeaker, busy: Boolean, duck: (Boolean) -> Unit) {
    val owner = LocalLifecycleOwner.current
    val app = LocalConfiguration.current.locales[0]
    val isBusy by rememberUpdatedState(busy)
    LaunchedEffect(vm, busy) {
        if (busy) return@LaunchedEffect
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            delay(SETTLE_MS) // the app, or the reply that just ended
            while (true) {
                val a = if (isBusy || speaker.speaking.value) null else vm.nextAnnouncement()
                if (a != null) announce(a, vm, speaker, app, duck)
                withTimeoutOrNull(RECHECK_MS) { vm.announcementItems?.drop(1)?.first() ?: delay(RECHECK_MS) }
            }
        }
    }
}

private suspend fun announce(a: AskAiAnnouncement, vm: AskAiViewModel, speaker: AskAiSpeaker, app: Locale, duck: (Boolean) -> Unit) {
    if (!speaker.speak(a.text, announcementLocale(a, app), announcementVoice(vm.state.value.voice.settings))) return
    try {
        if (withTimeoutOrNull(START_LIMIT_MS) { speaker.speaking.first { it } } == null) return vm.announcementFailed(a)
        duck(true)
        vm.announcementHeard(a)
        speaker.speaking.first { !it }
    } finally {
        duck(false)
        speaker.stop()
    }
}

private const val SETTLE_MS = 6_000L
private const val RECHECK_MS = 30_000L
private const val START_LIMIT_MS = 10_000L
