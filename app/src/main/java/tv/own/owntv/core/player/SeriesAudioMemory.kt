package tv.own.owntv.core.player

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.player.AudioTitleClass
import tv.own.owntv.player.AudioTrackMatcher
import tv.own.owntv.player.VodAudioTrackInfo
import java.util.Locale

/**
 * Series audio memory: the audio language a customer deliberately picks in a series is remembered for that series —
 * per profile, per playlist, per series — and preferred again on every later episode, season, resume and restart.
 *
 * Only a language (with its role: main dialogue, commentary or audio description, and a few tie-breakers) is kept,
 * never a track number: track order differs between episodes. Only a pick from the player's audio menu writes it;
 * the engines' own choices, the commentary guard, an engine handoff and this memory's own switches never do. When an
 * episode lacks the language, the usual choice stands and the memory is kept for the episodes that have it.
 */

/** Which preference applies: the profile that chose it and the series ([enginePinKey] with type "SERIES"). */
data class SeriesAudioScope(val profileId: Long, val seriesKey: String) {
    val storageKey: String get() = "$profileId|$seriesKey"

    companion object {
        fun of(profileId: Long, sourceId: Long, seriesRemoteId: String?): SeriesAudioScope? =
            enginePinKey(sourceId, "SERIES", seriesRemoteId)?.let { SeriesAudioScope(profileId, it) }
    }
}

enum class AudioRole { MAIN, COMMENTARY, AUDIO_DESCRIPTION;

    companion object {
        fun of(titleClass: AudioTitleClass): AudioRole = when (titleClass) {
            AudioTitleClass.COMMENTARY -> COMMENTARY
            AudioTitleClass.AUDIO_DESCRIPTION -> AUDIO_DESCRIPTION
            else -> MAIN
        }
    }
}

/**
 * A remembered choice. [language] is the normalized primary language ("en"); [languageTag] the picked track's own
 * tag (e.g. "en-US"), used only to prefer the same regional variant. Codec, channels and title only break ties.
 */
data class SeriesAudioPref(
    val language: String,
    val languageTag: String?,
    val role: AudioRole,
    val codecFamily: String?,
    val channels: Int?,
    val titleKey: String?,
    val updatedAt: Long,
) {
    fun toJson(): String = JSONObject().apply {
        put("l", language)
        languageTag?.let { put("t", it) }
        put("r", role.name)
        codecFamily?.let { put("c", it) }
        channels?.let { put("ch", it) }
        titleKey?.let { put("n", it) }
        put("u", updatedAt)
    }.toString()

    companion object {
        fun fromJson(raw: String?): SeriesAudioPref? = runCatching {
            val o = JSONObject(raw ?: return null)
            val language = o.optString("l").trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() } ?: return null
            SeriesAudioPref(
                language = language,
                languageTag = o.optString("t").takeIf { it.isNotBlank() },
                role = runCatching { AudioRole.valueOf(o.optString("r")) }.getOrDefault(AudioRole.MAIN),
                codecFamily = o.optString("c").takeIf { it.isNotBlank() },
                channels = if (o.has("ch")) o.optInt("ch").takeIf { it > 0 } else null,
                titleKey = o.optString("n").takeIf { it.isNotBlank() },
                updatedAt = o.optLong("u", 0L),
            )
        }.getOrNull()
    }
}

/** One audio track as both engines describe it, joined by ordinal ([VodAudioTrackInfo] + [tv.own.owntv.player.AudioCandidate]). */
data class SeriesAudioTrack(
    val index: Int,
    val engineId: Int,
    val language: String?,
    val codec: String?,
    val channels: Int?,
    val title: String?,
    val titleClass: AudioTitleClass,
    val isDefault: Boolean?,
    val playable: Boolean?,
    val selected: Boolean,
)

@androidx.media3.common.util.UnstableApi
object SeriesAudioMatch {

