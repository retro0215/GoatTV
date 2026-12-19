package tv.own.owntv.features.askai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Ask AI 2.0 Phase 2: spoken replies with the device's own text-to-speech (free, no network, nothing sent anywhere).
 * Everything here is free of Android so it is tested directly; [AndroidAskAiSpeaker] does the speaking.
 */
enum class AskAiVoiceRate(val factor: Float, val wire: String) {
    SLOWER(0.85f, "slower"),
    NORMAL(1.0f, "normal"),
    FASTER(1.2f, "faster");

    companion object {
        fun of(wire: String?): AskAiVoiceRate = entries.firstOrNull { it.wire == wire } ?: NORMAL
    }
}

/** The customer's choices, kept on this device only. Spoken replies are off until the customer turns them on. */
data class AskAiVoiceSettings(
    val enabled: Boolean = false,
    val rate: AskAiVoiceRate = AskAiVoiceRate.NORMAL,
    /** A device voice picked for a language ("es" to a voice name); a language with no pick uses the device default. */
    val voices: Map<String, String> = emptyMap(),
)

/** One voice the device can speak with, without a network connection. */
data class AskAiVoiceOption(val name: String, val language: String, val highQuality: Boolean)

/** Speaks replies. Implementations must never throw: a voice problem only means the reply is not spoken. */
interface AskAiSpeaker {
    /** True from the moment a reply starts being spoken until it ends, is interrupted or fails. */
    val speaking: StateFlow<Boolean>

    /** Speaks [text] in [locale]; false when it cannot (no voice for the language, muted, engine missing). */
    fun speak(text: String, locale: Locale, settings: AskAiVoiceSettings): Boolean

    /** Stops speaking at once (any remote key, Back, a new question, leaving Ask AI). */
    fun stop()

    /** Voices installed on this device for [language] ("en", "es", "fr"), best first. */
    suspend fun voices(language: String): List<AskAiVoiceOption>

    fun release()
}

/** Builds without a speech engine, and tests. */
object SilentAskAiSpeaker : AskAiSpeaker {
    override val speaking: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
    override fun speak(text: String, locale: Locale, settings: AskAiVoiceSettings) = false
    override fun stop() = Unit
    override suspend fun voices(language: String): List<AskAiVoiceOption> = emptyList()
    override fun release() = Unit
}

/** Where the voice choices live (device preferences; an in-memory one for tests). */
interface AskAiVoiceStore {
    val settings: StateFlow<AskAiVoiceSettings>
    fun update(change: (AskAiVoiceSettings) -> AskAiVoiceSettings)
}

class InMemoryAskAiVoiceStore(initial: AskAiVoiceSettings = AskAiVoiceSettings()) : AskAiVoiceStore {
    private val state = MutableStateFlow(initial)
    override val settings: StateFlow<AskAiVoiceSettings> = state.asStateFlow()
    override fun update(change: (AskAiVoiceSettings) -> AskAiVoiceSettings) { state.value = change(state.value) }
}

/** What the screen needs to know about voice: whether the brand allows it and the customer's choices. */
data class AskAiVoiceUi(val allowed: Boolean = false, val settings: AskAiVoiceSettings = AskAiVoiceSettings()) {
    val active: Boolean get() = allowed && settings.enabled
}

object AskAiSpeech {
    /** The brand switch on the service (dashboard → Ask AI → Capabilities → Voice). */
    const val CAPABILITY = "voice"

    /** Long replies are cut at a sentence end: a TV reply is a sentence or two, never an article read aloud. */
    const val MAX_CHARS = 420

    /** At most this many titles are read after the summary ("…: Groundhog Day, Scrooged and Stripes."). */
    const val MAX_TITLES = 3

    /**
     * The words spoken for a reply: the sentence the screen shows, then the first titles, cleaned of what a voice
     * should not read (web addresses, list markers, symbols) and kept short.
     */
    fun spokenText(summary: String, titles: List<String> = emptyList(), details: String? = null): String {
        val parts = mutableListOf(clean(summary))
        val names = titles.map(::clean).filter { it.isNotBlank() }.distinct().take(MAX_TITLES)
        if (names.isNotEmpty()) parts += names.joinToString(", ") + "."
        if (!details.isNullOrBlank()) parts += clean(details)
        return shorten(parts.filter { it.isNotBlank() }.joinToString(" ").replace(Regex("\\s+"), " ").trim())
    }

    internal fun clean(text: String): String = text
        .replace(Regex("https?://\\S+|www\\.\\S+"), "")
        .replace(Regex("(?m)^\\s*(?:[-*•·]|\\d+[.)])\\s+"), "")
        .replace(Regex("[*_#`>|~\\[\\]{}<>]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    internal fun shorten(text: String): String {
        if (text.length <= MAX_CHARS) return text
        val cut = text.take(MAX_CHARS)
        val end = maxOf(cut.lastIndexOf(". "), cut.lastIndexOf("! "), cut.lastIndexOf("? "))
        return if (end >= MAX_CHARS / 3) cut.take(end + 1) else cut.substringBeforeLast(' ') + "…"
    }

    /**
     * The language to speak [text] in. A reply written by the assistant in the customer's language (a Spanish question
     * gets Spanish picks even when the app is in English) is spoken in that language; otherwise the app's language.
     */
    fun localeFor(text: String, appLocale: Locale): Locale {
        val words = Regex("[\\p{L}']+").findAll(text.lowercase(Locale.ROOT)).map { it.value }.toList()
        if (words.size < 3) return appLocale
        val scores = MARKERS.mapValues { (_, set) -> words.count { it in set } }
        val (best, score) = scores.maxBy { it.value }
        val second = scores.filterKeys { it != best }.values.maxOrNull() ?: 0
        return if (score >= 2 && score > second) {
            if (best == appLocale.language) appLocale else Locale(best)
        } else {
            appLocale
        }
    }

    /** Whether a new reply may be spoken: the brand allows it, the customer turned it on and the TV is not muted. */
    fun mayStart(voice: AskAiVoiceUi, muted: Boolean): Boolean = voice.active && !muted

    /** Short, common words of each language, enough to tell a reply's language apart (not a translation). */
    private val MARKERS: Map<String, Set<String>> = mapOf(
        "en" to "the is are you your here from for this what and in it with of to",
        "es" to "el la los las es son tu aquí de para esta este qué y con una un en que",
        "fr" to "le la les est sont vous votre voici de pour cette ce et avec une un du des qui",
    ).mapValues { (_, words) -> words.split(' ').toSet() }
}
