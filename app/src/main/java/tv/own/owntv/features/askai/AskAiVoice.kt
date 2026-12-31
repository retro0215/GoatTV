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

/**
 * How replies are heard. Text Only says nothing; Standard Voice is this TV's own text-to-speech (free, offline);
 * Premium AI Voice is natural speech from the Ask AI service, offered only when the brand switches it on in the
 * dashboard, and replaced by Standard Voice whenever it is off, over a limit or too slow.
 */
enum class AskAiVoiceMode(val wire: String) {
    TEXT("text"),
    STANDARD("standard"),
    PREMIUM("premium");

    companion object {
        fun of(wire: String?): AskAiVoiceMode? = entries.firstOrNull { it.wire == wire }
    }
}

/** The Premium AI Voice the customer picked (the service's female or male voice). */
enum class AskAiPremiumVoice(val wire: String) {
    FEMALE("female"),
    MALE("male");

    companion object {
        fun of(wire: String?): AskAiPremiumVoice = entries.firstOrNull { it.wire == wire } ?: FEMALE
    }
}

/** The customer's choices, kept on this device only. Spoken replies are off until the customer turns them on. */
data class AskAiVoiceSettings(
    val mode: AskAiVoiceMode = AskAiVoiceMode.TEXT,
    val rate: AskAiVoiceRate = AskAiVoiceRate.NORMAL,
    /** A device voice picked for a language ("es" to a voice name); a language with no pick uses the device default. */
    val voices: Map<String, String> = emptyMap(),
    val premiumVoice: AskAiPremiumVoice = AskAiPremiumVoice.FEMALE,
    /** Holding OK during playback opens Ask AI listening (off unless the customer turns it on). */
    val holdOkShortcut: Boolean = false,
    /** Speak only with a voice installed on this TV, else not at all. Set for one text, never stored. */
    val localOnly: Boolean = false,
) {
    /** Spoken replies are on (Standard or Premium). */
    val enabled: Boolean get() = mode != AskAiVoiceMode.TEXT
}

/** One voice the device can speak with, without a network connection. */
data class AskAiVoiceOption(val name: String, val language: String, val highQuality: Boolean)

/** Speaks replies. Implementations must never throw: a voice problem only means the reply is not spoken. */
interface AskAiSpeaker {
    /** True from the moment a reply starts being spoken until it ends, is interrupted or fails. */
    val speaking: StateFlow<Boolean>

    /** Speaks [text] in [locale]; false when it cannot (no voice for the language, muted, engine missing). */
    fun speak(text: String, locale: Locale, settings: AskAiVoiceSettings): Boolean

    /** As [speak], with Premium AI Voice from [premium] when the settings ask for it (Standard Voice on any miss). */
    fun speak(text: String, locale: Locale, settings: AskAiVoiceSettings, premium: AskAiPremiumVoiceSource?): Boolean =
        speak(text, locale, settings)

    /** Starts the voice engine and loads the voice in the background, so the first reply is not late. */
    fun warmUp() = Unit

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
data class AskAiVoiceUi(
    val allowed: Boolean = false,
    val settings: AskAiVoiceSettings = AskAiVoiceSettings(),
    /** The brand offers Premium AI Voice right now (dashboard switch, caps and this TV's daily allowance). */
    val premiumAllowed: Boolean = false,
) {
    val active: Boolean get() = allowed && settings.enabled

    /** The choices as they apply now: Premium the brand does not offer is heard as Standard Voice. */
    val effective: AskAiVoiceSettings
        get() = if (settings.mode == AskAiVoiceMode.PREMIUM && !premiumAllowed) settings.copy(mode = AskAiVoiceMode.STANDARD) else settings
}

object AskAiSpeech {
    /** The brand switch on the service (dashboard → Ask AI → Capabilities → Voice). */
    const val CAPABILITY = "voice"

    /** The brand switch for Premium AI Voice (dashboard → Ask AI → Voice); the service also checks every limit. */
    const val PREMIUM_CAPABILITY = "premiumVoice"

    /**
     * Long replies are cut at a sentence end: a TV reply is a short, spoken sentence, never the screen read aloud. The
     * same as the service's default Premium limit, so a reply sent to Premium AI Voice is never refused as too long.
     */
    const val MAX_CHARS = 160

    /** At most this many titles are read after the summary ("…: Groundhog Day, Scrooged."). The rest are on screen. */
    const val MAX_TITLES = 2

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
