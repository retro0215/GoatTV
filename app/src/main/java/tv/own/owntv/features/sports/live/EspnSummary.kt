package tv.own.owntv.features.sports.live

import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * ESPN game summary (`…/<sport>/<league>/summary?event=<id>`) → the Game Center DTO the app already renders
 * ([GameCenterResponseDto] → [GameCenterApi.toDomain]). A Kotlin port of the Sports backend's converter
 * (sports-service `espn_gamecenter.ts` + its public mapping), for the US team sports the device feed covers:
 * same stat keys, labels, ordering, line-score labels and scoring-play periods, so a device summary looks
 * exactly like a backend one. Soccer (ESPN parity P0-a, owner 14 Dec 2026) follows the backend's soccer rules: team stats
 * with possession and pass accuracy, the rosters as one "Players" box group, goals from `keyEvents` as scoring plays, no
 * line score. Fight cards have no Game Center (as before 2 Dec).
 *
 * Every section is optional and only filled from what the summary states; nothing is computed except the
 * selections the backend also makes (baseball leaders from the box score, hockey power play "goals/chances").
 * No provider ids, URLs or headshots leave this file: players carry names only.
 */
internal object EspnSummary {
    private const val TAG = "SportsGameCenter"


    enum class Sport { FOOTBALL, BASKETBALL, HOCKEY, BASEBALL, SOCCER }

    fun sportOf(leagueId: String): Sport? = when (leagueId) {
        "nfl", "ncaaf" -> Sport.FOOTBALL
        "nba", "wnba", "ncaab" -> Sport.BASKETBALL
        "nhl" -> Sport.HOCKEY
        "mlb" -> Sport.BASEBALL
        else -> if (NativeLeagueMap.isSoccer(leagueId)) Sport.SOCCER else null
    }

    private val NUMERIC_ID = Regex("^\\d{1,15}$")

    /** Summary URL for one ESPN event of [leagueId]; null for an unsupported league or a non-numeric id. */
    fun url(leagueId: String, providerEventId: String): String? {
        val path = EspnScoreboard.pathFor(leagueId) ?: return null
        if (sportOf(leagueId) == null || !NUMERIC_ID.matches(providerEventId)) return null
        return EspnScoreboard.BASE + path.sportPath + "/summary?event=" + providerEventId
    }

    /** Game phase as the backend names it: PREGAME, LIVE, FINAL, OTHER (postponed, canceled, suspended…). */
    enum class Phase { PREGAME, LIVE, FINAL, OTHER }

    /** One converted summary: the DTO (under [eventId]) plus the phase it describes. */
    data class Converted(val dto: GameCenterResponseDto, val phase: Phase)

    /** Summary JSON → DTO for GoatTV [eventId]; null when the body is not a usable summary of this league. */
    fun convert(body: String, leagueId: String, eventId: String): Converted? = runCatching {
        val sport = sportOf(leagueId) ?: return null
        val j = JSONObject(body)
        val comp = j.optJSONObject("header")?.optJSONArray("competitions")?.optJSONObject(0) ?: return null
        val competitors = comp.optJSONArray("competitors").objects()
        val sideByTeam = HashMap<String, String>()
        for (c in competitors) {
            val id = c.optJSONObject("team")?.str("id") ?: c.str("id")
            val ha = c.str("homeAway")
            if (id != null && (ha == "home" || ha == "away")) sideByTeam[id] = ha
        }
        if (sideByTeam.size != 2) return null
        val sideOf = { teamId: String? -> teamId?.let { sideByTeam[it] } }
        val competitor = { side: String -> competitors.firstOrNull { it.str("homeAway") == side } ?: JSONObject() }

        val type = comp.optJSONObject("status")?.optJSONObject("type") ?: JSONObject()
        val phase = phaseOf(type)
        val played = phase == Phase.LIVE || phase == Phase.FINAL

        val extras = ArrayList<GameCenterResponseDto.StatDto>()
        if (sport == Sport.BASEBALL && played) {
            val h = competitor("home")
            val a = competitor("away")
            if (h.has("hits") || a.has("hits")) extras += GameCenterResponseDto.StatDto("hits", "H", a.str("hits", 4), h.str("hits", 4))
            if (h.has("errors") || a.has("errors")) extras += GameCenterResponseDto.StatDto("errors", "E", a.str("errors", 4), h.str("errors", 4))
        }

        val dto = GameCenterResponseDto(
            eventId = eventId,
            availability = if (phase == Phase.OTHER) "UNAVAILABLE" else "AVAILABLE",
            phase = phase.name,
            stale = false,
            refreshAfterSeconds = when (phase) {
                Phase.LIVE -> LIVE_REFRESH_SECONDS
                Phase.PREGAME -> PREGAME_REFRESH_SECONDS
                else -> null
            },
            situation = if (phase == Phase.LIVE && sport != Sport.SOCCER) situationOf(sport, j, comp, sideOf) else null,
            teamStats = if (phase == Phase.PREGAME) emptyList() else teamStatsOf(sport, j, sideOf),
            leaders = leadersOf(sport, j, phase, sideOf),
            lineScoreExtras = extras,
            boxScore = if (phase == Phase.PREGAME) emptyMap() else if (sport == Sport.SOCCER) soccerBoxScoreOf(j, sideOf) else boxScoreOf(j, sideOf),
            scoring = if (phase == Phase.PREGAME) emptyList() else scoringOf(sport, j, sideOf),
            // Soccer line scores are unreliable (backend rule): none.
            lineScore = if (played && sport != Sport.SOCCER) lineScoreOf(leagueId, competitor("away"), competitor("home")) else null,
            awayRecord = EspnScoreboard.recordOf(competitor("away").optJSONArray("record")),
            homeRecord = EspnScoreboard.recordOf(competitor("home").optJSONArray("record")),
            gameInfo = gameInfoOf(j),
            // Backend rule: probable starters only for a game not yet played.
            probables = if (phase == Phase.PREGAME) probablesOf(competitors) else emptyList(),
        )
        Converted(dto, phase)
    }.getOrNull()

