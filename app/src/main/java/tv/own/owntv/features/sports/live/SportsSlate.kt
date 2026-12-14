package tv.own.owntv.features.sports.live

import androidx.compose.runtime.Immutable

/**
 * The last-known-good Sports slate: what the screen renders. Only ever replaced by a newer successful
 * fetch — a failed refresh never blanks it.
 */
@Immutable
data class SportsSlate(
    val leagues: List<SportsLeague>,
    /** Backend `popular[]` order from the most recent /sports/home. */
    val popularIds: List<String>,
    val eventsById: Map<String, SportsEvent>,
    /** Cursor for the next `/sports/events?since=` (already overlapped by the backend). */
    val cursor: String,
    /** Wall-clock time of the last /sports/home load (drives the periodic full reload). */
    val homeLoadedAtMs: Long,
    /** Wall-clock time of the last successful fetch of any kind. */
    val lastSuccessMs: Long,
    /** Ids supplied by extended per-sport fetches since the last /home load (carry-over candidates). */
    val extendedIds: Set<String> = emptySet(),
)

/**
 * A rendered row, events in display order: Popular Events, one league, or one sport group (Soccer:
 * every enabled competition of the sport in a single row; each card keeps its competition label).
 */
@Immutable
data class SportsEventSection(
    val key: String,
    val title: String,
    /** The row's single league; null for Popular and for sport groups (mixed leagues → per-card label). */
    val league: SportsLeague?,
    val events: List<SportsEvent>,
    /** Sport groups: the competitions present in the row, in backend order (row subtitle). */
    val competitions: List<SportsLeague> = emptyList(),
) {
    /**
     * An enabled league / sport with no games right now: rendered as an empty state (P0-c) — one focusable status
     * card, so D-pad Up / Down lands on it and the screen scrolls it into view (it was unreachable before).
     */
    val isEmptyLeague: Boolean get() = key != SportsSlateLogic.POPULAR_KEY && events.isEmpty()
}

/**
 * Why an empty league row is empty (see [SportsSlateLogic.emptyReason]): [LOADING] while a first answer is pending,
 * [NO_GAMES] only once current data confirms it, [STALE] when that confirmation is out of date (refreshing).
 */
enum class SportsEmptyReason { NO_GAMES, LOADING, STALE, UNAVAILABLE, PARTLY_UNAVAILABLE }

internal object SportsSlateLogic {

    /** Mirrors the backend /sports/home window (now-18h … now+48h, plus anything live). */
    const val DAY_MS = 24 * 3_600_000L
    const val HOME_PAST_MS = 18 * 3_600_000L
    const val HOME_FUTURE_MS = 48 * 3_600_000L

    /**
     * Sports loaded with a longer window than /sports/home (fixtures are days apart, so 48h would
     * leave the row nearly empty), and rendered as ONE row however many competitions are enabled.
     * Keyed by sport, never by competition: newly enabled competitions appear without an app update.
     */
    /**
     * Extended windows per sport (look-ahead from now; the look-back is [extendedPastMs]: completed games included).
     *  - soccer 13 days: fixtures are days apart;
     *  - football 7 days: complete weekly slates (Sunday NFL / Saturday NCAAF) even on a Friday,
     *    when /sports/home's 48 h window would show only part of them;
     *  - mma / boxing 13 days: fight cards are a week or more apart.
     * Daily sports (NBA, NCAAB, WNBA, MLB, NHL) keep using /sports/home only.
     * All within the API's 14-day range limit (which also allows the 18 h look-back).
     */
    val EXTENDED_WINDOWS: Map<String, Long> = mapOf(
        "soccer" to 13 * DAY_MS,
        "football" to 7 * DAY_MS,
        "mma" to 13 * DAY_MS,
        "boxing" to 13 * DAY_MS,
    )
    val EXTENDED_SPORTS: Set<String> get() = EXTENDED_WINDOWS.keys

    /** Sports rendered as ONE row across all their competitions (each card keeps its competition label). */
    val GROUPED_SPORTS: Set<String> = setOf("soccer", "mma", "boxing")

