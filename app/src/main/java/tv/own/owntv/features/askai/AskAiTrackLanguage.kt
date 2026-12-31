package tv.own.owntv.features.askai

import tv.own.owntv.player.TrackOption
import java.text.Normalizer
import java.util.Locale

/**
 * Finds the audio or subtitle track for a language asked for by voice ("Spanish audio", "sous-titres français").
 *
 * Streams describe languages in three ways, all seen on the onn: an ISO code in the track's language field ("spa",
 * "es", "es-419"; bibliographic codes such as "fre" or "ger" as often as "fra"/"deu"), a code or name inside the label
 * ("AC3-GER", "Español", "Latino"), or nothing at all ("Subtitle 2", "FORCED"). The first two are matched here; a track
 * that says nothing is never guessed — the customer picks it from the list instead.
 */
object AskAiTrackLanguage {
    /** Two-letter code → every spelling a stream may use for it (ISO 639-1, 639-2/T, 639-2/B and common names). */
    private val SPELLINGS: Map<String, Set<String>> = mapOf(
        "en" to setOf("en", "eng", "english", "ingles", "anglais", "inglese", "englisch"),
        "es" to setOf("es", "spa", "esp", "spanish", "espanol", "castellano", "latino", "latin american", "espagnol", "spagnolo", "spanisch"),
        "fr" to setOf("fr", "fra", "fre", "french", "francais", "frances", "franzosisch", "francese", "vf", "vff", "vfq"),
        "de" to setOf("de", "deu", "ger", "german", "deutsch", "aleman", "allemand", "tedesco"),
        "it" to setOf("it", "ita", "italian", "italiano", "italien"),
        "pt" to setOf("pt", "por", "portuguese", "portugues", "portugais", "brazilian", "brasileiro"),
        "nl" to setOf("nl", "nld", "dut", "dutch", "nederlands", "neerlandais"),
        "ar" to setOf("ar", "ara", "arabic", "arabe"),
        "zh" to setOf("zh", "zho", "chi", "chinese", "mandarin", "cantonese", "chino", "chinois"),
        "ja" to setOf("ja", "jpn", "japanese", "japones", "japonais"),
        "ko" to setOf("ko", "kor", "korean", "coreano", "coreen"),
        "ru" to setOf("ru", "rus", "russian", "ruso", "russe"),
        "hi" to setOf("hi", "hin", "hindi"),
        "pl" to setOf("pl", "pol", "polish", "polski", "polaco", "polonais"),
        "tr" to setOf("tr", "tur", "turkish", "turco", "turc"),
        "el" to setOf("el", "ell", "gre", "greek", "griego", "grec"),
        "cs" to setOf("cs", "ces", "cze", "czech", "checo", "tcheque"),
        "ro" to setOf("ro", "ron", "rum", "romanian", "rumano", "roumain"),
        "sv" to setOf("sv", "swe", "swedish", "sueco", "suedois"),
        "fa" to setOf("fa", "fas", "per", "persian", "farsi"),
    )

    /** Codes that are also ordinary words in labels; they only count as a whole label token, never inside a name. */
    private val UNDETERMINED = setOf("und", "unk", "mis", "mul", "zxx", "qaa")

    /** The language's two-letter code for any spelling ("fre" → "fr"), or null. */
    fun codeOf(spelling: String?): String? {
        val s = normalize(spelling ?: return null).substringBefore('-').trim()
        if (s.isBlank() || s in UNDETERMINED) return null
        return SPELLINGS.entries.firstOrNull { s in it.value }?.key
    }

    /** Whether [track] is in [language] (a two-letter code, as the command router gives it). */
    fun matches(track: TrackOption, language: String): Boolean {
        val want = codeOf(language) ?: language.lowercase(Locale.ROOT)
        val fromField = codeOf(track.lang)
        if (fromField != null) return fromField == want
        return labelLanguages(track.label).contains(want)
    }

    /** Whether the stream says nothing about this track's language (no usable code and no language in its label). */
    fun saysNothing(track: TrackOption): Boolean = codeOf(track.lang) == null && labelLanguages(track.label).isEmpty()

    /** The first track in [language], the one playing first. */
    fun find(tracks: List<TrackOption>, language: String?): TrackOption? {
        if (language.isNullOrBlank()) return null
        return tracks.firstOrNull { it.selected && matches(it, language) } ?: tracks.firstOrNull { matches(it, language) }
    }

    /**
     * The tracks to offer when [language] was not found but the stream does not say what some tracks are: every track,
     * so the customer can pick by ear. Empty when every track names its language (then the language really is missing).
     */
    fun toPick(tracks: List<TrackOption>, language: String?): List<TrackOption> {
        if (tracks.size < 2 || find(tracks, language) != null) return emptyList()
        return if (tracks.any(::saysNothing)) tracks else emptyList()
    }

    private fun labelLanguages(label: String): Set<String> {
        val tokens = normalize(label).split(Regex("[^a-z]+")).filter { it.isNotBlank() }
        val joined = tokens.joinToString(" ")
        return SPELLINGS.filter { (_, spellings) ->
            spellings.any { sp -> if (' ' in sp) joined.contains(sp) else sp in tokens && (sp.length > 2 || tokens.size <= 3) }
        }.keys
    }

    private fun normalize(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "").lowercase(Locale.ROOT)
}
