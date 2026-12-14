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