    /**
     * Completed games (owner 14 Dec 2026): a FINAL game stays listed at least 24 h after it ENDS. The end is not sent, so
     * a final is kept while its start is within [FINAL_KEEP_MS] + the sport's maximum game length
     * ([SportsGameExpiry.maxGameMs]): about 26.75 h (soccer) to 29 h (baseball) after the start, 31 h for fight cards.
     * A game stuck LIVE is never a final: [SportsGameExpiry] drops it as before.
     */
    const val FINAL_KEEP_MS = 24 * 3_600_000L

    /** How long after its start a FINAL game of [sport] stays listed. */
    fun finalKeepMs(sport: String?): Long = FINAL_KEEP_MS + SportsGameExpiry.maxGameMs(sport, delayed = false)

    /**
     * The device feed's look-back: finals of its leagues for the whole keep, the longest sport included (a UFC card,
     * 7 h: 31 h, the backend's FINALS_PAST_MS).
     */
    val DEVICE_FINAL_LOOKBACK_MS: Long = FINAL_KEEP_MS + SportsGameExpiry.LONGEST_GAME_MS

    /** [e] is a completed game still inside its keep window. */
    fun keepsFinal(e: SportsEvent, sport: String?, nowMs: Long): Boolean =
        e.status == SportsEventStatus.FINAL && e.startTimeMs >= nowMs - finalKeepMs(sport)

    /** [e] still belongs on the screen by time: started within [HOME_PAST_MS], or a final inside its keep window. */
    fun inWindow(e: SportsEvent, sport: String?, nowMs: Long): Boolean =
        e.startTimeMs >= nowMs - HOME_PAST_MS || keepsFinal(e, sport, nowMs)

    /** Estimated end of a game (start + the sport's maximum length): orders completed games, most recent end first. */
    fun estimatedEndMs(e: SportsEvent, sport: String?): Long = e.startTimeMs + SportsGameExpiry.maxGameMs(sport, delayed = false)

    /**
     * Look-back of an extended per-sport fetch: the final keep window, but never past the API's 14-day range
     * ([MAX_RANGE_MS]) together with the sport's look-ahead (soccer / fight cards: 13 days ahead leave about 23 h).
     */
    fun extendedPastMs(sport: String): Long {
        val ahead = EXTENDED_WINDOWS[sport] ?: EXTENDED_FUTURE_MS
        return maxOf(HOME_PAST_MS, minOf(finalKeepMs(sport), MAX_RANGE_MS - ahead - 3_600_000L))
    }

    /** Backend MAX_RANGE_MS (`sports-service/src/core/api.ts`): the longest from..to an events request may ask. */
    const val MAX_RANGE_MS = 14 * DAY_MS

    /** Soccer look-ahead (kept for existing callers/tests). */
    const val EXTENDED_FUTURE_MS = 13 * DAY_MS

    /**
     * Preferred row order. Unlisted rows (other leagues/sports) follow in backend league order, so an
     * unknown future league still appears.
     */
    private val PREFERRED_ROW_ORDER = listOf(
        "league:nfl", "league:ncaaf", "league:nba", "sport:soccer", "sport:mma", "sport:boxing",
        "league:nhl", "league:mlb", "league:wnba", "league:ncaab",
    )

    /** Extended-window sports that have at least one enabled league. */
    fun extendedSports(leagues: List<SportsLeague>): List<String> =
        leagues.mapNotNull { it.sport }.filter { it in EXTENDED_SPORTS }.distinct()

    /** Adds/updates events by id (newer-or-equal [SportsEvent.updatedAtMs] wins), then prunes. */
    fun mergeEvents(slate: SportsSlate, events: List<SportsEvent>, nowMs: Long): SportsSlate {
        if (events.isEmpty()) return slate
        val merged = LinkedHashMap(slate.eventsById)
        for (incoming in events) {
            val existing = merged[incoming.id]
            if (existing == null || incoming.updatedAtMs >= existing.updatedAtMs) merged[incoming.id] = incoming
        }
        return slate.copy(eventsById = prune(merged, nowMs, slate.leagues))
    }

