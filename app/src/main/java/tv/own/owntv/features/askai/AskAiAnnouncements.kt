package tv.own.owntv.features.askai

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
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
    /** Raised by the owner with each correction of the same id: an older one that arrives late never replaces it. */
    val revision: Int = 0,
) {
    val text: String get() = listOf(title, body).filter { it.isNotBlank() }.joinToString("\n")
    /** What a profile has heard is this text, not just this id: a corrected message with the same id is a new one. */
    val heardKey: String get() = "$id.${Integer.toHexString(text.hashCode())}"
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
    const val MAX_DATA = 2_048
    const val MAX_LIFE_MS = 7 * 24 * 3_600_000L
    private val ID = Regex("[A-Za-z0-9_-]{1,64}")

    /**
     * The announcement in a push message's custom data, or null. Only a message that says so itself is one:
     *
     *     {"announcement": {"scope": "brand", "brand": "goat", "id": "2027-01-maintenance",
     *                       "important": true, "expires": "2027-01-05T18:00:00Z", "lang": "en", "revision": 1}}
     *
     * "expires" is required: a push can arrive days late, and old news must not be read as new.
     * "revision" (0 when absent) counts corrections of the same id: raise it with every change.
     * A message for one customer or a reseller's customers, one of another brand, an expired one, or one with anything
     * missing or malformed is never kept, so it can never be read aloud.
     */
    fun parse(customData: String?, title: String?, body: String?, brand: String, now: Long): AskAiAnnouncement? {
        if (customData == null || customData.length > MAX_DATA) return null
        val a = try {
            JSONObject(customData).optJSONObject("announcement")
        } catch (e: org.json.JSONException) {
            null
        } ?: return null
        if (a.opt("scope") != "brand" || a.opt("brand") != brand) return null
        val id = (a.opt("id") as? String)?.takeIf { ID.matches(it) } ?: return null
        val text = body?.trim().orEmpty()
        val head = title?.trim().orEmpty()
        // Never cut: an announcement is read word for word or not at all.
        if (text.isEmpty() || text.length > MAX_BODY || head.length > MAX_TITLE) return null
        val expires = try {
            Instant.parse(a.opt("expires") as? String ?: return null).toEpochMilli()
        } catch (e: java.time.format.DateTimeParseException) {
            return null
        }
        if (expires <= now) return null
        return AskAiAnnouncement(
            id = id, title = head, body = text,
            language = (a.opt("lang") as? String)?.takeIf { it in ASK_AI_VOICE_LANGUAGES },
            important = a.opt("important") == true, receivedAt = now, expiresAt = minOf(expires, now + MAX_LIFE_MS),
            revision = when (val r = a.opt("revision")) { null -> 0; is Int -> r.takeIf { it >= 0 } ?: return null; else -> return null },
        )
    }

    fun valid(a: AskAiAnnouncement, now: Long): Boolean =
        now < a.expiresAt && now >= a.receivedAt - CLOCK_SLACK_MS // a clock set back must not revive old news

    /** What to read without being asked: the oldest important one this profile has not heard, outside its quiet hours. */
    fun automatic(items: List<AskAiAnnouncement>, heard: Set<String>, prefs: AskAiProfileSettings, now: Long, hour: Int): AskAiAnnouncement? =
        if (!prefs.announcements || prefs.quietHours.covers(hour)) null
        else items.filter { it.important && valid(it, now) && it.heardKey !in heard }.minByOrNull { it.receivedAt }

    fun latest(items: List<AskAiAnnouncement>, now: Long): AskAiAnnouncement? = items.filter { valid(it, now) }.maxByOrNull { it.receivedAt }

    private const val CLOCK_SLACK_MS = 10 * 60_000L
}

interface AskAiAnnouncementStore {
    val items: StateFlow<List<AskAiAnnouncement>>
    fun add(a: AskAiAnnouncement)
    fun heard(profile: AskAiProfileRef): Set<String>
    /** [key]: [AskAiAnnouncement.heardKey]. */
    fun markHeard(profile: AskAiProfileRef, key: String)
}

class InMemoryAskAiAnnouncementStore : AskAiAnnouncementStore {
    private val state = MutableStateFlow<List<AskAiAnnouncement>>(emptyList())
    private val heard = HashMap<String, Set<String>>()
    override val items: StateFlow<List<AskAiAnnouncement>> = state.asStateFlow()
    override fun add(a: AskAiAnnouncement) { state.value = kept(state.value, a) }
    override fun heard(profile: AskAiProfileRef) = heard[profile.key].orEmpty()
    override fun markHeard(profile: AskAiProfileRef, key: String) { heard[profile.key] = heard(profile) + key }