    const val LIVE_REFRESH_SECONDS = 30L
    const val PREGAME_REFRESH_SECONDS = 600L

    // ---- line score ----------------------------------------------------------------------------------------

    private fun lineScoreOf(leagueId: String, away: JSONObject, home: JSONObject): GameCenterResponseDto.LineScoreDto? {
        val a = EspnScoreboard.lineScoresOf(away.optJSONArray("linescores"))
        val h = EspnScoreboard.lineScoresOf(home.optJSONArray("linescores"))
        val n = maxOf(a.size, h.size)
        if (n == 0) return null
        val labels = lineLabels(leagueId, n) ?: return null
        return GameCenterResponseDto.LineScoreDto(labels, List(n) { a.getOrNull(it) }, List(n) { h.getOrNull(it) })
    }

    /**
     * Column labels as the backend names them: regulation periods "1".."n" (baseball every inning), then "OT",
     * "2OT"â€¦ (hockey: "OT", then "SO"). Regulation: 9 innings, 3 hockey periods, 2 college basketball halves, else 4.
     */
    fun lineLabels(leagueId: String, count: Int): List<String>? {
        val sport = sportOf(leagueId)?.takeIf { it != Sport.SOCCER } ?: return null // soccer: no line score (backend rule)
        val regulation = when {
            sport == Sport.BASEBALL -> 9
            sport == Sport.HOCKEY -> 3
            leagueId == "ncaab" -> 2
            else -> 4
        }
        return List(count) { i ->
            if (i < regulation || sport == Sport.BASEBALL) (i + 1).toString()
            else {
                val ot = i - regulation + 1
                when {
                    sport == Sport.HOCKEY && ot >= 2 -> "SO"
                    ot == 1 -> "OT"
                    else -> "${ot}OT"
                }
            }
        }
    }

    // ---- status --------------------------------------------------------------------------------------------

    private val NOT_PLAYED = Regex("POSTPONED|CANCELED|CANCELLED|SUSPENDED|FORFEIT|ABANDONED")

    private fun phaseOf(type: JSONObject): Phase {
        if (NOT_PLAYED.containsMatchIn(type.str("name").orEmpty())) return Phase.OTHER
        return when (type.str("state")) {
            "pre" -> Phase.PREGAME
            "in" -> Phase.LIVE
            "post" -> Phase.FINAL
            else -> Phase.OTHER
        }
    }

    // ---- team stats (GoatTV key ← provider name, GoatTV label), backend order ------------------------------

    private class Spec(val key: String, val from: String, val label: String)