    fun tracksOf(infos: List<VodAudioTrackInfo>, candidates: List<tv.own.owntv.player.AudioCandidate>): List<SeriesAudioTrack> =
        candidates.map { c ->
            val info = infos.firstOrNull { it.index == c.index }
            SeriesAudioTrack(
                index = c.index, engineId = c.engineId, language = c.language ?: info?.language,
                codec = c.codec ?: info?.codec, channels = c.channels ?: info?.channels, title = c.title,
                titleClass = info?.titleClass ?: AudioTitleClass.UNKNOWN, isDefault = info?.isDefault,
                playable = info?.playable, selected = c.selected,
            )
        }

    /** What picking [track] remembers, or null when the track names no language (nothing reliable to keep). */
    fun prefOf(track: SeriesAudioTrack, now: Long): SeriesAudioPref? {
        val language = AudioTrackMatcher.normalizeLanguage(track.language) ?: return null
        return SeriesAudioPref(
            language = language,
            languageTag = track.language?.trim()?.takeIf { it.isNotEmpty() },
            role = AudioRole.of(track.titleClass),
            codecFamily = AudioTrackMatcher.codecFamily(track.codec),
            channels = track.channels?.takeIf { it > 0 },
            titleKey = AudioTrackMatcher.titleKey(track.title),
            updatedAt = now,
        )
    }

    /**
     * The track that honours [pref], or null to leave the engine's choice alone. Only playable tracks of the same
     * role qualify (a dialogue choice never lands on commentary or audio description), in the same language — by its
     * tag, or, for an untagged track only, by a title that plainly names the language. Region, codec, channel count,
     * the file's default flag and a "main" title then break ties; none of them can veto the language.
     */
    fun pick(pref: SeriesAudioPref, tracks: List<SeriesAudioTrack>): SeriesAudioTrack? {
        val sameRole = tracks.filter { it.playable != false && AudioRole.of(it.titleClass) == pref.role }
        val tagged = sameRole.filter { AudioTrackMatcher.normalizeLanguage(it.language) == pref.language }
        val fitting = tagged.ifEmpty {
            sameRole.filter { AudioTrackMatcher.normalizeLanguage(it.language) == null && titleNamesLanguage(it.title, pref.language) }
        }
        val region = regionOf(pref.languageTag)
        return fitting.sortedWith(
            compareByDescending<SeriesAudioTrack> { region != null && regionOf(it.language) == region }
                .thenByDescending { pref.codecFamily != null && AudioTrackMatcher.codecFamily(it.codec) == pref.codecFamily }
                .thenByDescending { pref.channels != null && it.channels == pref.channels }
                .thenByDescending { pref.titleKey != null && AudioTrackMatcher.titleKey(it.title) == pref.titleKey }
                .thenByDescending { it.isDefault == true }
                .thenByDescending { it.titleClass == AudioTitleClass.MAIN }
                .thenBy { it.index },
        ).firstOrNull()
    }

    /**
     * What "Use default language" switches to: what a fresh start would settle on with no series memory — a playable
     * normal (not commentary / audio description) track in the global preferred language, else the file's default,
     * else the first normal track. Null keeps the current track (nothing better qualifies).
     */
    fun defaultTrack(globalLanguage: String?, tracks: List<SeriesAudioTrack>): SeriesAudioTrack? {
        val wanted = AudioTrackMatcher.normalizeLanguage(globalLanguage)
        val normal = tracks.filter { it.playable != false && AudioRole.of(it.titleClass) == AudioRole.MAIN }
        return normal.sortedWith(
            compareByDescending<SeriesAudioTrack> { wanted != null && AudioTrackMatcher.normalizeLanguage(it.language) == wanted }
                .thenByDescending { it.isDefault == true }
                .thenByDescending { it.titleClass == AudioTitleClass.MAIN }
                .thenBy { it.index },
        ).firstOrNull()
    }

