package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * 4.6.6 perf fix 4: [SportsTeamDirectory] matches through a per-league index ([TeamIndex]) with every answer (found or
 * not) cached per directory version, instead of scanning the whole directory per unresolved team on every pass. The
 * resolutions must be exactly the old algorithm's ([Reference] below is the 4.6.5 code, verbatim in behaviour).
 */
class SportsTeamDirectoryIndexTest {

    private fun team(id: String?, name: String, short: String?, abbr: String?, logo: String? = null) =
        SportsTeam(id = id, name = name, shortName = short, abbreviation = abbr, logoUrl = logo, score = null, paletteIndex = id?.length, artAbbreviation = abbr)

    /**
     * 160 NCAAB-like directory teams: D1 schools (some sharing a short name or an abbreviation, the "SOU" problem), a
     * duplicate record of one id, two different ids with the same full name (ambiguous), records without an id, and
     * punctuation / case variants the normaliser folds.
     */
    private val directory: List<SportsTeam> = buildList {
        val mascots = listOf("Tigers", "Bulldogs", "Wildcats", "Eagles", "Bears", "Panthers", "Lions", "Jaguars", "Rams", "Owls")
        for (i in 0 until 140) {
            val mascot = mascots[i % mascots.size]
            add(team("ncaab.t$i", "State $i $mascot", mascot, "S${i % 37}", logo = "https://logo/$i.png"))
        }
        add(team("ncaab.sou", "Southern Jaguars", "Jaguars", "SOU"))
        add(team("ncaab.gram", "Grambling State Tigers", "Tigers", "SOU")) // same abbreviation, other school
        add(team("ncaab.t5", "State 5 Panthers", "Panthers", "S5")) // a second record of an id
        add(team("ncaab.dupA", "Twin City Owls", "Owls", "TCO"))
        add(team("ncaab.dupB", "Twin City Owls", "Owls", "TCU")) // same full name, different id: ambiguous
        add(team(null, "No Id Rams", "Rams", "NIR")) // never matched
        add(team("ncaab.amp", "St. Mary's (CA) Gaels", "Gaels", "SMC"))
        add(team("ncaab.case", "UC-SANTA BARBARA gauchos", "Gauchos", "UCSB"))
        for (i in 0 until 12) add(team("ncaab.x$i", "Extra $i Hawks", "Hawks", "X$i"))
    }

    /** 111 device teams: exact names, abbreviation + short name matches, abbreviation-only (never), non-D1 schools. */
    private val queries: List<SportsTeam> = buildList {
        val r = Random(4660)
        for (i in 0 until 60) add(team(null, "State ${r.nextInt(150)} ${listOf("Tigers", "Bulldogs", "Owls").random(r)}", null, null))
        for (i in 0 until 20) add(team(null, "Somewhere Else $i", listOf("Tigers", "Bears", "Rams", "Hawks").random(r), "S${r.nextInt(40)}"))
        add(team(null, "Southern", "Jaguars", "SOU")) // abbreviation + short name: SAME
        add(team(null, "Grambling", "Tigers", "SOU"))
        add(team(null, "Mystery", "Hornets", "SOU")) // abbreviation only: never
        add(team(null, "State 5 Panthers", null, null)) // one id in two records: a match
        add(team(null, "Twin City Owls", null, null)) // two ids: ambiguous, no match
        add(team(null, "No Id Rams", "Rams", "NIR"))
        add(team(null, "St Marys CA Gaels", null, null))
        add(team(null, "uc santa barbara Gauchos", null, null))
        add(team(null, "", "Hawks", "X3"))
        add(team(null, "Extra 3 Hawks", "", ""))
        for (i in 0 until 21) add(team(null, "Division II College $i", "Knights", "D2$i")) // non-D1: nothing to find
        assertEquals(111, size)
    }

    @Test fun theIndexAnswersExactlyLikeTheListScan() {
        val index = TeamIndex(directory)
        for (q in queries) {
            val expected = SportsTeamDirectory.match(q, directory)
            assertEquals(q.toString(), expected, index.match(q))
            assertEquals("a cached answer is the same: $q", expected, index.match(q))
        }
        // and on shuffled directories (order decides which record of an id is returned)
        repeat(5) { seed ->
            val shuffled = directory.shuffled(Random(seed))
            val i = TeamIndex(shuffled)
            for (q in queries) assertEquals(SportsTeamDirectory.match(q, shuffled), i.match(q))
        }
        assertNotNull(index.match(team(null, "Southern", "Jaguars", "SOU")))
        assertNull(index.match(team(null, "Mystery", "Hornets", "SOU")))
        assertNull(index.match(team(null, "Twin City Owls", null, null)))
    }