    private val TEAM_STATS: Map<Sport, List<Spec>> = mapOf(
        Sport.FOOTBALL to listOf(
            Spec("totalYards", "totalYards", "Total Yards"),
            Spec("passingYards", "netPassingYards", "Passing Yards"),
            Spec("rushingYards", "rushingYards", "Rushing Yards"),
            Spec("firstDowns", "firstDowns", "First Downs"),
            Spec("thirdDowns", "thirdDownEff", "3rd Down"),
            Spec("fourthDowns", "fourthDownEff", "4th Down"),
            Spec("redZone", "redZoneAttempts", "Red Zone"),
            Spec("completions", "completionAttempts", "Comp/Att"),
            Spec("turnovers", "turnovers", "Turnovers"),
            Spec("sacks", "sacksYardsLost", "Sacks–Yards"),
            Spec("penalties", "totalPenaltiesYards", "Penalties"),
            Spec("possession", "possessionTime", "Possession"),
        ),
        Sport.BASKETBALL to listOf(
            Spec("fieldGoals", "fieldGoalsMade-fieldGoalsAttempted", "FG"),
            Spec("fieldGoalPct", "fieldGoalPct", "FG%"),
            Spec("threePointers", "threePointFieldGoalsMade-threePointFieldGoalsAttempted", "3PT"),
            Spec("threePointPct", "threePointFieldGoalPct", "3P%"),
            Spec("freeThrows", "freeThrowsMade-freeThrowsAttempted", "FT"),
            Spec("freeThrowPct", "freeThrowPct", "FT%"),
            Spec("rebounds", "totalRebounds", "Rebounds"),
            Spec("assists", "assists", "Assists"),
            Spec("steals", "steals", "Steals"),
            Spec("blocks", "blocks", "Blocks"),
            Spec("turnovers", "totalTurnovers", "Turnovers"),
            Spec("fouls", "fouls", "Fouls"),
            Spec("pointsInPaint", "pointsInPaint", "Points in Paint"),
            Spec("fastBreakPoints", "fastBreakPoints", "Fast Break Points"),
            Spec("largestLead", "largestLead", "Largest Lead"),
        ),
        Sport.HOCKEY to listOf(
            Spec("shots", "shotsTotal", "Shots"),
            Spec("faceoffPct", "faceoffPercent", "Faceoff %"),
            Spec("hits", "hits", "Hits"),
            Spec("blockedShots", "blockedShots", "Blocked Shots"),
            Spec("penaltyMinutes", "penaltyMinutes", "Penalty Minutes"),
            Spec("takeaways", "takeaways", "Takeaways"),
            Spec("giveaways", "giveaways", "Giveaways"),
        ),
        Sport.SOCCER to listOf(
            Spec("shots", "totalShots", "Shots"),
            Spec("shotsOnTarget", "shotsOnTarget", "Shots on Target"),
            Spec("corners", "wonCorners", "Corners"),
            Spec("fouls", "foulsCommitted", "Fouls"),
            Spec("yellowCards", "yellowCards", "Yellow Cards"),
            Spec("redCards", "redCards", "Red Cards"),
            Spec("offsides", "offsides", "Offsides"),
            Spec("saves", "saves", "Saves"),
        ),
    )

    private class BaseballSpec(val group: String, val key: String, val from: String, val label: String)

    private val BASEBALL_STATS = listOf(
        BaseballSpec("batting", "hits", "hits", "Hits"),
        BaseballSpec("batting", "homeRuns", "homeRuns", "Home Runs"),
        BaseballSpec("batting", "rbi", "RBIs", "RBI"),
        BaseballSpec("batting", "walks", "walks", "Walks"),
        BaseballSpec("batting", "strikeouts", "strikeouts", "Strikeouts"),
        BaseballSpec("batting", "stolenBases", "stolenBases", "Stolen Bases"),
        BaseballSpec("batting", "leftOnBase", "runnersLeftOnBase", "Left on Base"),
        BaseballSpec("pitching", "pitchingStrikeouts", "strikeouts", "Strikeouts"),
        BaseballSpec("pitching", "pitchingWalks", "walks", "Walks Allowed"),
        BaseballSpec("pitching", "earnedRuns", "earnedRuns", "Earned Runs"),
        BaseballSpec("pitching", "homeRunsAllowed", "homeRuns", "Home Runs Allowed"),
    )