    /** mpv's `alang` for [pref]: the 2- and 3-letter codes (and the bibliographic one) so any tagging matches. */
    fun mpvLanguageList(language: String): String {
        val codes = linkedSetOf(language)
        runCatching { Locale(language).isO3Language }.getOrNull()?.takeIf { it.isNotBlank() }?.let { codes += it }
        BIBLIOGRAPHIC[language]?.let { codes += it }
        return codes.joinToString(",")
    }

    /** Whether an untagged track's [title] names [language] (its first word, in English or in the language itself). */
    fun titleNamesLanguage(title: String?, language: String): Boolean {
        val first = title?.lowercase(Locale.ROOT)?.split(Regex("[^\\p{L}]+"))?.firstOrNull { it.isNotEmpty() } ?: return false
        val locale = Locale(language)
        val names = buildSet {
            add(language)
            runCatching { locale.isO3Language }.getOrNull()?.let { add(it.lowercase(Locale.ROOT)) }
            BIBLIOGRAPHIC[language]?.let { add(it) }
            add(locale.getDisplayLanguage(Locale.ENGLISH).lowercase(Locale.ROOT))
            add(locale.getDisplayLanguage(locale).lowercase(locale))
        }.filter { it.length >= 2 }
        return first in names
    }

    private fun regionOf(tag: String?): String? =
        tag?.replace('_', '-')?.split('-')?.drop(1)?.firstOrNull { it.length == 2 || it.length == 3 }?.uppercase(Locale.ROOT)

    /** ISO 639-2/B codes MKV files often use where they differ from the /T code Locale reports. */
    private val BIBLIOGRAPHIC = mapOf(
        "fr" to "fre", "de" to "ger", "zh" to "chi", "nl" to "dut", "el" to "gre", "fa" to "per", "ro" to "rum",
        "sk" to "slo", "cs" to "cze", "hy" to "arm", "eu" to "baq", "my" to "bur", "ka" to "geo", "is" to "ice",
        "mk" to "mac", "mi" to "mao", "ms" to "may", "sq" to "alb", "bo" to "tib", "cy" to "wel",
    )
}

/** What the player's audio menu shows about the series memory: whether one applies, and which track it chose. */
data class SeriesAudioUi(val hasPreference: Boolean = false, val rememberedTrackId: Int? = null)

/**
 * The current item's series audio memory, kept by the player (one per [tv.own.owntv.player.OwnTVPlayer]).
 * [enabled] is the brand flag; off, it holds nothing and the engines behave exactly as before. Synchronized: mpv's
 * event thread and the main thread both reach it.
 */
class SeriesAudioSession(private val enabled: Boolean) {
    private var scope: SeriesAudioScope? = null
    private var pref: SeriesAudioPref? = null
    private var customerPicked = false
    /** "Use default language" was chosen for this item: nothing may bring the memory back for it. */
    private var forgotten = false
    private val applied = HashSet<String>()
    private var generation = 0L

    /** A new episode (or any new item): only a series episode carries a [scope]; movies and Live never do. */
    @Synchronized fun newItem(scope: SeriesAudioScope?, pref: SeriesAudioPref?): Long {
        this.scope = if (enabled) scope else null
        this.pref = if (this.scope != null) pref else null
        customerPicked = false
        forgotten = false
        applied.clear()
        return ++generation
    }

    /** A preference read after the item started (the file was not in memory yet). Ignored for a later item. */
    @Synchronized fun preferenceLoaded(gen: Long, loaded: SeriesAudioPref?): Boolean {
        if (gen != generation || scope == null || pref != null || customerPicked || forgotten || loaded == null) return false
        pref = loaded
        return true
    }

    @Synchronized fun scope(): SeriesAudioScope? = scope
    @Synchronized fun preference(): SeriesAudioPref? = pref
    @Synchronized fun generation(): Long = generation

    /** May the memory choose [engine]'s track for this item? Once per engine start, never after the customer picked. */
    @Synchronized fun mayApply(engine: String): Boolean = pref != null && !customerPicked && engine !in applied

    @Synchronized fun markApplied(engine: String) { applied += engine }