    companion object {
        /**
         * One message per id. The same one delivered twice stays as it is, with its first arrival time; a higher
         * revision, or another text or end of the same revision, replaces it; a lower revision never does.
         */
        fun kept(all: List<AskAiAnnouncement>, a: AskAiAnnouncement): List<AskAiAnnouncement> {
            val old = all.firstOrNull { it.id == a.id && it.expiresAt > a.receivedAt }
            if (old != null && (a.revision < old.revision || a.copy(receivedAt = old.receivedAt) == old)) return all
            val next = if (old?.heardKey == a.heardKey) a.copy(receivedAt = old.receivedAt) else a
            return (all.filter { it.expiresAt > a.receivedAt && it.id != a.id } + next).takeLast(AskAiAnnouncementRules.MAX_KEPT)
        }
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
                .put("important", it.important).put("received", it.receivedAt).put("expires", it.expiresAt).put("revision", it.revision))
        }
        prefs.edit().putString(ITEMS, json.toString()).apply()
        state.value = next
    }

    @Synchronized override fun heard(profile: AskAiProfileRef): Set<String> =
        prefs.getString(HEARD + profile.key, null).orEmpty().split(',').filter { it.isNotEmpty() }.toSet()

    @Synchronized override fun markHeard(profile: AskAiProfileRef, key: String) {
        val next = (heard(profile) - key).toList().takeLast(MAX_HEARD - 1) + key
        prefs.edit().putString(HEARD + profile.key, next.joinToString(",")).apply()
    }

    private fun read(): List<AskAiAnnouncement> = try {
        val json = JSONArray(prefs.getString(ITEMS, null) ?: "[]")
        (0 until json.length()).map { json.getJSONObject(it) }.map {
            AskAiAnnouncement(it.getString("id"), it.getString("title"), it.getString("body"), it.optString("lang").ifEmpty { null },
                it.getBoolean("important"), it.getLong("received"), it.getLong("expires"), it.optInt("revision"))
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

/** An automatic announcement that is starting or being read; any key ends it. */
class AskAiAnnouncing {
    private val on = MutableStateFlow(false)
    val active: StateFlow<Boolean> = on.asStateFlow()
    internal fun begin() { on.value = true }
    internal fun end() { on.value = false }

    /** A key was pressed (it still does its own job). */
    fun keyPressed(speaker: AskAiSpeaker) {
        if (!on.value) return
        on.value = false
        speaker.stop()
    }
}

/**
 * Reads important announcements by itself, for a profile that turned this on: only while the app is on screen, never
 * while Ask AI or a dialog is open ([busy]; a dialog takes the keys that would end it), once per profile. A muted TV
 * stays silent and the announcement waits.
 */
@Composable
internal fun AskAiAnnouncer(vm: AskAiViewModel, speaker: AskAiSpeaker, busy: Boolean, announcing: AskAiAnnouncing, duck: (Boolean) -> Unit) {
    val owner = LocalLifecycleOwner.current
    val app = LocalConfiguration.current.locales[0]
    val quiet = busy || !LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(vm, quiet) {
        if (quiet) return@LaunchedEffect
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            delay(SETTLE_MS) // the app, or the reply that just ended
            while (true) {
                val a = if (speaker.speaking.value) null else vm.nextAnnouncement()
                if (a != null) announce(a, vm, speaker, app, announcing, duck)
                withTimeoutOrNull(RECHECK_MS) { vm.announcementItems?.drop(1)?.first() ?: delay(RECHECK_MS) }
            }
        }
    }
}

internal suspend fun announce(a: AskAiAnnouncement, vm: AskAiViewModel, speaker: AskAiSpeaker, app: Locale, announcing: AskAiAnnouncing, duck: (Boolean) -> Unit) {
    announcing.begin() // before the voice starts: a key pressed in that moment counts too
    try {
        if (!speaker.speak(a.text, announcementLocale(a, app), announcementVoice(vm.state.value.voice.settings))) return
        val spoke = withTimeoutOrNull(START_LIMIT_MS) { combine(speaker.speaking, announcing.active) { s, on -> if (!on) false else if (s) true else null }.first { it != null } }
        // The voice did not start, or a key came before its first word: nobody heard anything, so it is tried again later.
        if (spoke != true) return vm.announcementFailed(a)
        vm.announcementHeard(a)
        duck(true)
        // A voice engine that dies says nothing: the sound comes back after the longest announcement in any case.
        withTimeoutOrNull(SPEECH_LIMIT_MS) { speaker.speaking.first { !it } }
    } finally {
        announcing.end()
        duck(false)
        speaker.stop()
    }
}

private const val SETTLE_MS = 6_000L
private const val RECHECK_MS = 30_000L
private const val START_LIMIT_MS = 10_000L
internal const val SPEECH_LIMIT_MS = 120_000L // 720 characters at a slow voice take about a minute