    /** Keeps [previous]'s events of [sport] that [fresh] lacks (an extended fetch failed: last-known-good). */
    fun carryOverSport(fresh: SportsSlate, previous: SportsSlate?, sport: String, nowMs: Long): SportsSlate {
        if (previous == null) return fresh
        val sportLeagues = (fresh.leagues + previous.leagues).filter { it.sport == sport }.map { it.id }.toSet()
        // Only what the previous EXTENDED fetch supplied: /home is authoritative for its own events, so an
        // event it no longer lists is never resurrected by a failed extended fetch.
        val kept = previous.eventsById.values.filter {
            it.id in previous.extendedIds && it.leagueId in sportLeagues && it.id !in fresh.eventsById
        }
        return withExtended(mergeEvents(fresh, kept, nowMs), kept)
    }

    /** Merge an extended per-sport page and remember its ids (for carry-over if a later fetch fails). */
    fun mergeExtended(slate: SportsSlate, events: List<SportsEvent>, nowMs: Long): SportsSlate =
        withExtended(mergeEvents(slate, events, nowMs), events)

    private fun withExtended(slate: SportsSlate, events: List<SportsEvent>): SportsSlate =
        if (events.isEmpty()) slate else slate.copy(extendedIds = slate.extendedIds + events.map { it.id }.filter { it in slate.eventsById })

    /**
     * [previous]: the slate being replaced. Its backend (`evt_`) FINAL games that started before the /home window
     * ([HOME_PAST_MS]; /home cannot list them, so their absence says nothing) and are still inside their keep window
     * ([keepsFinal]) stay: a completed game is listed for at least 24 h after it ends. Device-only games are not carried:
     * the device feed lists its own finals again.
     */
    fun fromHome(home: SportsHomePayload, nowMs: Long, previous: SportsSlate? = null): SportsSlate {
        // Stuck games (P0-c) never enter the slate, whatever the backend sent.
        val events = LinkedHashMap<String, SportsEvent>()
        home.events.filterNot { SportsGameExpiry.isExpired(it, home.leagues, nowMs) }.forEach { events[it.id] = it }
        val leagueIds = home.leagues.mapTo(HashSet()) { it.id }
        previous?.eventsById?.values?.forEach { e ->
            if (e.id !in events && !SportsHybridDiscovery.isDeviceEventId(e.id) && e.leagueId in leagueIds &&
                e.startTimeMs < nowMs - HOME_PAST_MS && keepsFinal(e, SportsGameExpiry.sportOf(e.leagueId, home.leagues), nowMs)
            ) events[e.id] = e
        }
        return SportsSlate(
            leagues = home.leagues,
            popularIds = home.popular.distinct(),
            eventsById = events,
            cursor = home.cursor,
            homeLoadedAtMs = nowMs,
            lastSuccessMs = nowMs,
        )
    }

    /**
     * Merge an incremental `/sports/events?since=` page. The backend cursor deliberately overlaps
     * (30s), so the same event may arrive again: events are keyed by their stable id and an incoming
     * copy only replaces the stored one when it is not older ([SportsEvent.updatedAtMs]). New events
     * are added; events that aged out of the home window are pruned.
     */
    fun mergeDelta(slate: SportsSlate, delta: SportsEventsPayload, nowMs: Long): SportsSlate {
        val merged = LinkedHashMap(slate.eventsById)
        for (incoming in delta.events) {
            val existing = merged[incoming.id]
            if (existing == null || incoming.updatedAtMs >= existing.updatedAtMs) merged[incoming.id] = incoming
        }
        return slate.copy(
            eventsById = prune(merged, nowMs, slate.leagues),
            cursor = delta.cursor,
            lastSuccessMs = nowMs,
        )
    }

    /**
     * Device-side changes ([SportsLiveStore.applyDeviceUpdate]): replaced by id; cursor and backend timing unchanged.
     * Each incoming event was computed by the overlay from the latest backend version it holds plus the newest device
     * answer (exactly what the next refresh would emit), so it replaces what is shown even when the device's own
     * update time is older than the backend's.
     */
    /** Device data leaves the screen ([SportsDeviceUpdate.Revert]): backend versions back, device-only games out. */
    fun revertDevice(slate: SportsSlate, restore: List<SportsEvent>, remove: Set<String>, nowMs: Long): SportsSlate {
        val merged = LinkedHashMap(slate.eventsById)
        merged.keys.removeAll(remove)
        for (e in restore) if (e.id in merged) merged[e.id] = e
        return slate.copy(eventsById = prune(merged, nowMs, slate.leagues))
    }