    private fun teamStatsOf(sport: Sport, j: JSONObject, sideOf: (String?) -> String?): List<GameCenterResponseDto.StatDto> {
        val bySide = HashMap<String, List<JSONObject>>()
        for (t in j.optJSONObject("boxscore")?.optJSONArray("teams").objects()) {
            val ha = t.str("homeAway")
            val side = if (ha == "home" || ha == "away") ha else sideOf(t.optJSONObject("team")?.str("id"))
            if (side != null) bySide[side] = t.optJSONArray("statistics").objects()
        }
        if (bySide.isEmpty()) return emptyList()
        val out = ArrayList<GameCenterResponseDto.StatDto>()
        if (sport == Sport.BASEBALL) {
            fun groupStat(side: String, group: String, name: String): String? =
                bySide[side].orEmpty().firstOrNull { it.str("name") == group }?.optJSONArray("stats").objects()
                    .firstOrNull { it.str("name") == name }?.str("displayValue", 16)
            for (s in BASEBALL_STATS) {
                val home = groupStat("home", s.group, s.from)
                val away = groupStat("away", s.group, s.from)
                if (home != null || away != null) out += GameCenterResponseDto.StatDto(s.key, s.label, away, home)
            }
            return out
        }
        fun flat(side: String, name: String): String? = bySide[side].orEmpty().firstOrNull { it.str("name") == name }?.str("displayValue", 16)
        for (s in TEAM_STATS[sport].orEmpty()) {
            var home = flat("home", s.from)
            var away = flat("away", s.from)
            if (s.key == "turnovers" && sport == Sport.BASKETBALL && home == null && away == null) {
                home = flat("home", "turnovers")
                away = flat("away", "turnovers")
            }
            if (home != null || away != null) out += GameCenterResponseDto.StatDto(s.key, s.label, away, home)
        }
        if (sport == Sport.HOCKEY) {
            fun pp(side: String): String? {
                val g = flat(side, "powerPlayGoals") ?: return null
                val o = flat(side, "powerPlayOpportunities") ?: return null
                return "$g/$o"
            }
            val home = pp("home")
            val away = pp("away")
            if (home != null || away != null) out.add(minOf(1, out.size), GameCenterResponseDto.StatDto("powerPlay", "Power Play", away, home))
        }
        if (sport == Sport.SOCCER) {
            // Possession first (a percentage number), pass accuracy last from the counts (backend rule).
            fun pct(v: String?): String? = v?.toDoubleOrNull()?.let { Math.round(it).toString() + "%" }
            val ph = pct(flat("home", "possessionPct"))
            val pa = pct(flat("away", "possessionPct"))
            if (ph != null || pa != null) out.add(0, GameCenterResponseDto.StatDto("possession", "Possession", pa, ph))
            fun acc(side: String): String? {
                val a = flat(side, "accuratePasses")?.toDoubleOrNull() ?: return null
                val t = flat(side, "totalPasses")?.toDoubleOrNull()?.takeIf { it > 0 } ?: return null
                return Math.round(a / t * 100).toString() + "%"
            }
            val ah = acc("home")
            val aa = acc("away")
            if (ah != null || aa != null) out += GameCenterResponseDto.StatDto("passAccuracy", "Pass Accuracy", aa, ah)
        }
        return out
    }

    // ---- leaders -------------------------------------------------------------------------------------------

    private val LEADER_LABELS = mapOf(
        "passingYards" to "Passing", "rushingYards" to "Rushing", "receivingYards" to "Receiving", "sacks" to "Sacks",
        "totalTackles" to "Tackles", "points" to "Points", "rebounds" to "Rebounds", "assists" to "Assists", "goals" to "Goals",
        "avg" to "Batting Average", "homeRuns" to "Home Runs", "RBIs" to "RBI", "ERA" to "ERA", "wins" to "Wins",
        "strikeouts" to "Strikeouts", "goalsLeaders" to "Goals", "assistsLeaders" to "Assists",
        "pointsPerGame" to "Points per Game", "reboundsPerGame" to "Rebounds per Game", "assistsPerGame" to "Assists per Game",
    )

