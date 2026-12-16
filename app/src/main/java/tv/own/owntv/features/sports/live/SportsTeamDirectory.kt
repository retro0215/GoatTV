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
    private class LeagueList(val atMs: Long, val teams: List<SportsTeam>, val truncated: Boolean) {
        /** [teams] indexed for [match] (built once per answer). */
        val index by lazy(LazyThreadSafetyMode.NONE) { TeamIndex(teams) }
    }
    private class Lookup(val atMs: Long, val teams: List<SportsTeam>)

    private val leagues = HashMap<String, LeagueList>()
    private val leagueAttempts = HashMap<String, Long>()
    private val lookups = LinkedHashMap<String, Lookup>()

    /**
     * 4.6.6 perf: the candidate pool of each league (its list plus the name look-ups still valid), indexed, with every
     * team's answer (found or not) cached. Valid while [version] is unchanged and the same look-ups are valid; any
     * change to the directory builds it again. Without it every pass scanned the whole directory per unresolved team.
     */
    private class Pool(val version: Long, val lookupKeys: List<String>, val index: TeamIndex)
    private val pools = HashMap<String, Pool>()
    /** Bumped whenever a league list or a look-up answer is stored or dropped. */
    private var version = 0L

    /** Requests sent (tests, diagnostics). */
    @Volatile var requests: Int = 0
        private set

    /** [events] with directory identity attached to device-game teams; asks the backend only when [askBackend]. */
    suspend fun resolve(events: List<SportsEvent>, nowMs: Long, askBackend: Boolean): List<SportsEvent> {
        val targets = events.filter { SportsHybridDiscovery.isDeviceEventId(it.id) && needs(it) }
        if (targets.isEmpty()) return events
        if (askBackend) load(targets, nowMs)
        // By identity: a content-equal event is a target too, so this is the same set as `e in targets` without the
        // deep comparison of every event with every target.
        val targetSet = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<SportsEvent, Boolean>()).apply { addAll(targets) }
        return events.map { e -> if (e in targetSet) attach(e, nowMs) else e }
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
                    version++
                }
            }
        }
        // Long directories (college) come back truncated: unresolved teams are asked by name, a few per refresh.
        for (e in targets) for (t in listOfNotNull(e.away, e.home)) {
            if (lookupsLeft <= 0) return
            if (t.id != null) continue
            val list = leagues[e.leagueId] ?: continue
            if (!list.truncated || list.index.match(t) != null) continue
            val q = query(t) ?: continue
            val key = e.leagueId + "|" + q
            val held = lookups[key]
            if (held != null && nowMs - held.atMs in 0 until LOOKUP_TTL_MS) continue
            lookupsLeft--
            requests++
            val r = fetch(e.leagueId, q)
            lookups[key] = Lookup(nowMs, (r as? SportsApiResult.Success)?.value.orEmpty().filter { it.leagueId == e.leagueId }.map { it.team })
            if (lookups.size > MAX_LOOKUPS_HELD) lookups.keys.take(lookups.size - MAX_LOOKUPS_HELD).forEach(lookups::remove)
            version++
        }
    }

    private fun attach(e: SportsEvent, nowMs: Long): SportsEvent {
        val pool = pool(e.leagueId, nowMs) ?: return e
        return e.copy(home = e.home?.let { withIdentity(it, pool) }, away = e.away?.let { withIdentity(it, pool) })
    }

    /** The league's indexed candidate pool at [nowMs] (same teams, same order as before), or null when it has none. */
    private fun pool(leagueId: String, nowMs: Long): TeamIndex? {
        val prefix = leagueId + "|"
        val valid = lookups.entries.filter { (k, l) -> k.startsWith(prefix) && nowMs - l.atMs in 0 until LOOKUP_TTL_MS }
        val keys = valid.map { it.key }
        val held = pools[leagueId]
        val index = if (held != null && held.version == version && held.lookupKeys == keys) held.index else {
            val candidates = leagues[leagueId]?.teams.orEmpty() + valid.flatMap { it.value.teams }
            TeamIndex(candidates.distinctBy { it.id ?: it.name }).also { pools[leagueId] = Pool(version, keys, it) }
        }
        return index.takeIf { it.teams.isNotEmpty() }
    }

    private fun withIdentity(t: SportsTeam, pool: TeamIndex): SportsTeam {
        if (t.id != null) return t
        val d = pool.match(t) ?: return t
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

        /** The single directory team with the SAME identity as [t], or null (none, or ambiguous). [TeamIndex.match] gives the same answer faster. */
        fun match(t: SportsTeam, directory: List<SportsTeam>): SportsTeam? =
            directory.filter {
                it.id != null && SportsStatusOverlay.teamIdentity(t.name, t.shortName, t.abbreviation, it.name, it.shortName, it.abbreviation) == TeamIdentity.SAME
            }.distinctBy { it.id }.singleOrNull()

        /** The `q` sent for a name look-up: the full team name, cleaned to the backend's 2-40 character rule. */
        fun query(t: SportsTeam): String? =
            t.name.replace(Regex("[%_\\\\]"), " ").replace(Regex("\\s+"), " ").trim().take(40).trim().takeIf { it.length >= 2 }
    }
}

/**
 * [SportsTeamDirectory.match] over a fixed [teams] list, indexed by normalised full name and by (abbreviation, short name),
 * with each team's answer (found or not) remembered. Same rule, same answer: SAME identity means equal non-empty
 * normalised full names, or equal non-empty normalised abbreviations AND short names ([SportsStatusOverlay.teamIdentity]);
 * exactly one directory id among those, else null.
 */
internal class TeamIndex(val teams: List<SportsTeam>) {
    private val byName = HashMap<String, MutableList<Int>>()
    private val byAbbrShort = HashMap<String, MutableList<Int>>()
    private val answers = HashMap<String, Answer>()

    private class Answer(val team: SportsTeam?)

    init {
        teams.forEachIndexed { i, d ->
            if (d.id == null) return@forEachIndexed // never a match
            SportsStatusOverlay.norm(d.name).takeIf { it.isNotEmpty() }?.let { byName.getOrPut(it) { ArrayList(1) }.add(i) }
            abbrShortKey(d.abbreviation, d.shortName)?.let { byAbbrShort.getOrPut(it) { ArrayList(1) }.add(i) }
        }
    }

    fun match(t: SportsTeam): SportsTeam? {
        val name = SportsStatusOverlay.norm(t.name)
        val abbrShort = abbrShortKey(t.abbreviation, t.shortName)
        val key = name + SEP + abbrShort.orEmpty()
        answers[key]?.let { return it.team }
        val hits = java.util.TreeSet<Int>()
        if (name.isNotEmpty()) byName[name]?.let(hits::addAll)
        if (abbrShort != null) byAbbrShort[abbrShort]?.let(hits::addAll)
        // Directory order, distinct ids: exactly one id is a match (the first team with it, as in the list scan).
        var found: SportsTeam? = null
        for (i in hits) {
            val d = teams[i]
            if (found == null) found = d
            else if (d.id != found.id) { found = null; break }
        }
        answers[key] = Answer(found)
        return found
    }

    private fun abbrShortKey(abbr: String?, short: String?): String? {
        val a = SportsStatusOverlay.norm(abbr)
        val s = SportsStatusOverlay.norm(short)
        return if (a.isEmpty() || s.isEmpty()) null else a + SEP + s
    }

    private companion object {
        const val SEP = '\u0001'
    }
}