    fun mergeDevice(slate: SportsSlate, events: List<SportsEvent>, nowMs: Long): SportsSlate {
        if (events.isEmpty()) return slate
        val merged = LinkedHashMap(slate.eventsById)
        for (incoming in events) merged[incoming.id] = incoming
        return slate.copy(eventsById = prune(merged, nowMs, slate.leagues))
    }

    /**
     * Drop events the backend window no longer covers. The since-feed never reports removals, so an
     * event that started more than 18h ago (and isn't still live/delayed) is removed client-side; a FINAL game stays
     * for its keep window ([keepsFinal]: at least 24 h after it ends).
     * A live/delayed game is exempt only while it is not stuck ([SportsGameExpiry], P0-c): past the sport's
     * maximum length + 2 h with no change for 30 min it is dropped, never kept as live and never made FINAL.
     */
    fun prune(events: Map<String, SportsEvent>, nowMs: Long, leagues: List<SportsLeague> = emptyList()): Map<String, SportsEvent> =
        events.filterValues { e ->
            if (SportsGameExpiry.isExpired(e, leagues, nowMs)) return@filterValues false
            e.status == SportsEventStatus.LIVE || e.status == SportsEventStatus.DELAYED ||
                inWindow(e, SportsGameExpiry.sportOf(e.leagueId, leagues), nowMs)
        }

    /**
     * Popular Events (backend `popular[]` order, ids that no longer exist skipped) followed by one row
     * per league in backend league order. Within a league: live first, then upcoming by start time, then
     * completed (most recent end first; a final stays for its keep window, [keepsFinal]). Stuck games ([SportsGameExpiry]) are never listed, also between refreshes.
     *
     * [includeEmptyLeagues] (P0-c; the screen passes it while no search is active): every enabled league (and grouped
     * sport) with no games gets a row with NO events, which the screen renders as a header plus a localized
     * "No games scheduled" line (nothing focusable, so D-pad moves straight past it). Empty rows follow the rows with
     * games, in the same preferred order. Without it (search), leagues with no events are omitted as before.
     */
    /**
     * What an empty league row says. "No games scheduled" is only claimed when the data behind it is believed
     * current. Per league:
     *  - with the device feed ([feed], 4.6.5): its first answer still pending → LOADING ("Loading games…", never
     *    "No games scheduled"); answered and current → NO_GAMES; answered but out of date → STALE; failed / refused →
     *    UNAVAILABLE. A current device answer is evidence on its own, also when the backend's data is down;
     *  - without it (no grant, a league the device does not cover): the app's last refresh failed ([appStale]) or the
     *    backend marks the league's data UNAVAILABLE (failed / stale synchronization) → UNAVAILABLE; unknown (an older
     *    backend, no monitor verdict) is not evidence of a failure, so it keeps NO_GAMES.
     * A row (a sport group such as Soccer covers several competitions): any LOADING → LOADING; every one UNAVAILABLE →
     * UNAVAILABLE; some → PARTLY_UNAVAILABLE; any STALE → STALE; else NO_GAMES.
     */
    fun emptyReason(
        section: SportsEventSection,
        appStale: Boolean,
        feed: Map<String, SportsFeedLeagueStatus> = emptyMap(),
    ): SportsEmptyReason {
        val leagues = section.league?.let { listOf(it) } ?: section.competitions
        if (leagues.isEmpty()) return if (appStale) SportsEmptyReason.UNAVAILABLE else SportsEmptyReason.NO_GAMES
        val verdicts = leagues.map { league ->
            when (feed[league.id]) {
                SportsFeedLeagueStatus.LOADING -> SportsEmptyReason.LOADING
                SportsFeedLeagueStatus.ANSWERED -> SportsEmptyReason.NO_GAMES
                SportsFeedLeagueStatus.STALE -> SportsEmptyReason.STALE
                SportsFeedLeagueStatus.FAILED -> SportsEmptyReason.UNAVAILABLE
                null -> if (appStale || league.dataState == SportsLeagueDataState.UNAVAILABLE) SportsEmptyReason.UNAVAILABLE
                else SportsEmptyReason.NO_GAMES
            }
        }
        val unavailable = verdicts.count { it == SportsEmptyReason.UNAVAILABLE }
        return when {
            SportsEmptyReason.LOADING in verdicts -> SportsEmptyReason.LOADING
            unavailable == verdicts.size -> SportsEmptyReason.UNAVAILABLE
            unavailable > 0 -> SportsEmptyReason.PARTLY_UNAVAILABLE
            SportsEmptyReason.STALE in verdicts -> SportsEmptyReason.STALE
            else -> SportsEmptyReason.NO_GAMES
        }
    }