    private fun leadersOf(sport: Sport, j: JSONObject, phase: Phase, sideOf: (String?) -> String?): GameCenterResponseDto.LeadersDto? {
        val scope = if (phase == Phase.PREGAME) "SEASON" else "GAME"
        val cats = LinkedHashMap<String, Triple<String, GameCenterResponseDto.LeaderDto?, GameCenterResponseDto.LeaderDto?>>()
        for (team in j.optJSONArray("leaders").objects()) {
            val side = sideOf(team.optJSONObject("team")?.str("id")) ?: continue
            for (cat in team.optJSONArray("leaders").objects()) {
                val key = cat.str("name", 40) ?: continue
                val top = cat.optJSONArray("leaders")?.optJSONObject(0) ?: continue
                val name = playerName(top.optJSONObject("athlete")) ?: continue
                val value = top.optJSONObject("mainStat")?.str("value", 24) ?: top.str("displayValue", 24) ?: ""
                val display = top.str("displayValue", 80)
                val summary = top.str("summary", 80) ?: display?.takeIf { it != value }
                val leader = GameCenterResponseDto.LeaderDto(GameCenterResponseDto.PlayerDto(name, null), value, summary)
                val prev = cats[key] ?: Triple(LEADER_LABELS[key] ?: cat.str("displayName", 40) ?: key, null, null)
                cats[key] = if (side == "away") prev.copy(second = leader) else prev.copy(third = leader)
            }
        }
        if (cats.isNotEmpty()) {
            return GameCenterResponseDto.LeadersDto(scope, cats.map { (k, v) -> GameCenterResponseDto.LeaderCategoryDto(k, v.first, v.second, v.third) })
        }
        // Baseball games carry no leaders block: the backend derives them from the real box score.
        if (sport == Sport.BASEBALL && phase != Phase.PREGAME) {
            val derived = baseballLeaders(j, sideOf)
            if (derived.isNotEmpty()) return GameCenterResponseDto.LeadersDto("GAME", derived)
        }
        return null
    }

    private fun baseballLeaders(j: JSONObject, sideOf: (String?) -> String?): List<GameCenterResponseDto.LeaderCategoryDto> {
        val batting = HashMap<String, GameCenterResponseDto.LeaderDto>()
        val pitching = HashMap<String, GameCenterResponseDto.LeaderDto>()
        for (team in j.optJSONObject("boxscore")?.optJSONArray("players").objects()) {
            val side = sideOf(team.optJSONObject("team")?.str("id")) ?: continue
            for (g in team.optJSONArray("statistics").objects()) {
                val keys = g.optJSONArray("keys").strings()
                fun v(a: JSONObject, k: String): String? = keys.indexOf(k).takeIf { it >= 0 }?.let { a.optJSONArray("stats")?.strAt(it, 12) }
                fun n(a: JSONObject, k: String): Long = v(a, k)?.toDoubleOrNull()?.toLong() ?: 0L
                val athletes = g.optJSONArray("athletes").objects().filter { (it.optJSONArray("stats")?.length() ?: 0) > 0 }
                when (g.str("type")) {
                    "batting" -> {
                        var best: JSONObject? = null
                        var bestScore = -1L
                        for (a in athletes) {
                            val score = n(a, "homeRuns") * 8 + n(a, "RBIs") * 3 + n(a, "hits") * 2 + n(a, "runs")
                            if (score > bestScore) { best = a; bestScore = score }
                        }
                        val name = best?.let { playerName(it.optJSONObject("athlete")) }
                        if (best != null && name != null && bestScore > 0) {
                            val hr = n(best, "homeRuns")
                            val parts = listOfNotNull(
                                if (hr > 0) (if (hr > 1) "$hr " else "") + "HR" else null,
                                n(best, "RBIs").takeIf { it > 0 }?.let { "$it RBI" },
                                n(best, "runs").takeIf { it > 0 }?.let { "$it R" },
                            )
                            batting[side] = GameCenterResponseDto.LeaderDto(
                                GameCenterResponseDto.PlayerDto(name, null), v(best, "hits-atBats") ?: "", parts.joinToString(", ").ifEmpty { null },
                            )
                        }
                    }
                    "pitching" -> {
                        fun outs(a: JSONObject): Long {
                            val ip = (v(a, "fullInnings.partInnings") ?: "0").split(".")
                            return (ip.getOrNull(0)?.toLongOrNull() ?: 0L) * 3 + (ip.getOrNull(1)?.toLongOrNull() ?: 0L)
                        }
                        var best: JSONObject? = null
                        for (a in athletes) {
                            val b = best
                            if (b == null || outs(a) > outs(b) || (outs(a) == outs(b) && n(a, "strikeouts") > n(b, "strikeouts"))) best = a
                        }
                        val name = best?.let { playerName(it.optJSONObject("athlete")) }
                        if (best != null && name != null) {
                            pitching[side] = GameCenterResponseDto.LeaderDto(
                                GameCenterResponseDto.PlayerDto(name, null),
                                "${v(best, "fullInnings.partInnings") ?: "0"} IP",
                                "${n(best, "earnedRuns")} ER, ${n(best, "strikeouts")} K",
                            )
                        }
                    }
                }
            }
        }
        return listOf("batting" to ("Batting" to batting), "pitching" to ("Pitching" to pitching))
            .filter { it.second.second.isNotEmpty() }
            .map { (key, lv) -> GameCenterResponseDto.LeaderCategoryDto(key, lv.first, lv.second["away"], lv.second["home"]) }
    }

