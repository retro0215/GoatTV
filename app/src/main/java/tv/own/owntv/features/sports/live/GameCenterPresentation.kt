package tv.own.owntv.features.sports.live

import androidx.compose.runtime.Immutable

/**
 * What the Game Center preview renders for one event (pure, unit-tested). The matchup comes from
 * the event alone, so it is ready the instant a card is focused; stats/leaders join only when the
 * detail for THIS event has arrived. The preview is a glance, not a box score: at most
 * [MAX_TEAM_STATS] comparisons and [MAX_LEADERS] leaders.
 */
@Immutable
data class GameCenterPreview(
    val eventId: String,
    val kind: SportsVisualKind,
    val phase: GameCenterPhase,
    val layout: GameCenterLayout,
    /** Live clock line parts ("3rd", "4:32" / "Top 7th" / "72'"); empty when unknown. */
    val clockParts: List<String>,
    /** Baseball outs/count/bases, only when the detail states them. */
    val situation: GameCenterLiveSituation?,
    /** Football: the side with the ball and down & distance, only when stated (live only). */
    val possession: GameCenterSide?,
    val downDistance: String?,
    /** Most recent play, only when stated (live only). */
    val lastPlay: String?,
    val teamStats: List<GameCenterTeamStat>,
    val leaders: List<GameCenterLeader>,
    /** Fight layout: the bout to feature (main event). */
    val bout: SportsBout?,
    /** True while the focused event's detail is still loading (the matchup is already shown). */
    val detailPending: Boolean,
    val stale: Boolean,
    /** Compact period row for the glance (live / final team games with at most [MAX_PREVIEW_PERIODS] columns). */
    val lineScore: GameCenterLineScore? = null,
    /** Overall records under the team names, each only when stated. */
    val awayRecord: String? = null,
    val homeRecord: String? = null,
    /** Upcoming team games: probable starters as stated (MLB pitchers, NHL goalies); empty otherwise. */
    val probables: List<GameCenterProbable> = emptyList(),
    /** The event's venue, else the detail's `gameInfo` venue; null when neither states one. */
    val venue: String? = null,
) {
    val hasStats: Boolean get() = teamStats.isNotEmpty()
    val hasLeaders: Boolean get() = leaders.isNotEmpty()

    /** No stats to show: the right side shows kickoff / venue / broadcast instead of an empty table. */
    val showsInfoPanel: Boolean get() = !hasStats && !hasLeaders
}

enum class GameCenterPhase { UPCOMING, LIVE, FINAL, INTERRUPTED }

enum class GameCenterLayout { MATCHUP, FIGHT, HEADLINE }

internal object GameCenterPresentation {

    const val MAX_TEAM_STATS = 3
    const val MAX_LEADERS = 3

    fun phase(event: SportsEvent): GameCenterPhase = when (event.status) {
        SportsEventStatus.LIVE, SportsEventStatus.DELAYED -> GameCenterPhase.LIVE
        SportsEventStatus.FINAL -> GameCenterPhase.FINAL
        SportsEventStatus.POSTPONED, SportsEventStatus.CANCELED -> GameCenterPhase.INTERRUPTED
        SportsEventStatus.SCHEDULED, SportsEventStatus.UNKNOWN -> GameCenterPhase.UPCOMING
    }