    /** [engine] started a fresh lifecycle for the same item (an ExoPlayer start drops earlier overrides). */
    @Synchronized fun engineStarted(engine: String) { applied -= engine }

    /**
     * The customer picked a track from the menu. [picked] is what it remembers (null: the track names no language,
     * so nothing reliable can be kept and the previous memory stays). Returns where to store it, or null.
     */
    @Synchronized fun customerPicked(picked: SeriesAudioPref?): SeriesAudioScope? {
        customerPicked = true
        val s = scope ?: return null
        if (picked == null) return null
        pref = picked
        return s
    }

    /** "Use default language": the memory no longer applies to this item. Returns the scope to forget. */
    @Synchronized fun forget(): SeriesAudioScope? {
        pref = null
        forgotten = true
        return scope
    }

    /** mpv's `alang` for the next load: the series language, else the global preference ([global]). */
    @androidx.media3.common.util.UnstableApi
    @Synchronized fun mpvLanguage(global: String): String = pref?.let { SeriesAudioMatch.mpvLanguageList(it.language) } ?: global

    /** ExoPlayer's preferred audio language for its next start. */
    @Synchronized fun exoLanguage(global: String): String = pref?.language ?: global
}

/**
 * The stored memories as a plain map (storage key -> JSON), so bounding, eviction and clean-up are pure and testable.
 * Bounded to [MAX_ENTRIES]: the least recently chosen goes first (ties by key, so the result is always the same).
 */
object SeriesAudioTable {
    const val MAX_ENTRIES = 1_000
    const val KEY_PREFIX = "sa:"

    fun keyOf(scope: SeriesAudioScope): String = KEY_PREFIX + scope.storageKey

    /** The keys to delete so that [entries] plus one new entry ([incomingKey]) stays within [max]. */
    fun evictions(entries: Map<String, SeriesAudioPref>, incomingKey: String, max: Int = MAX_ENTRIES): List<String> {
        val others = entries.filterKeys { it != incomingKey }
        val excess = others.size + 1 - max
        if (excess <= 0) return emptyList()
        return others.entries.sortedWith(compareBy<Map.Entry<String, SeriesAudioPref>> { it.value.updatedAt }.thenBy { it.key })
            .take(excess).map { it.key }
    }

    fun profileOf(key: String): Long? = key.removePrefix(KEY_PREFIX).substringBefore('|').toLongOrNull()

    /** The playlist id in the stored series key ("<profile>|<sourceId>:SERIES:<remoteId>"). */
    fun sourceOf(key: String): Long? = key.removePrefix(KEY_PREFIX).substringAfter('|', "").substringBefore(':').toLongOrNull()

    fun seriesKeyOf(key: String): String = key.removePrefix(KEY_PREFIX).substringAfter('|', "")
}

private val Context.seriesAudioStore: DataStore<Preferences> by preferencesDataStore(name = "owntv_series_audio")

/**
 * The remembered series audio, in its own small DataStore file (no database migration). The whole set (at most
 * [SeriesAudioTable.MAX_ENTRIES] short entries) is also kept in memory, so the player can read an episode's
 * preference synchronously before it prepares the stream ([peek]).
 */