    // ---- box score -----------------------------------------------------------------------------------------

    private val GROUP_LABELS = mapOf(
        "passing" to "Passing", "rushing" to "Rushing", "receiving" to "Receiving", "fumbles" to "Fumbles", "defensive" to "Defense",
        "interceptions" to "Interceptions", "kickReturns" to "Kick Returns", "puntReturns" to "Punt Returns", "kicking" to "Kicking",
        "punting" to "Punting", "forwards" to "Forwards", "defenses" to "Defense", "goalies" to "Goalies", "batting" to "Batting",
        "pitching" to "Pitching", "players" to "Players",
    )

    private fun boxScoreOf(j: JSONObject, sideOf: (String?) -> String?): Map<GameCenterSide, List<GameCenterResponseDto.BoxGroupDto>> {
        val out = LinkedHashMap<GameCenterSide, List<GameCenterResponseDto.BoxGroupDto>>()
        for (team in j.optJSONObject("boxscore")?.optJSONArray("players").objects()) {
            val side = when (sideOf(team.optJSONObject("team")?.str("id"))) {
                "away" -> GameCenterSide.AWAY
                "home" -> GameCenterSide.HOME
                else -> continue
            }
            val groups = ArrayList<GameCenterResponseDto.BoxGroupDto>()
            for (g in team.optJSONArray("statistics").objects()) {
                // The labels name the values: live football passing states 8 keys but 7 labels and 7 values per
                // player (device check 6 Dec), so columns and row alignment follow the labels, never the keys.
                val labels = g.optJSONArray("labels").strings()
                val groupKey = g.str("name", 32) ?: g.str("type", 32) ?: "players"
                if (labels.isEmpty()) continue
                var unaligned = 0
                val rows = g.optJSONArray("athletes").objects().mapNotNull { a ->
                    val name = playerName(a.optJSONObject("athlete")) ?: return@mapNotNull null
                    val stats = a.optJSONArray("stats")
                    val values: List<String?> = (0 until (stats?.length() ?: 0)).map { stats!!.strAt(it, 12) }
                    if (values.isNotEmpty() && values.size != labels.size) unaligned++
                    // A player who did not play has no stat line: the row stays, with no values (never zeros).
                    Pair(name, if (values.size == labels.size) values else emptyList<String?>())
                }
                // Shape only (group name and sizes), never names or values: why a group shows no lines.
                if (unaligned > 0) SafeLog.d(TAG, "box $groupKey labels=${labels.size} unaligned=$unaligned/${rows.size}")
                if (rows.isEmpty()) continue
                val t = g.optJSONArray("totals")
                val totals = (0 until (t?.length() ?: 0)).map { t!!.strAt(it, 12) }.takeIf { it.size == labels.size }
                groups += GameCenterResponseDto.BoxGroupDto(GROUP_LABELS[groupKey] ?: groupKey, labels, rows, totals)
            }
            if (groups.isNotEmpty()) out[side] = groups
        }
        return out
    }

    private val SOCCER_COLUMNS = listOf(
        "totalGoals" to "G", "goalAssists" to "A", "totalShots" to "SH", "shotsOnTarget" to "SOT",
        "foulsCommitted" to "FC", "yellowCards" to "YC", "redCards" to "RC", "saves" to "SV",
    )

