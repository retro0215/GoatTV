package tv.own.owntv.features.sports.live

import android.util.Log
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * Counts-only timing lines for Sports loading measurements (tag `SportsTiming`): when Sports came on screen, each
 * device scoreboard answer (league, ESPN day, HTTP code, game count) and, whenever it changes, how many events per
 * league the screen shows as live / final / with a score. No URLs, teams, scores or identifiers are logged.
 * Emitted only where the device ESPN layer is built ([SportsFeedFlags.networkBuild]).
 */
internal object SportsTiming {
    private const val TAG = "SportsTiming"
    @Volatile private var lastSlate: String? = null

    private fun on(): Boolean = runCatching { SportsFeedFlags.networkBuild }.getOrDefault(false)

    fun visible() {
        lastSlate = null
        if (on()) Log.i(TAG, "visible")
    }

    fun scoreboard(
        league: String, day: String, code: Int?, games: Int, cardDays: List<java.time.LocalDate>? = null, cardLeague: Boolean = false,
        matchDays: List<java.time.LocalDate>? = null, soccer: Boolean = false, lookAhead: Boolean = false,
    ) {
        if (!on()) return
        SafeLog.i(TAG, scoreboardLine(league, day, code, games, cardDays, cardLeague, matchDays, soccer, lookAhead))
    }

    /**
     * The scoreboard line. A fight league also logs the card days its answer listed ("none": no usable calendar); a soccer
     * competition logs how many match days its calendar listed ("none": no day calendar) and whether the day was a
     * look-ahead day (SOC-LOOKAHEAD-001), so the onn shows that the calendar shape and an ESPN code are right.
     */
    internal fun scoreboardLine(
        league: String, day: String, code: Int?, games: Int, cardDays: List<java.time.LocalDate>? = null, cardLeague: Boolean = false,
        matchDays: List<java.time.LocalDate>? = null, soccer: Boolean = false, lookAhead: Boolean = false,
    ): String {
        val cards = if (cardLeague) " cardDays=${cardDays?.joinToString(",") ?: "none"}" else ""
        val soccerInfo = if (soccer) " matchDays=${matchDays?.size ?: "none"}" + (if (lookAhead) " ahead=1" else "") else ""
        return "scoreboard league=$league day=$day code=${code ?: "error"} games=$games$cards$soccerInfo"
    }

    /** An unverified ESPN league code was answered 400 / 404: that league is not asked for a while. */
    fun unsupported(league: String, code: Int) {
        if (on()) SafeLog.i(TAG, "scoreboard league=$league unsupported code=$code")
    }

    /** One Sports backend request (path without query, status or null on failure, body size): traffic estimates. */
    fun backend(path: String, code: Int?, bytes: Int, ms: Long) {
        if (!on()) return
        val p = path.substringBefore('?')
        SafeLog.i(TAG, "backend path=$p code=${code ?: -1} bytes=$bytes ms=$ms")
    }

    /**
     * 4.6.6 MATCH-LATENCY: channel-match queue lines (tag `SportsMatch`): open / send / answer / deferred / restored,
     * with counts, priorities and timings only (no teams, ids or channel names).
     */
    /** 4.6.7 background initialization: loader mode changes (counts and reasons only). */
    fun loader(line: String) {
        if (on()) SafeLog.i("SportsLoader", line)
    }

    fun match(line: String) {
        if (on()) SafeLog.i("SportsMatch", line)
    }

    /** The device-feed grant started or ended at a backend answer ([withheld]: by the GoatTV Test switch). */
    fun grant(on: Boolean, withheld: Boolean) {
        if (on()) SafeLog.i(TAG, if (on) "grant on" else if (withheld) "grant off withheld" else "grant off")
    }

    /** Device answers applied to the screen between backend refreshes (count of changed events). */
    fun applied(events: Int) {
        if (on()) SafeLog.i(TAG, "applied events=$events")
    }

    fun slate(state: SportsLiveState) {
        if (!on()) return
        val slate = (state as? SportsLiveState.Content)?.slate ?: return
        val line = summarize(slate.eventsById.values)
        if (line == lastSlate) return
        lastSlate = line
        SafeLog.i(TAG, "slate $line")
    }

    /** Per league: live/final/scored counts, only leagues the device feed supports, sorted (stable comparison). */
    internal fun summarize(events: Collection<SportsEvent>): String =
        events.filter { it.leagueId in NativeLeagueMap.supportedLeagueIds }
            .groupBy { it.leagueId }
            .toSortedMap()
            .entries.joinToString(" ") { (league, list) ->
                val live = list.count { it.status == SportsEventStatus.LIVE || it.status == SportsEventStatus.DELAYED }
                val final = list.count { it.status == SportsEventStatus.FINAL }
                val scored = list.count { it.home?.score != null || it.away?.score != null }
                "$league=${list.size}/L$live/F$final/S$scored"
            }
}