    fun preview(event: SportsEvent, league: SportsLeague?, detailState: GameCenterDetailState): GameCenterPreview {
        val phase = phase(event)
        val layout = when {
            SportsEventPresentation.isFightCard(event, league) -> GameCenterLayout.FIGHT
            event.isTeamEvent -> GameCenterLayout.MATCHUP
            else -> GameCenterLayout.HEADLINE
        }
        // Only this event's detail counts: a response for the previously focused card is never shown.
        val detail = (detailState as? GameCenterDetailState.Ready)?.detail?.takeIf { it.eventId == event.id }
        // A game that hasn't started has nothing to compare — no "0 — 0" tables, no empty leaders.
        val showsGameData = phase == GameCenterPhase.LIVE || phase == GameCenterPhase.FINAL
        val lineScore = detail?.lineScore?.takeIf { showsGameData && layout == GameCenterLayout.MATCHUP && it.labels.size <= MAX_PREVIEW_PERIODS }
        // With the period row on top, one comparison fewer keeps the pane's height.
        val teamStats = if (showsGameData && layout == GameCenterLayout.MATCHUP) {
            visibleTeamStats(detail?.teamStats.orEmpty(), league?.sport).take(if (lineScore != null) MAX_TEAM_STATS - 1 else MAX_TEAM_STATS)
        } else emptyList()
        val leaders = if (showsGameData && layout == GameCenterLayout.MATCHUP) visibleLeaders(detail?.leaders.orEmpty()) else emptyList()
        return GameCenterPreview(
            eventId = event.id,
            kind = SportsEventPresentation.visualKind(league, event.leagueId),
            phase = phase,
            layout = layout,
            clockParts = if (phase == GameCenterPhase.LIVE) clockParts(event, detail?.live) else emptyList(),
            situation = detail?.live?.takeIf { phase == GameCenterPhase.LIVE && (it.outs != null || it.hasBaseballCount || it.hasBases) },
            possession = detail?.live?.possession?.takeIf { phase == GameCenterPhase.LIVE && layout == GameCenterLayout.MATCHUP },
            downDistance = detail?.live?.downDistance?.trim()?.takeIf { phase == GameCenterPhase.LIVE && it.isNotEmpty() },
            lastPlay = detail?.live?.lastPlay?.trim()?.takeIf { phase == GameCenterPhase.LIVE && it.isNotEmpty() },
            teamStats = teamStats,
            leaders = leaders,
            bout = if (layout == GameCenterLayout.FIGHT) event.fight?.mainEvent else null,
            detailPending = detailState is GameCenterDetailState.Pending && detailState.eventId == event.id,
            stale = detail?.stale == true,
            lineScore = lineScore?.takeIf { teamStats.isNotEmpty() }, // shown in the stats column only
            awayRecord = record(detail?.awayRecord, event.away).takeIf { layout == GameCenterLayout.MATCHUP },
            homeRecord = record(detail?.homeRecord, event.home).takeIf { layout == GameCenterLayout.MATCHUP },
            probables = detail?.probables.orEmpty().takeIf { phase == GameCenterPhase.UPCOMING && layout == GameCenterLayout.MATCHUP }.orEmpty(),
            venue = venue(event, detail),
        )
    }

    /** The detail's record, else the card's own (device scoreboard); null when neither states one. */
    fun record(fromDetail: String?, team: SportsTeam?): String? =
        fromDetail?.takeIf { it.isNotBlank() } ?: team?.record?.takeIf { it.isNotBlank() }

    /** The event's venue, else the Game Center `gameInfo` venue (same game); null when neither states one. */
    fun venue(event: SportsEvent, detail: GameCenterDetail?): String? =
        event.venueName?.takeIf { it.isNotBlank() } ?: detail?.takeIf { it.eventId == event.id }?.gameInfo?.venue

    /** Officials as one line ("A, B, C"); null when none are stated. */
    fun officialsLine(info: GameCenterGameInfo?): String? = info?.officials?.takeIf { it.isNotEmpty() }?.joinToString(", ")

    /** Probables grouped by role, in stated order (away before home within a role). */
    fun probablesByRole(probables: List<GameCenterProbable>): List<Pair<String, List<GameCenterProbable>>> =
        probables.groupBy { it.label }.map { (label, list) -> label to list.sortedBy { it.side.ordinal } }

    /** At most this many stat columns per box-score table fit the Game stats panel on a TV. */
    const val MAX_BOX_COLUMNS = 14

    /** Column headers kept first when a group has more columns than fit (hockey skaters list ~21). */
    private val PREFERRED_BOX_COLUMNS = listOf(
        "MIN", "PTS", "FG", "3PT", "FT", "REB", "AST", "STL", "BLK", "TO", "PF", "+/-",
        "G", "A", "S", "SOG", "SM", "TOI", "PIM", "HT", "BS", "FO%", "SA", "GA", "SV", "SV%",
        "C/ATT", "YDS", "AVG", "TD", "INT", "CAR", "REC", "LONG",
        "H-AB", "AB", "R", "H", "RBI", "HR", "BB", "K", "IP", "ER", "PC-ST",
    )

    /**
     * Which of a box-score group's columns to show, in their own order: all when they fit, otherwise the
     * sport's key columns first (by header), then the rest, up to [MAX_BOX_COLUMNS].
     */
    fun boxColumns(columns: List<String>): List<Int> {
        if (columns.size <= MAX_BOX_COLUMNS) return columns.indices.toList()
        val preferred = columns.indices.filter { columns[it] in PREFERRED_BOX_COLUMNS }
        val chosen = (preferred + columns.indices.filterNot { it in preferred }).take(MAX_BOX_COLUMNS).toSet()
        return columns.indices.filter { it in chosen }
    }