    /** Soccer: each side's roster (players who took the field: starters and subs who came on) as one "Players" group. */
    private fun soccerBoxScoreOf(j: JSONObject, sideOf: (String?) -> String?): Map<GameCenterSide, List<GameCenterResponseDto.BoxGroupDto>> {
        val out = LinkedHashMap<GameCenterSide, List<GameCenterResponseDto.BoxGroupDto>>()
        for (r in j.optJSONArray("rosters").objects()) {
            val ha = r.str("homeAway")
            val side = when (if (ha == "home" || ha == "away") ha else sideOf(r.optJSONObject("team")?.str("id"))) {
                "away" -> GameCenterSide.AWAY
                "home" -> GameCenterSide.HOME
                else -> continue
            }
            val rows = r.optJSONArray("roster").objects()
                .filter { it.opt("starter") == true || it.opt("subbedIn") == true }
                .mapNotNull { e ->
                    val name = playerName(e.optJSONObject("athlete")) ?: return@mapNotNull null
                    val stats = e.optJSONArray("stats").objects()
                    name to SOCCER_COLUMNS.map { (from, _) -> stats.firstOrNull { it.str("name") == from }?.str("displayValue", 8) }
                }
            if (rows.isEmpty()) continue
            out[side] = listOf(GameCenterResponseDto.BoxGroupDto("Players", SOCCER_COLUMNS.map { it.second }, rows))
        }
        return out
    }

    // ---- scoring plays -------------------------------------------------------------------------------------

    const val MAX_SCORING = 40

    private fun scoringOf(sport: Sport, j: JSONObject, sideOf: (String?) -> String?): List<GameCenterResponseDto.ScoringDto> {
        val out = ArrayList<GameCenterResponseDto.ScoringDto>()
        when (sport) {
            Sport.FOOTBALL -> for (p in j.optJSONArray("scoringPlays").objects()) {
                val text = p.str("text", 240) ?: continue
                val n = p.optJSONObject("period")?.num("number")
                out += GameCenterResponseDto.ScoringDto(
                    sideOf(p.optJSONObject("team")?.str("id")),
                    n?.let { if (it <= 4) "Q$it" else "OT" },
                    p.optJSONObject("clock")?.str("displayValue", 12),
                    text,
                    awayScore = p.str("awayScore", 6),
                    homeScore = p.str("homeScore", 6),
                )
            }
            Sport.HOCKEY, Sport.BASEBALL -> for (p in j.optJSONArray("plays").objects()) {
                if (p.opt("scoringPlay") != true) continue
                val text = p.str("text", 240) ?: continue
                val period = p.optJSONObject("period")
                val n = period?.num("number")
                val label = n?.let {
                    if (sport == Sport.BASEBALL) {
                        val half = when (period.str("type")) { "Bottom" -> "Bottom"; "Top" -> "Top"; else -> "" }
                        "$half ${ordinal(it)}".trim()
                    } else if (it <= 3) "${ordinal(it)} Period" else if (it == 4L) "OT" else "SO"
                }
                out += GameCenterResponseDto.ScoringDto(
                    sideOf(p.optJSONObject("team")?.str("id")),
                    label,
                    if (sport == Sport.HOCKEY) p.optJSONObject("clock")?.str("displayValue", 12) else null,
                    text,
                    awayScore = p.str("awayScore", 6),
                    homeScore = p.str("homeScore", 6),
                )
            }
            Sport.BASKETBALL -> Unit // every basket is a scoring play: the line score covers it
            // Goals (not shoot-out kicks) from keyEvents, with the minute.
            Sport.SOCCER -> for (k in j.optJSONArray("keyEvents").objects()) {
                if (k.opt("scoringPlay") != true || k.opt("shootout") == true) continue
                out += GameCenterResponseDto.ScoringDto(
                    sideOf(k.optJSONObject("team")?.str("id")),
                    null,
                    k.optJSONObject("clock")?.str("displayValue", 12),
                    k.str("shortText", 160) ?: k.str("text", 240) ?: "Goal",
                )
            }
        }
        return out.takeLast(MAX_SCORING)
    }

    // ---- game info and probables (backend gameInfoOf / probablesOf) -------------------------------------------

    private fun gameInfoOf(j: JSONObject): GameCenterResponseDto.GameInfoDto? {
        val gi = j.optJSONObject("gameInfo") ?: return null
        val officials = gi.optJSONArray("officials").objects().mapNotNull { it.str("displayName", 80) ?: it.str("fullName", 80) }
        return GameCenterResponseDto.GameInfoDto(
            venue = gi.optJSONObject("venue")?.str("fullName", 120),
            attendance = gi.num("attendance")?.takeIf { it in 1..Int.MAX_VALUE }?.toInt(),
            officials = officials.take(GameCenterGameInfo.MAX_OFFICIALS),
        )
    }

