package tv.own.owntv.features.sports.live

/** One `/sports/teams` entry: the backend's team record (GoatTV id, names, abbreviation, logo URL as served). */
data class SportsDirectoryTeam(val leagueId: String, val team: SportsTeam)

/**
 * Team identity (and with it the artwork) for device-discovered games (P1-d), from OUR backend's team directory
 * (`GET /sports/teams?league=` and, for long college lists, `?q=&league=`). The logo is the `logoUrl` the backend serves
 * for that team; when the backend has none (or no team matches), the device game keeps ESPN's scoreboard logo
 * (a.espncdn.com only; owner 14 Dec 2026: ESPN artwork authorized), and the badge stays the fallback. Never a URL built
 * on the device.
 *
 * Identity rule ([match]): same league scope AND exactly one directory team with the SAME identity
 * ([SportsStatusOverlay.teamIdentity]: normalized full names equal, or abbreviation AND short name both equal; never an
 * abbreviation alone). No match or more than one → nothing is attached (fallback art). Only `dev_` games without a
 * team id are touched; backend games already carry the backend's own team record.
 *
 * Traffic: only while device-discovered games exist (which needs the backend's per-brand device-feed grant), only to
 * the GoatTV Sports API, and bounded: one league list per league per [LEAGUE_TTL_MS] (retry after
 * [RETRY_MS] on failure), and at most [MAX_LOOKUPS_PER_PASS] name look-ups per store refresh, each answer (found or not)
 * kept for [LOOKUP_TTL_MS]. A device-only update ([resolve] with askBackend=false) never sends anything.
 */
class SportsTeamDirectory internal constructor(
    private val fetch: suspend (league: String, q: String?) -> SportsApiResult<List<SportsDirectoryTeam>>,
) {
    private class LeagueList(val atMs: Long, val teams: List<SportsTeam>, val truncated: Boolean)
    private class Lookup(val atMs: Long, val teams: List<SportsTeam>)

    private val leagues = HashMap<String, LeagueList>()
    private val leagueAttempts = HashMap<String, Long>()
    private val lookups = LinkedHashMap<String, Lookup>()

    /** Requests sent (tests, diagnostics). */
    @Volatile var requests: Int = 0
        private set

    /** [events] with directory identity attached to device-game teams; asks the backend only when [askBackend]. */
    suspend fun resolve(events: List<SportsEvent>, nowMs: Long, askBackend: Boolean): List<SportsEvent> {
        val targets = events.filter { SportsHybridDiscovery.isDeviceEventId(it.id) && needs(it) }
        if (targets.isEmpty()) return events
        if (askBackend) load(targets, nowMs)
        return events.map { e -> if (e in targets) attach(e, nowMs) else e }
    }

    private fun needs(e: SportsEvent): Boolean = (e.home != null && e.home.id == null) || (e.away != null && e.away.id == null)

    private suspend fun load(targets: List<SportsEvent>, nowMs: Long) {
        var lookupsLeft = MAX_LOOKUPS_PER_PASS
        for (league in targets.map { it.leagueId }.distinct()) {
            val list = leagues[league]
            val due = list == null || nowMs - list.atMs !in 0 until LEAGUE_TTL_MS
            val tried = leagueAttempts[league]
            if (due && (tried == null || nowMs - tried !in 0 until RETRY_MS)) {
                leagueAttempts[league] = nowMs
                requests++
                val r = fetch(league, null)
                if (r is SportsApiResult.Success) {
                    val teams = r.value.filter { it.leagueId == league }.map { it.team }
                    leagues[league] = LeagueList(nowMs, teams, truncated = r.value.size >= LEAGUE_PAGE_LIMIT)
                }
            }
        }
        // Long directories (college) come back truncated: unresolved teams are asked by name, a few per refresh.
        for (e in targets) for (t in listOfNotNull(e.away, e.home)) {
            if (lookupsLeft <= 0) return
            if (t.id != null) continue
            val list = leagues[e.leagueId] ?: continue
            if (match(t, list.teams) != null || !list.truncated) continue
            val q = query(t) ?: continue
            val key = e.leagueId + "|" + q
            val held = lookups[key]
            if (held != null && nowMs - held.atMs in 0 until LOOKUP_TTL_MS) continue
            lookupsLeft--
            requests++
            val r = fetch(e.leagueId, q)
            lookups[key] = Lookup(nowMs, (r as? SportsApiResult.Success)?.value.orEmpty().filter { it.leagueId == e.leagueId }.map { it.team })
            if (lookups.size > MAX_LOOKUPS_HELD) lookups.keys.take(lookups.size - MAX_LOOKUPS_HELD).forEach(lookups::remove)
        }
    }

    private fun attach(e: SportsEvent, nowMs: Long): SportsEvent {
        val candidates = leagues[e.leagueId]?.teams.orEmpty() +
            lookups.filterKeys { it.startsWith(e.leagueId + "|") }.values.filter { nowMs - it.atMs in 0 until LOOKUP_TTL_MS }.flatMap { it.teams }
        if (candidates.isEmpty()) return e
        val pool = candidates.distinctBy { it.id ?: it.name }
        return e.copy(home = e.home?.let { withIdentity(it, pool) }, away = e.away?.let { withIdentity(it, pool) })
    }

    private fun withIdentity(t: SportsTeam, pool: List<SportsTeam>): SportsTeam {
        if (t.id != null) return t
        val d = match(t, pool) ?: return t
        // The backend record's identity and artwork; the device keeps its own names and live score.
        return t.copy(id = d.id, abbreviation = t.abbreviation ?: d.abbreviation, logoUrl = d.logoUrl ?: t.logoUrl, logoApproved = d.logoApproved, paletteIndex = d.paletteIndex, artAbbreviation = d.artAbbreviation ?: d.abbreviation)
    }

    companion object {
        const val LEAGUE_TTL_MS = 6 * 3_600_000L
        const val RETRY_MS = 5 * 60_000L
        const val LOOKUP_TTL_MS = 6 * 3_600_000L
        const val MAX_LOOKUPS_PER_PASS = 6
        private const val MAX_LOOKUPS_HELD = 500
        /** The backend returns at most 100 teams for a league-only query (sports_api_teams). */
        const val LEAGUE_PAGE_LIMIT = 100

        /** The single directory team with the SAME identity as [t], or null (none, or ambiguous). */
        fun match(t: SportsTeam, directory: List<SportsTeam>): SportsTeam? =
            directory.filter {
                it.id != null && SportsStatusOverlay.teamIdentity(t.name, t.shortName, t.abbreviation, it.name, it.shortName, it.abbreviation) == TeamIdentity.SAME
            }.distinctBy { it.id }.singleOrNull()

        /** The `q` sent for a name look-up: the full team name, cleaned to the backend's 2-40 character rule. */
        fun query(t: SportsTeam): String? =
            t.name.replace(Regex("[%_\\\\]"), " ").replace(Regex("\\s+"), " ").trim().take(40).trim().takeIf { it.length >= 2 }
    }
}