    fun sections(
        slate: SportsSlate,
        query: String,
        popularTitle: String,
        /** Localized row titles for [GROUPED_SPORTS] (sport → title); missing → capitalized sport id. */
        sportTitles: Map<String, String> = emptyMap(),
        /** The screen's clock for the stuck-game check between refreshes; null = no check (the slate is already pruned). */
        nowMs: Long? = null,
        includeEmptyLeagues: Boolean = false,
    ): List<SportsEventSection> {
        val knownLeagues = slate.leagues.associateBy { it.id }
        // Offline (no successful refresh for a while): the slate's age drops the overtime grace (SportsGameExpiry).
        // A frozen slate also lets a completed game go once its keep window is over.
        val showable: (SportsEvent) -> Boolean = { e ->
            nowMs == null || (!SportsGameExpiry.isExpired(e, slate.leagues, nowMs, slate.lastSuccessMs) &&
                (e.status != SportsEventStatus.FINAL || keepsFinal(e, SportsGameExpiry.sportOf(e.leagueId, slate.leagues), nowMs)))
        }
        val rowOrder = rowOrder(slate.leagues)
        val matches: (SportsEvent) -> Boolean =
            if (query.isBlank()) showable else { e -> showable(e) && matchesQuery(e, query, knownLeagues[e.leagueId]) }
        val out = ArrayList<SportsEventSection>()
        // Popular keeps the backend's popularity order inside each phase, but live and upcoming games always come before
        // completed ones (owner 14 Dec 2026); completed: most recent end first. Search results are these same rows.
        val popular = slate.popularIds.mapNotNull { slate.eventsById[it] }.filter(matches).sortedWith(popularOrder(slate.leagues))
        if (popular.isNotEmpty()) out += SportsEventSection(POPULAR_KEY, popularTitle, null, popular)

        val byLeague = slate.eventsById.values.filter(matches).groupBy { it.leagueId }
        val orderedLeagueIds = slate.leagues.map { it.id } + byLeague.keys.filter { it !in knownLeagues }.sorted()
        val rows = ArrayList<SportsEventSection>()
        val groups = LinkedHashMap<String, MutableList<String>>() // sport → league ids in backend order
        for (leagueId in orderedLeagueIds) {
            val events = byLeague[leagueId].orEmpty()
            if (events.isEmpty() && !includeEmptyLeagues) continue
            val league = knownLeagues[leagueId]
            val sport = league?.sport
            if (sport != null && sport in GROUPED_SPORTS) {
                groups.getOrPut(sport) {
                    rows += SportsEventSection("sport:$sport", "", null, emptyList()) // filled below
                    ArrayList()
                } += leagueId
                continue
            }
            rows += SportsEventSection("league:$leagueId", league?.shortName ?: leagueId.uppercase(), league, events.sortedWith(rowOrder))
        }
        val filled = rows.map { row ->
            if (!row.key.startsWith("sport:")) return@map row
            val sport = row.key.removePrefix("sport:")
            val leagueIds = groups.getValue(sport)
            val sportEvents = leagueIds.flatMap { byLeague[it].orEmpty() }.sortedWith(rowOrder)
            SportsEventSection(
                key = row.key,
                title = sportTitles[sport] ?: sport.replaceFirstChar { it.uppercase() },
                league = null,
                events = sportEvents,
                // An empty group lists every enabled competition; a filled one only those with games.
                competitions = leagueIds.filter { sportEvents.isEmpty() || byLeague[it].orEmpty().isNotEmpty() }.mapNotNull { knownLeagues[it] },
            )
        }
        val rank = { key: String -> PREFERRED_ROW_ORDER.indexOf(key).let { if (it < 0) Int.MAX_VALUE else it } }
        // Stable: rows with games first, then empty rows; each in the preferred order, then backend order.
        out += filled.withIndex()
            .sortedWith(
                compareBy<IndexedValue<SportsEventSection>> { if (it.value.events.isEmpty()) 1 else 0 }
                    .thenBy { rank(it.value.key) }
                    .thenBy { it.index },
            )
            .map { it.value }
        return out
    }