    private fun event(i: Int, home: SportsTeam, away: SportsTeam, league: String = "ncaab", id: String = "dev_%020x".format(i)) = SportsEvent(
        id = id, leagueId = league, status = SportsEventStatus.SCHEDULED, startTimeMs = 1_000L * i, statusDetail = null,
        home = home, away = away, title = null, broadcasts = emptyList(), venueName = null, priority = 50, updatedAtMs = 0L,
    )

    /** NCAAB: the league list is the first 100 teams (truncated, so unresolved teams are looked up by name). */
    private class Backend(val all: List<SportsDirectoryTeam>) {
        var calls = 0
        val fetch: suspend (String, String?) -> SportsApiResult<List<SportsDirectoryTeam>> = { league, q ->
            calls++
            val inLeague = all.filter { it.leagueId == league }
            SportsApiResult.Success(
                if (q == null) inLeague.take(SportsTeamDirectory.LEAGUE_PAGE_LIMIT)
                else inLeague.filter { SportsStatusOverlay.norm(it.team.name).contains(SportsStatusOverlay.norm(q).take(8)) },
            )
        }
    }

    @Test fun resolveGivesTheSameEventsAsTheOldAlgorithmOverManyPasses() = runBlocking {
        val all = directory.map { SportsDirectoryTeam("ncaab", it) } + SportsDirectoryTeam("nba", team("nba.bos", "Boston Celtics", "Celtics", "BOS"))
        val newBackend = Backend(all)
        val oldBackend = Backend(all)
        val fresh = SportsTeamDirectory(newBackend.fetch)
        val old = Reference(oldBackend.fetch)
        val events = queries.chunked(2).mapIndexed { i, pair -> event(i, pair[0], pair.getOrElse(1) { team(null, "Unlisted Opponent", null, null) }) } +
            event(900, team(null, "Boston Celtics", "Celtics", "BOS"), team(null, "Nowhere", null, null), league = "nba") +
            event(901, team("ncaab.t1", "State 1 Bulldogs", "Bulldogs", "S1"), team(null, "State 2 Wildcats", null, null), id = "evt_backend")
        var now = 1_000_000L
        // Device-only passes (no requests), refresh passes (league lists + up to 6 look-ups each), then past every TTL.
        val schedule = listOf(false, true, false, true, true, false, true, true, true, true, true, false)
        for ((pass, ask) in schedule.withIndex()) {
            if (pass == schedule.size - 2) now += SportsTeamDirectory.LOOKUP_TTL_MS // look-ups and lists expire
            val a = fresh.resolve(events, now, ask)
            val b = old.resolve(events, now, ask)
            assertEquals("pass $pass", b, a)
            now += 30_000
        }
        assertEquals(oldBackend.calls, newBackend.calls) // the same requests
        assertTrue(fresh.requests > 0)
        val resolved = fresh.resolve(events, now, askBackend = false)
        assertTrue(resolved.any { it.home?.id != null || it.away?.id != null })
    }

    @Test fun aCachedNoMatchIsForgottenWhenTheDirectoryChanges() = runBlocking {
        // A long college list without "Late Addition Owls": a device-only pass finds nothing (answer cached).
        val missing = team("ncaab.late", "Late Addition Owls", "Owls", "LAO")
        val list = (0 until 100).map { SportsDirectoryTeam("ncaab", team("ncaab.f$it", "Filler $it Ducks", "Ducks", "F$it")) }
        var withLate = false
        val directory = SportsTeamDirectory { _, q ->
            SportsApiResult.Success(if (q == null) list else if (withLate) listOf(SportsDirectoryTeam("ncaab", missing)) else emptyList())
        }
        val e = event(1, team(null, "Late Addition Owls", null, null), team(null, "Filler 3 Ducks", null, null))
        val t0 = 5_000_000L
        val first = directory.resolve(listOf(e), t0, askBackend = true).single()
        assertNull(first.home!!.id) // the look-up answered nothing
        assertEquals("ncaab.f3", first.away!!.id)
        assertNull(directory.resolve(listOf(e), t0 + 1_000, askBackend = false).single().home!!.id) // cached "no match"

        // The backend learns the team; once the look-up is asked again (after its TTL) the new answer is used at once.
        withLate = true
        val later = t0 + SportsTeamDirectory.LOOKUP_TTL_MS + 1
        assertEquals("ncaab.late", directory.resolve(listOf(e), later, askBackend = true).single().home!!.id)
        assertEquals("ncaab.late", directory.resolve(listOf(e), later + 1_000, askBackend = false).single().home!!.id)
    }

