package tv.own.owntv.features.askai

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Ask AI choices and what Ask AI learned, per profile, on this device only (never sent anywhere).
 *
 * [region]: the country whose channels come first in channel searches (default United States; null = no preference).
 * [personalized]: picks use this profile's viewing on this device; off: general picks, nothing learned or recorded.
 */
data class AskAiProfileSettings(
    val region: String? = AskAiChannelRegion.US,
    val personalized: Boolean = true,
    /** Important brand announcements are read aloud by themselves. Off until this profile turns it on. */
    val announcements: Boolean = false,
    val quietHours: AskAiQuietHours = AskAiQuietHours.LATE,
)

/** A title Ask AI showed as a pick, so it is not offered again and again ([signature] as in [AskAiTitles.signature]). */
data class AskAiShownPick(val signature: String, val atMs: Long)

/** What one profile taught Ask AI: picks shown, titles said to be seen, likes and dislikes (titles and genres). */
data class AskAiLearned(
    val shown: List<AskAiShownPick> = emptyList(),
    val seen: Set<String> = emptySet(),
    val liked: Set<String> = emptySet(),
    val disliked: Set<String> = emptySet(),
    val likedGenres: Set<String> = emptySet(),
    val dislikedGenres: Set<String> = emptySet(),
)

/**
 * Keyed by profile id and the profile's creation time, so a new profile that gets a deleted profile's id never
 * inherits what that profile taught Ask AI.
 */
data class AskAiProfileRef(val id: Long, val createdAt: Long) {
    val key: String get() = "$id-$createdAt"
}

interface AskAiProfileStore {
    /** Bumped on every change, for screens that show the settings. */
    val version: StateFlow<Int>
    fun settings(profile: AskAiProfileRef): AskAiProfileSettings
    fun updateSettings(profile: AskAiProfileRef, change: (AskAiProfileSettings) -> AskAiProfileSettings)
    fun learned(profile: AskAiProfileRef): AskAiLearned
    fun updateLearned(profile: AskAiProfileRef, change: (AskAiLearned) -> AskAiLearned)
    /** "Reset what Ask AI learned": picks shown, seen, likes and dislikes. Settings and viewing history stay. */
    fun resetLearned(profile: AskAiProfileRef) = updateLearned(profile) { AskAiLearned() }

    companion object {
        const val MAX_SHOWN = 300
        const val MAX_SET = 400

        /** Keeps the newest entries within the limits. */
        fun trimmed(l: AskAiLearned): AskAiLearned = l.copy(
            shown = l.shown.sortedByDescending { it.atMs }.distinctBy { it.signature }.take(MAX_SHOWN),
            seen = l.seen.takeLastSet(MAX_SET),
            liked = l.liked.takeLastSet(MAX_SET),
            disliked = l.disliked.takeLastSet(MAX_SET),
        )

        private fun Set<String>.takeLastSet(n: Int): Set<String> = if (size <= n) this else toList().takeLast(n).toCollection(LinkedHashSet())
    }
}

class InMemoryAskAiProfileStore : AskAiProfileStore {
    private val settings = HashMap<String, AskAiProfileSettings>()
    private val learned = HashMap<String, AskAiLearned>()
    private val _version = MutableStateFlow(0)
    override val version: StateFlow<Int> = _version.asStateFlow()

    @Synchronized override fun settings(profile: AskAiProfileRef) = settings[profile.key] ?: AskAiProfileSettings()

    @Synchronized override fun updateSettings(profile: AskAiProfileRef, change: (AskAiProfileSettings) -> AskAiProfileSettings) {
        settings[profile.key] = change(settings(profile)); _version.value++
    }

    @Synchronized override fun learned(profile: AskAiProfileRef) = learned[profile.key] ?: AskAiLearned()

    @Synchronized override fun updateLearned(profile: AskAiProfileRef, change: (AskAiLearned) -> AskAiLearned) {
        learned[profile.key] = AskAiProfileStore.trimmed(change(learned(profile))); _version.value++
    }
}

