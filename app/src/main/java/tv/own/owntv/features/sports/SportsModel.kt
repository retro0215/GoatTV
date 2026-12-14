package tv.own.owntv.features.sports

import androidx.annotation.StringRes
import tv.own.owntv.R
import tv.own.owntv.core.database.entity.ChannelEntity

enum class SportsSection(@param:StringRes val labelRes: Int, val sortOrder: Int) {
    NFL(R.string.sports_section_nfl, 1),
    NBA(R.string.sports_section_nba, 2),
    MLB(R.string.sports_section_mlb, 3),
    NHL(R.string.sports_section_nhl, 4),
    NCAAF(R.string.sports_section_ncaaf, 5),
    NCAAB(R.string.sports_section_ncaab, 6),
    WNBA(R.string.sports_section_wnba, 7),
    SOCCER(R.string.sports_section_soccer, 8),
    BOXING_MMA(R.string.sports_section_boxing_mma, 9),
    PPV_SPECIAL(R.string.sports_section_ppv_special, 10)
}

data class SportsSectionData(
    val section: SportsSection,
    val channels: List<ChannelEntity>
)

fun matchSportsSection(name: String): SportsSection? {
    val upper = name.uppercase()
    val clean = upper.replace(Regex("[^A-Z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()

    // 1. WNBA (before NBA)
    if ("WNBA" in clean || "W N B A" in clean) return SportsSection.WNBA

    // 2. NCAAF / College Football (before NFL / generic football)
    if ("NCAAF" in clean || "NCAA FOOTBALL" in clean || "COLLEGE FOOTBALL" in clean || hasWord(clean, "CFB")) {
        return SportsSection.NCAAF
    }

    // 3. NCAAB / College Basketball (before NBA)
    if ("NCAAB" in clean || "NCAA BASKETBALL" in clean || "COLLEGE BASKETBALL" in clean || hasWord(clean, "CBB")) {
        return SportsSection.NCAAB
    }

    // 4. NFL
    if ("NFL" in clean || "SUNDAY TICKET" in clean || "NFL GAME PASS" in clean || "NFL PACKAGE" in clean) {
        if (!("NCAAF" in clean || "NCAA" in clean || "COLLEGE" in clean)) {
            return SportsSection.NFL
        }
    }

    // 5. NBA
    if ("NBA" in clean || "LEAGUE PASS" in clean) {
        if (!("WNBA" in clean || "NCAAB" in clean || "NCAA" in clean || "COLLEGE" in clean)) {
            return SportsSection.NBA
        }
    }

    // 6. MLB
    if ("MLB" in clean || "EXTRA INNINGS" in clean) {
        return SportsSection.MLB
    }

    // 7. NHL
    if ("NHL" in clean) {
        return SportsSection.NHL
    }

    // 8. SOCCER
    if ("SOCCER" in clean || "EPL" in clean || "PREMIER LEAGUE" in clean || "CHAMPIONS LEAGUE" in clean || "MLS" in clean || "LA LIGA" in clean || "SERIE A" in clean || "BUNDESLIGA" in clean || "LIGUE 1" in clean) {
        return SportsSection.SOCCER
    }
    if ("FOOTBALL" in clean && !("NFL" in clean || "NCAA" in clean || "COLLEGE" in clean || hasWord(clean, "CFB") || "AMERICAN" in clean)) {
        return SportsSection.SOCCER
    }

    // 9. BOXING / MMA
    if ("BOXING" in clean || "MMA" in clean || "UFC" in clean || "PFL" in clean || "BELLATOR" in clean) {
        return SportsSection.BOXING_MMA
    }

    // 10. PPV & SPECIAL EVENTS
    if ("PPV" in clean || "PAY PER VIEW" in clean || "PAY-PER-VIEW" in clean || "SPECIAL EVENT" in clean || "SPECIAL EVENTS" in clean) {
        return SportsSection.PPV_SPECIAL
    }

    return null
}

/** [word] as a whole word of the cleaned (A-Z, 0-9, single spaces) name: "CFB" never matches inside another word. */
private fun hasWord(clean: String, word: String): Boolean = clean.split(' ').any { it == word }

/** Separators a provider uses to name several leagues in one category ("NFL & NCAAF Multi Screen", "NBA / WNBA"). */
private val LEAGUE_SEPARATOR = Regex("\\s*(?:&|/|\\+|,|\\bAND\\b)\\s*", RegexOption.IGNORE_CASE)

/**
 * Every Sports section a category name names, in name order. A mixed provider category ("NFL & NCAAF Multi Screen 🏈",
 * 13 Dec 2026 capture: 20 NFL multi-screen channels) names two leagues; [matchSportsSection] alone stops at its first
 * rule (NCAAF before NFL), which filed every NFL channel on the NCAAF shelf. One section for an ordinary name.
 */
fun matchSportsSections(name: String): List<SportsSection> {
    val parts = name.split(LEAGUE_SEPARATOR).mapNotNull { matchSportsSection(it) }.distinct()
    return if (parts.size > 1) parts else listOfNotNull(matchSportsSection(name))
}

/**
 * Placeholder channels on the league shelves (owner 14 Dec 2026). Providers keep numbered event channels that carry
 * nothing between events and say so in the name: "Disney+ Events 432: NO EVENT", "MAX UK 33: NO EVENT", "LOI GAME 07:
 * NO EVENT" (2026-10-01 provider capture), also "NO GAME" / "OFFLINE". The same channel names its event when it has one
 * ("Disney+ Events 189: Cincinnati Reds vs. Milwaukee Brewers @ Sep 12 6:00PM ET"), so the rule is a pure function of
 * what the channel says now and the channel comes back by itself.
 *
 * Conservative by construction:
 *  - only an explicit marker hides a channel ([MARKER]: NO EVENT(S), NO GAME(S), NO MATCH(ES), NO LIVE EVENT, OFFLINE);
 *    "no current programme" or an unknown name never does;
 *  - event information wins over a marker: teams ("vs", "v", "@") or a time in the name, or a current / upcoming guide
 *    programme that is not itself a placeholder, keeps the channel (an upcoming broadcast is never hidden because its
 *    event has not started);
 *  - a channel whose name says nothing either way is hidden only when it HAS guide programmes now / ahead and every
 *    one of them is a placeholder.
 * League shelves only: Live TV lists are never filtered by this.
 */
object SportsChannelPlaceholder {
    private val MARKER = Regex("\\b(?:NO (?:LIVE )?(?:EVENTS?|GAMES?|MATCH(?:ES)?)|OFFLINE)\\b")
    private val TEAMS = Regex("\\s(?:VS?\\.?|@)\\s")
    private val TIME = Regex("\\b\\d{1,2}:\\d{2}\\b|\\b\\d{1,2}\\s?(?:AM|PM)\\b")

    /** [text] names an event: two sides ("vs", "v", "@") or a time of day. */
    fun hasEventInfo(text: String): Boolean {
        val upper = " " + text.uppercase() + " "
        return TEAMS.containsMatchIn(upper) || TIME.containsMatchIn(upper)
    }

    /** [text] carries an explicit placeholder marker and no event information. */
    fun isPlaceholderText(text: String): Boolean {
        val clean = text.uppercase().replace(Regex("[^A-Z0-9:@ ]"), " ").replace(Regex("\\s+"), " ")
        return MARKER.containsMatchIn(clean) && !hasEventInfo(text)
    }

    /**
     * True when the channel is a placeholder to keep off the league shelves now. [guideTitles]: its current and upcoming
     * guide programme titles (empty when it has no guide).
     */
    fun isPlaceholder(name: String, guideTitles: List<String> = emptyList()): Boolean {
        if (hasEventInfo(name)) return false
        val guide = guideTitles.filter { it.isNotBlank() }
        val guideNamesSomething = guide.any { !isPlaceholderText(it) }
        if (isPlaceholderText(name)) return !guideNamesSomething
        return guide.isNotEmpty() && !guideNamesSomething
    }

    /** [rows] without placeholder channels; a shelf left empty is dropped. */
    fun filter(rows: List<SportsSectionData>, guideTitles: (ChannelEntity) -> List<String> = { emptyList() }): List<SportsSectionData> =
        rows.mapNotNull { s ->
            val kept = s.channels.filterNot { isPlaceholder(it.name, guideTitles(it)) }
            when {
                kept.isEmpty() -> null
                kept.size == s.channels.size -> s
                else -> s.copy(channels = kept)
            }
        }
}