    /**
     * Row order (owner 14 Dec 2026): 1 live, 2 upcoming (soonest first; postponed after), 3 completed, most recently
     * ENDED first ([estimatedEndMs]: start + the sport's maximum length, so a long game that started earlier but ended
     * later in a mixed row is first).
     */
    private fun phaseRank(e: SportsEvent): Int = when (e.status) {
        SportsEventStatus.LIVE, SportsEventStatus.DELAYED -> 0
        SportsEventStatus.SCHEDULED, SportsEventStatus.UNKNOWN -> 1
        SportsEventStatus.POSTPONED -> 2
        SportsEventStatus.FINAL, SportsEventStatus.CANCELED -> 3
    }

    /** Popular: phase first (live, upcoming, postponed, completed); stable, so popularity order stays within a phase. */
    internal fun popularOrder(leagues: List<SportsLeague>): Comparator<SportsEvent> {
        val end = { e: SportsEvent -> estimatedEndMs(e, SportsGameExpiry.sportOf(e.leagueId, leagues)) }
        return compareBy<SportsEvent> { phaseRank(it) }.thenComparator { a, b ->
            if (phaseRank(a) == 3) end(b).compareTo(end(a)) else 0
        }
    }

    internal fun rowOrder(leagues: List<SportsLeague>): Comparator<SportsEvent> {
        val end = { e: SportsEvent -> estimatedEndMs(e, SportsGameExpiry.sportOf(e.leagueId, leagues)) }
        return compareBy<SportsEvent> { phaseRank(it) }.thenComparator { a, b ->
            // upcoming: soonest first; completed: most recent end first
            if (a.status == SportsEventStatus.FINAL || a.status == SportsEventStatus.CANCELED) end(b).compareTo(end(a))
            else a.startTimeMs.compareTo(b.startTimeMs)
        }.thenBy { it.id }
    }

    /**
     * Search across team name / short name / abbreviation, event title and competition name / short
     * name (case-insensitive; every term must match).
     */
    fun matchesQuery(e: SportsEvent, query: String, league: SportsLeague? = null): Boolean {
        val terms = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return true
        val haystack = buildList {
            add(e.title)
            for (t in listOfNotNull(e.home, e.away)) { add(t.name); add(t.shortName); add(t.abbreviation) }
            add(league?.name); add(league?.shortName)
        }.filterNotNull().joinToString(" ").lowercase()
        return terms.all { haystack.contains(it) }
    }

    const val POPULAR_KEY = "popular"

    /** Bounds of [nextExpiryCheckDelayMs]. */
    const val MIN_EXPIRY_CHECK_MS = 1_000L
    const val MAX_EXPIRY_CHECK_MS = 5 * 60_000L

    /**
     * How long the screen may keep its rows before re-checking expiry ([sections] with a new now): until the next game on
     * [slate] would expire if nothing changes, within [[MIN_EXPIRY_CHECK_MS], [MAX_EXPIRY_CHECK_MS]]. Without it a frozen
     * slate (offline: every refresh fails, so the slate object never changes) kept a finished game LIVE indefinitely,
     * because the rows were only recomputed when the slate changed.
     */
    fun nextExpiryCheckDelayMs(slate: SportsSlate, nowMs: Long): Long {
        var next = Long.MAX_VALUE
        for (e in slate.eventsById.values) {
            val at = SportsGameExpiry.expiresAtMs(e, SportsGameExpiry.sportOf(e.leagueId, slate.leagues), slate.lastSuccessMs) ?: continue
            if (at > nowMs && at < next) next = at
        }
        if (next == Long.MAX_VALUE) return MAX_EXPIRY_CHECK_MS
        return (next - nowMs).coerceIn(MIN_EXPIRY_CHECK_MS, MAX_EXPIRY_CHECK_MS)
    }
}