/** Device preferences; titles are kept only as letter-and-digit signatures, never as watch records. */
class PrefsAskAiProfileStore(context: Context) : AskAiProfileStore {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val _version = MutableStateFlow(0)
    override val version: StateFlow<Int> = _version.asStateFlow()

    @Synchronized override fun settings(profile: AskAiProfileRef): AskAiProfileSettings {
        val k = profile.key
        val region = prefs.getString("$k.$REGION", null)
        return AskAiProfileSettings(
            region = when (region) { null -> AskAiChannelRegion.US; ANY -> null; else -> region },
            personalized = prefs.getBoolean("$k.$PERSONAL", true),
            announcements = prefs.getBoolean("$k.$ANNOUNCE", false),
            quietHours = AskAiQuietHours.of(prefs.getString("$k.$QUIET", null)),
        )
    }

    @Synchronized override fun updateSettings(profile: AskAiProfileRef, change: (AskAiProfileSettings) -> AskAiProfileSettings) {
        val next = change(settings(profile))
        val k = profile.key
        prefs.edit().putString("$k.$REGION", next.region ?: ANY).putBoolean("$k.$PERSONAL", next.personalized)
            .putBoolean("$k.$ANNOUNCE", next.announcements).putString("$k.$QUIET", next.quietHours.wire).apply()
        _version.value++
    }

    @Synchronized override fun learned(profile: AskAiProfileRef): AskAiLearned {
        val k = profile.key
        return AskAiLearned(
            shown = prefs.getString("$k.$SHOWN", null).orEmpty().split(SEP).mapNotNull { e ->
                val p = e.split('@')
                val at = p.getOrNull(1)?.toLongOrNull()
                if (p.size == 2 && p[0].isNotEmpty() && at != null) AskAiShownPick(p[0], at) else null
            },
            seen = set("$k.$SEEN"),
            liked = set("$k.$LIKED"),
            disliked = set("$k.$DISLIKED"),
            likedGenres = set("$k.$LIKED_GENRES"),
            dislikedGenres = set("$k.$DISLIKED_GENRES"),
        )
    }

    @Synchronized override fun updateLearned(profile: AskAiProfileRef, change: (AskAiLearned) -> AskAiLearned) {
        val next = AskAiProfileStore.trimmed(change(learned(profile)))
        val k = profile.key
        prefs.edit()
            .putString("$k.$SHOWN", next.shown.joinToString(SEP) { "${clean(it.signature)}@${it.atMs}" })
            .putString("$k.$SEEN", next.seen.joinToString(SEP, transform = ::clean))
            .putString("$k.$LIKED", next.liked.joinToString(SEP, transform = ::clean))
            .putString("$k.$DISLIKED", next.disliked.joinToString(SEP, transform = ::clean))
            .putString("$k.$LIKED_GENRES", next.likedGenres.joinToString(SEP, transform = ::clean))
            .putString("$k.$DISLIKED_GENRES", next.dislikedGenres.joinToString(SEP, transform = ::clean))
            .apply()
        _version.value++
    }

    private fun set(key: String): Set<String> =
        prefs.getString(key, null).orEmpty().split(SEP).filter { it.isNotEmpty() }.toCollection(LinkedHashSet())

    private fun clean(s: String) = s.filter { it.isLetterOrDigit() || it == '-' }

    private companion object {
        const val FILE = "ask_ai_profiles"
        const val REGION = "region"
        const val ANY = "any"
        const val PERSONAL = "personalized"
        const val ANNOUNCE = "announcements"
        const val QUIET = "quiet_hours"
        const val SHOWN = "shown"
        const val SEEN = "seen"
        const val LIKED = "liked"
        const val DISLIKED = "disliked"
        const val LIKED_GENRES = "liked_genres"
        const val DISLIKED_GENRES = "disliked_genres"
        const val SEP = ","
    }
}