    private fun probablesOf(competitors: List<JSONObject>): List<GameCenterResponseDto.ProbableDto> {
        val out = ArrayList<GameCenterResponseDto.ProbableDto>()
        for (c in competitors) {
            val side = c.str("homeAway")?.takeIf { it == "home" || it == "away" } ?: continue
            for (p in c.optJSONArray("probables").objects()) {
                val name = playerName(p.optJSONObject("athlete")) ?: continue
                // The summary states no stat line for a probable (backend: summary null); the scoreboard's is added later.
                val label = p.str("displayName", 40) ?: continue // the role names the line; none stated: not shown
                out += GameCenterResponseDto.ProbableDto(side, label, name, null)
            }
        }
        return out
    }

    // ---- live situation ------------------------------------------------------------------------------------

    private fun situationOf(sport: Sport, j: JSONObject, comp: JSONObject, sideOf: (String?) -> String?): GameCenterResponseDto.SituationDto {
        val live = j.optJSONObject("situation") ?: comp.optJSONObject("situation")
        return when (sport) {
            Sport.FOOTBALL -> {
                val holder = comp.optJSONArray("competitors").objects().firstOrNull { it.opt("possession") == true }?.str("homeAway")
                    ?.takeIf { it == "home" || it == "away" }
                val lastPlay = j.optJSONObject("drives")?.optJSONObject("current")?.optJSONArray("plays").objects().lastOrNull()
                GameCenterResponseDto.SituationDto(
                    kind = "football",
                    possession = holder ?: live?.let { sideOf(it.str("possession")) },
                    downDistance = live?.str("downDistanceText", 60) ?: lastPlay?.optJSONObject("end")?.str("downDistanceText", 60),
                    balls = null, strikes = null, outs = null, onFirst = null, onSecond = null, onThird = null,
                    lastPlay = live?.optJSONObject("lastPlay")?.str("text", 240) ?: lastPlay?.str("text", 240),
                )
            }
            Sport.BASEBALL -> GameCenterResponseDto.SituationDto(
                kind = "baseball", possession = null, downDistance = null,
                balls = live?.num("balls")?.toInt(), strikes = live?.num("strikes")?.toInt(), outs = live?.num("outs")?.toInt(),
                onFirst = live?.base("onFirst"), onSecond = live?.base("onSecond"), onThird = live?.base("onThird"),
                lastPlay = live?.optJSONObject("lastPlay")?.str("text", 240),
            )
            Sport.BASKETBALL, Sport.HOCKEY, Sport.SOCCER -> GameCenterResponseDto.SituationDto(
                kind = if (sport == Sport.HOCKEY) "hockey" else "basketball", possession = null, downDistance = null,
                balls = null, strikes = null, outs = null, onFirst = null, onSecond = null, onThird = null,
                lastPlay = j.optJSONArray("plays").objects().lastOrNull()?.str("text", 240),
            )
        }
    }

    /** A base is occupied when stated true or as a runner object; null when not stated. */
    private fun JSONObject.base(key: String): Boolean? = when (val v = opt(key)) {
        null, JSONObject.NULL -> null
        is Boolean -> v
        is JSONObject -> true
        else -> null
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private fun playerName(athlete: JSONObject?): String? = athlete?.let { it.str("displayName") ?: it.str("fullName") }

    private fun ordinal(n: Long): String {
        val suffix = if (n % 100 in 11..13) "th" else when (n % 10) { 1L -> "st"; 2L -> "nd"; 3L -> "rd"; else -> "th" }
        return "$n$suffix"
    }

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { opt(it)?.toString().orEmpty() }

    private fun JSONArray.strAt(i: Int, max: Int): String? = opt(i).let { v ->
        if (v == null || v == JSONObject.NULL) null else v.toString().trim().take(max).takeIf { it.isNotEmpty() }
    }

    private fun JSONObject.str(key: String, max: Int = 200): String? {
        if (!has(key) || isNull(key)) return null
        val v = opt(key)
        if (v !is String && v !is Number && v !is Boolean) return null
        return v.toString().trim().take(max).takeIf { it.isNotEmpty() }
    }

    private fun JSONObject.num(key: String): Long? = when (val v = opt(key)) {
        is Number -> v.toLong()
        is String -> v.trim().toDoubleOrNull()?.toLong()
        else -> null
    }
}