    /** Rows worth a line: players with a stat line (a did-not-play row has none, and nothing is filled in). */
    fun boxRows(group: GameCenterPlayerGroup): List<GameCenterPlayerRow> =
        group.rows.filter { r -> r.values.size == group.columns.size && r.values.any { it.isNotBlank() } }

    /** The preview's period row fits basketball, football and hockey (with overtimes); baseball shows R-H-E stats. */
    const val MAX_PREVIEW_PERIODS = 6

    /** Game Details' "Game stats" is offered when the detail has a period table, a box score or scoring plays. */
    fun hasGameStats(detail: GameCenterDetail?): Boolean =
        detail != null && detail.availability == GameCenterAvailability.AVAILABLE &&
            (detail.lineScore != null || detail.playerGroups.any { boxRows(it).isNotEmpty() } || detail.scoring.isNotEmpty() ||
                fullTeamStats(detail.teamStats).isNotEmpty() || visibleLeaders(detail.leaders, Int.MAX_VALUE).isNotEmpty())

    /** Game stats' Team tab: every comparison with a label and at least one stated value, in backend order. */
    fun fullTeamStats(stats: List<GameCenterTeamStat>): List<GameCenterTeamStat> =
        stats.filter { (it.label.isNotBlank() || it.labelRes != null) && (!it.away.isNullOrBlank() || !it.home.isNullOrBlank()) }

    /**
     * The glance comparisons per sport, by GoatTV stat key, where the backend's full order (most useful
     * first for Game Details) isn't the best 3-row glance; any sport/key not listed follows backend order.
     */
    private val PREVIEW_STAT_KEYS: Map<String, List<String>> = mapOf(
        "basketball" to listOf("fieldGoalPct", "rebounds", "assists"),
        "hockey" to listOf("shots", "powerPlay", "faceoffPct"),
        "baseball" to listOf("hits", "errors", "homeRuns"),
        "soccer" to listOf("possession", "shots", "shotsOnTarget"),
    )

    /**
     * Up to [MAX_TEAM_STATS] comparison rows: the sport's preferred keys first, then backend order.
     * A row needs BOTH values — a one-sided comparison would need a placeholder, which looks like data.
     */
    fun visibleTeamStats(stats: List<GameCenterTeamStat>, sport: String? = null): List<GameCenterTeamStat> {
        val usable = stats.filter { it.label.isNotBlank() && !it.away.isNullOrBlank() && !it.home.isNullOrBlank() }
        val preferred = PREVIEW_STAT_KEYS[sport].orEmpty().mapNotNull { key -> usable.firstOrNull { it.key == key } }
        return (preferred + usable.filterNot { it in preferred }).take(MAX_TEAM_STATS)
    }

    /** First [MAX_LEADERS] leaders with a name and a stat line (a value and/or a summary). */
    fun visibleLeaders(leaders: List<GameCenterLeader>, max: Int = MAX_LEADERS): List<GameCenterLeader> =
        leaders.filter { it.athleteName.isNotBlank() && it.label.isNotBlank() && it.statParts.isNotEmpty() }.take(max)

    /**
     * Detail period/clock when the Game Center supplies them, otherwise the event's own status
     * detail ("Q3 4:12", "72'"). Halftime is rendered by the status chip, never duplicated here.
     */
    fun clockParts(event: SportsEvent, live: GameCenterLiveSituation?): List<String> {
        val fromDetail = listOfNotNull(live?.periodLabel?.trim()?.takeIf { it.isNotEmpty() }, live?.clock?.trim()?.takeIf { it.isNotEmpty() })
        if (fromDetail.isNotEmpty()) return fromDetail
        val status = SportsEventPresentation.status(event)
        return listOfNotNull((status as? SportsEventPresentation.Status.Live)?.detail)
    }

    /** Leader badge fallback when no headshot is supplied ("Jalen Hurts" → "JH"). */
    fun leaderInitials(leader: GameCenterLeader): String = SportsEventPresentation.initials(leader.athleteName)

    /** The team a leader plays for, for the abbreviation tag ("PHI"). */
    fun leaderTeam(event: SportsEvent, leader: GameCenterLeader): SportsTeam? = when (leader.side) {
        GameCenterSide.AWAY -> event.away
        GameCenterSide.HOME -> event.home
        null -> null
    }
}