    /** The 4.6.5 [SportsTeamDirectory] (list scans, no index, no cache), kept here as the reference behaviour. */
    private class Reference(private val fetch: suspend (String, String?) -> SportsApiResult<List<SportsDirectoryTeam>>) {
        private class LeagueList(val atMs: Long, val teams: List<SportsTeam>, val truncated: Boolean)
        private class Lookup(val atMs: Long, val teams: List<SportsTeam>)
        private val leagues = HashMap<String, LeagueList>()
        private val leagueAttempts = HashMap<String, Long>()
        private val lookups = LinkedHashMap<String, Lookup>()

        suspend fun resolve(events: List<SportsEvent>, nowMs: Long, askBackend: Boolean): List<SportsEvent> {
            val targets = events.filter { SportsHybridDiscovery.isDeviceEventId(it.id) && needs(it) }
            if (targets.isEmpty()) return events
            if (askBackend) load(targets, nowMs)
            return events.map { e -> if (e in targets) attach(e, nowMs) else e }
        }

        private fun needs(e: SportsEvent): Boolean = (e.home != null && e.home.id == null) || (e.away != null && e.away.id == null)

        private suspend fun load(targets: List<SportsEvent>, nowMs: Long) {
            var lookupsLeft = SportsTeamDirectory.MAX_LOOKUPS_PER_PASS
            for (league in targets.map { it.leagueId }.distinct()) {
                val list = leagues[league]
                val due = list == null || nowMs - list.atMs !in 0 until SportsTeamDirectory.LEAGUE_TTL_MS
                val tried = leagueAttempts[league]
                if (due && (tried == null || nowMs - tried !in 0 until SportsTeamDirectory.RETRY_MS)) {
                    leagueAttempts[league] = nowMs
                    val r = fetch(league, null)
                    if (r is SportsApiResult.Success) {
                        leagues[league] = LeagueList(nowMs, r.value.filter { it.leagueId == league }.map { it.team }, r.value.size >= SportsTeamDirectory.LEAGUE_PAGE_LIMIT)
                    }
                }
            }
            for (e in targets) for (t in listOfNotNull(e.away, e.home)) {
                if (lookupsLeft <= 0) return
                if (t.id != null) continue
                val list = leagues[e.leagueId] ?: continue
                if (SportsTeamDirectory.match(t, list.teams) != null || !list.truncated) continue
                val q = SportsTeamDirectory.query(t) ?: continue
                val key = e.leagueId + "|" + q
                val held = lookups[key]
                if (held != null && nowMs - held.atMs in 0 until SportsTeamDirectory.LOOKUP_TTL_MS) continue
                lookupsLeft--
                val r = fetch(e.leagueId, q)
                lookups[key] = Lookup(nowMs, (r as? SportsApiResult.Success)?.value.orEmpty().filter { it.leagueId == e.leagueId }.map { it.team })
                if (lookups.size > 500) lookups.keys.take(lookups.size - 500).forEach(lookups::remove)
            }
        }

        private fun attach(e: SportsEvent, nowMs: Long): SportsEvent {
            val candidates = leagues[e.leagueId]?.teams.orEmpty() +
                lookups.filterKeys { it.startsWith(e.leagueId + "|") }.values.filter { nowMs - it.atMs in 0 until SportsTeamDirectory.LOOKUP_TTL_MS }.flatMap { it.teams }
            if (candidates.isEmpty()) return e
            val pool = candidates.distinctBy { it.id ?: it.name }
            return e.copy(home = e.home?.let { withIdentity(it, pool) }, away = e.away?.let { withIdentity(it, pool) })
        }

        private fun withIdentity(t: SportsTeam, pool: List<SportsTeam>): SportsTeam {
            if (t.id != null) return t
            val d = SportsTeamDirectory.match(t, pool) ?: return t
            return t.copy(id = d.id, abbreviation = t.abbreviation ?: d.abbreviation, logoUrl = d.logoUrl ?: t.logoUrl, logoApproved = d.logoApproved, paletteIndex = d.paletteIndex, artAbbreviation = d.artAbbreviation ?: d.abbreviation)
        }
    }
}