class SeriesAudioPrefsStore internal constructor(
    private val store: DataStore<Preferences>,
    private val now: () -> Long = System::currentTimeMillis,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    constructor(context: Context) : this(context.seriesAudioStore)

    private val snapshot = MutableStateFlow<Map<String, SeriesAudioPref>?>(null)

    /** Every remembered series (null until the file has been read once). */
    val entries: StateFlow<Map<String, SeriesAudioPref>?> = snapshot.asStateFlow()

    init {
        scope.launch {
            store.data
                .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
                .map { decode(it) }
                .collect { snapshot.value = it }
        }
    }

    /** How many series have a remembered language (all profiles) — Settings' "Remembered series audio" chip. */
    val count: Flow<Int> = snapshot.filterNotNull().map { it.size }

    /** The preference for [scope] from memory, or null (none, or not read yet — then the engines decide as before). */
    fun peek(scope: SeriesAudioScope): SeriesAudioPref? = snapshot.value?.get(SeriesAudioTable.keyOf(scope))

    suspend fun get(scope: SeriesAudioScope): SeriesAudioPref? = snapshot.filterNotNull().first()[SeriesAudioTable.keyOf(scope)]

    /** A deliberate pick from the audio menu: remember it, dropping the least recently chosen beyond the bound. */
    suspend fun remember(scope: SeriesAudioScope, pref: SeriesAudioPref) {
        val key = SeriesAudioTable.keyOf(scope)
        runCatching {
            store.edit { prefs ->
                val current = decode(prefs)
                SeriesAudioTable.evictions(current, key).forEach { prefs.remove(stringPreferencesKey(it)) }
                prefs[stringPreferencesKey(key)] = pref.copy(updatedAt = now()).toJson()
            }
        }
    }

    /** "Use default language" in the player: forget this one series for this profile and playlist only. */
    suspend fun forget(scope: SeriesAudioScope) {
        runCatching { store.edit { it.remove(stringPreferencesKey(SeriesAudioTable.keyOf(scope))) } }
    }

    /** Settings: forget every series on every profile. The global preferred language is not touched. */
    suspend fun clearAll() {
        runCatching { store.edit { prefs -> keysOf(prefs).forEach { prefs.remove(stringPreferencesKey(it)) } } }
    }

    /** A deleted profile takes its memories with it. */
    suspend fun removeProfile(profileId: Long) = removeWhere { SeriesAudioTable.profileOf(it) == profileId }

    /** A deleted playlist takes its series' memories with it (a later playlist may reuse its id). */
    suspend fun removePlaylist(sourceId: Long) = removeWhere { SeriesAudioTable.sourceOf(it) == sourceId }

    private suspend fun removeWhere(match: (String) -> Boolean) {
        runCatching { store.edit { prefs -> keysOf(prefs).filter(match).forEach { prefs.remove(stringPreferencesKey(it)) } } }
    }

    /** Backup: the memories of [profileIds] whose playlist rides in the backup, as {p, k, v}. */
    suspend fun export(profileIds: Set<Long>, sourceIds: Set<Long>): JSONArray {
        val all = runCatching { decode(store.data.first()) }.getOrDefault(emptyMap())
        return JSONArray().apply {
            all.toSortedMap().forEach { (key, pref) ->
                val pid = SeriesAudioTable.profileOf(key) ?: return@forEach
                val sid = SeriesAudioTable.sourceOf(key) ?: return@forEach
                if (pid !in profileIds || sid !in sourceIds) return@forEach
                put(JSONObject().put("p", pid).put("k", SeriesAudioTable.seriesKeyOf(key)).put("v", pref.toJson()))
            }
        }
    }

    /** Restore: merged in (a restored entry replaces the same series' entry), bounded like any other write. */
    suspend fun import(rows: List<Pair<SeriesAudioScope, SeriesAudioPref>>) {
        if (rows.isEmpty()) return
        runCatching {
            store.edit { prefs ->
                rows.forEach { (scope, pref) ->
                    val key = SeriesAudioTable.keyOf(scope)
                    SeriesAudioTable.evictions(decode(prefs), key).forEach { prefs.remove(stringPreferencesKey(it)) }
                    prefs[stringPreferencesKey(key)] = pref.toJson()
                }
            }
        }
    }

    private fun keysOf(prefs: Preferences): List<String> =
        prefs.asMap().keys.map { it.name }.filter { it.startsWith(SeriesAudioTable.KEY_PREFIX) }

    private fun decode(prefs: Preferences): Map<String, SeriesAudioPref> =
        prefs.asMap().mapNotNull { (k, v) ->
            if (!k.name.startsWith(SeriesAudioTable.KEY_PREFIX)) return@mapNotNull null
            SeriesAudioPref.fromJson(v as? String)?.let { k.name to it }
        }.toMap()
}
