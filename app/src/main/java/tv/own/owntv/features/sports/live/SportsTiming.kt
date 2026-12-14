package tv.own.owntv.features.sports.live

import android.util.Log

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

    fun scoreboard(league: String, day: String, code: Int?, games: Int, cardDays: List<java.time.LocalDate>? = null, cardLeague: Boolean = false) {
        if (!on()) return
        // A fight league also logs the card days its answer listed ("none": no usable calendar), so the device shows them.
        val cards = if (cardLeague) " cardDays=${cardDays?.joinToString(",") ?: "none"}" else ""
        Log.i(TAG, "scoreboard league=$league day=$day code=${code ?: "error"} games=$games$cards")
    }

    /** One Sports backend request (path without query, status or null on failure, body size): traffic estimates. */
    fun backend(path: String, code: Int?, bytes: Int, ms: Long) {
        if (!on()) return
        val p = path.substringBefore('?')
        Log.i(TAG, "backend path=$p code=${code ?: -1} bytes=$bytes ms=$ms")
    }

    /** The device-feed grant started or ended at a backend answer ([withheld]: by the GoatTV Test switch). */
    fun grant(on: Boolean, withheld: Boolean) {
        if (on()) Log.i(TAG, if (on) "grant on" else if (withheld) "grant off withheld" else "grant off")
    }

    /** Device answers applied to the screen between backend refreshes (count of changed events). */
    fun applied(events: Int) {
        if (on()) Log.i(TAG, "applied events=$events")
    }

    fun slate(state: SportsLiveState) {
        if (!on()) return
        val slate = (state as? SportsLiveState.Content)?.slate ?: return
        val line = summarize(slate.eventsById.values)
        if (line == lastSlate) return
        lastSlate = line
        Log.i(TAG, "slate $line")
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
