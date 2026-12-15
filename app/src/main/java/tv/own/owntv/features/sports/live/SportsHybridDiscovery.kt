package tv.own.owntv.features.sports.live

import java.security.MessageDigest
import kotlin.math.abs

/**
 * Pure hybrid-mode rules (unit-tested): which device-feed games become device-only events, and when a
 * backend answer may replace one.
 *
 * A feed match becomes a device event only when:
 *  - its league maps to an enabled GoatTV league whose backend window is loaded ([discover] windows);
 *  - it is not canceled and has a provider id and both team names;
 *  - no backend event already represents it (R4, owner 14 Dec 2026; [Blocker]):
 *     - a backend event the overlay pairs with it ([SportsStatusOverlay.pair]: SAME identity, unique, within
 *       [SportsStatusOverlay.START_TOLERANCE_MS], or a stale card within [SportsStatusOverlay.STALE_PAIR_MS] the feed is
 *       ahead of, TV-listings games included) and whose shown card carries the feed's state ([covers]);
 *     - a not-started feed game: any backend event of the league with possibly the same two teams (either side, SAME
 *       or AMBIGUOUS) within [SportsStatusOverlay.START_TOLERANCE_MS] (a missing upcoming game beats a duplicate);
 *     - a LIVE / DELAYED / FINAL feed game: only a backend card of the SAME two teams (either side) within
 *       [SportsStatusOverlay.START_TOLERANCE_MS] that already shows it live or final. An ambiguous identity, a
 *       TV-listings card or a stale SCHEDULED card never hides a live or final game (never zero cards);
 *  - no other match already produced the same game (feed duplicates).
 * Before R4 any backend event of the pair within [DEDUPE_WINDOW_MS] (12 h; catalog games and ambiguous identities
 * included) hid the feed game, which hid live games behind stale or listing cards (EVENT-TIME-INVESTIGATION Q2).
 *
 * A device event: stable `dev_` id derived from league + provider event id (a moved start time keeps
 * the id), no channels of its own (detail actions = Close only), priority 0 (never Popular). Venue, title (bowl /
 * playoff note) and the broadcasts ESPN lists come from the scoreboard (the backend event carried them before 2 Dec).
 * Team ids come only from the backend team directory ([SportsTeamDirectory]); the team logo is the directory's when it
 * has one, else ESPN's scoreboard logo (a.espncdn.com only; owner 14 Dec 2026: ESPN artwork authorized), the badge as
 * the fallback. Channels come only from the backend channel match ([SportsDiscoveryLinker]) and are
 * verified locally before Watch / Select Channel / Multiscreen offer them. Game Center treats non-`evt_` ids
 * as unavailable without any request ([GameCenterApiSource]).
 */
internal object SportsHybridDiscovery {
    const val DEDUPE_WINDOW_MS = 12 * 3_600_000L
    private const val MAX_NAME = 64
    private val DEVICE_ID = Regex("^dev_[0-9a-f]{20}$")
    private val BACKEND_ID = Regex("^evt_[a-z0-9]{12,32}$")

    data class Discovered(val match: NativeSportsMatch, val event: SportsEvent)

    fun isDeviceEventId(id: String): Boolean = DEVICE_ID.matches(id)

    fun deviceEventId(m: NativeSportsMatch): String {
        val key = m.leagueSlug.trim().lowercase() + '\n' + m.providerEventId.trim()
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(40)
        for (b in digest) {
            val v = b.toInt() and 0xff
            hex.append(Character.forDigit(v shr 4, 16)).append(Character.forDigit(v and 0x0f, 16))
            if (hex.length >= 20) break
        }
        return "dev_" + hex.substring(0, 20)
    }

    /** Why a feed game was not added ([discover]'s `onDropped`, GoatTV Test trace only). */
    enum class Blocker { PAIRED, DUPLICATE, LIVE_CARD, FEED_DUPLICATE }

    /**
     * Device events for [matches] that the backend ([backend]) does not have. [windows]: GoatTV league
     * id → the start-time range whose backend events are loaded (only there can duplicates be ruled out).
     */
    fun discover(
        backend: Collection<SportsEvent>,
        matches: List<NativeSportsMatch>,
        windows: Map<String, LongRange>,
        /** The overlay's clock for the stuck-game check (always passed in production); null = no check. */
        nowMs: Long? = null,
        /** Told each feed game that is not added because an event already represents it (diagnostics only). */
        onDropped: ((match: NativeSportsMatch, byEventId: String, why: Blocker) -> Unit)? = null,
    ): List<Discovered> {
        if (matches.isEmpty() || windows.isEmpty()) return emptyList()
        val backendList = backend.toList()
        val byId = backendList.associateBy { it.id }
        // The overlay's own pairing over the same games: a paired feed game is shown through its backend card.
        val pairedWith = HashMap<NativeSportsMatch, String>()
        SportsStatusOverlay.pair(backendList, matches).forEach { (id, m) -> pairedWith[m] = id }
        val out = ArrayList<Discovered>()
        val ids = HashSet<String>()
        for (m in matches.sortedBy { it.providerEventId }) {
            val league = NativeLeagueMap.goatLeagueId(m.leagueSlug) ?: continue
            val window = windows[league] ?: continue
            if (m.startTimeMs !in window || m.state == NativeMatchState.CANCELED || m.providerEventId.isBlank()) continue
            if (nowMs != null && SportsGameExpiry.isExpired(m, league, nowMs)) continue // stuck "in progress": never shown (P0-c)
            val event = toEvent(m, league) ?: continue
            if (!ids.add(event.id)) continue
            if (m.fight != null) {
                // A fight card: a backend card of the league within 12 h already shows it (cards are days apart).
                val card = backendList.firstOrNull { it.leagueId == league && !it.isTeamEvent && abs(it.startTimeMs - m.startTimeMs) <= DEDUPE_WINDOW_MS }
                if (card != null) { onDropped?.invoke(m, card.id, Blocker.DUPLICATE); continue }
                out += Discovered(m, event)
                continue
            }
            val paired = pairedWith[m]?.let { byId[it] }
            if (paired != null && covers(paired, m)) { onDropped?.invoke(m, paired.id, Blocker.PAIRED); continue }
            val blocker = backendList.firstOrNull { it.leagueId == league && it.id != paired?.id && blocks(it, m) }
            if (blocker != null) {
                onDropped?.invoke(m, blocker.id, if (started(m)) Blocker.LIVE_CARD else Blocker.DUPLICATE)
                continue
            }
            val dup = out.firstOrNull { it.event.leagueId == league && sameGame(it.event, m, SportsStatusOverlay.START_TOLERANCE_MS) }
            if (dup != null) { onDropped?.invoke(m, dup.event.id, Blocker.FEED_DUPLICATE); continue }
            out += Discovered(m, event)
        }
        return out
    }

    private fun started(m: NativeSportsMatch): Boolean =
        m.state == NativeMatchState.IN || m.state == NativeMatchState.DELAYED || m.state == NativeMatchState.POST

    /**
     * The paired backend card shows [m] (R4): the overlay applies the feed's state to it, or the card already shows that
     * state (or a later one: live / delayed for a live game, final for any). A paired card the feed's state cannot reach
     * (a backend POSTPONED / CANCELED card while ESPN plays the game) does not hide the feed game.
     */
    internal fun covers(e: SportsEvent, m: NativeSportsMatch): Boolean {
        if (SportsStatusOverlay.apply(SportsStatusOverlay.oriented(e, m), m, withSchedule = true) != null) return true
        return !started(m) || showsPlay(e, SportsStatusOverlay.statusOf(m.state))
    }

    /** The card already shows a played game at least as far as [target] (never a TV-listings card). */
    private fun showsPlay(e: SportsEvent, target: SportsEventStatus): Boolean {
        if (e.isListingOnly) return false
        if (e.status == SportsEventStatus.FINAL) return true
        val live = e.status == SportsEventStatus.LIVE || e.status == SportsEventStatus.DELAYED
        return live && (target == SportsEventStatus.LIVE || target == SportsEventStatus.DELAYED)
    }

    /** An unpaired backend event [e] hides feed game [m] (R4 rules in the class comment). */
    private fun blocks(e: SportsEvent, m: NativeSportsMatch): Boolean {
        if (abs(e.startTimeMs - m.startTimeMs) > SportsStatusOverlay.START_TOLERANCE_MS) return false
        if (!started(m)) return sameGame(e, m, SportsStatusOverlay.START_TOLERANCE_MS)
        return sameTeams(e, m) && showsPlay(e, SportsStatusOverlay.statusOf(m.state))
    }

    /** Both teams the SAME identity, either orientation (no AMBIGUOUS). */
    private fun sameTeams(e: SportsEvent, m: NativeSportsMatch): Boolean {
        val h = e.home ?: return false
        val a = e.away ?: return false
        return (SportsStatusOverlay.sameTeam(h, m.home) && SportsStatusOverlay.sameTeam(a, m.away)) ||
            (SportsStatusOverlay.sameTeam(h, m.away) && SportsStatusOverlay.sameTeam(a, m.home))
    }

    fun toEvent(m: NativeSportsMatch, leagueId: String): SportsEvent? {
        if (m.fight != null) return fightEvent(m, leagueId)
        val home = team(m.home) ?: return null
        val away = team(m.away) ?: return null
        val status = SportsStatusOverlay.statusOf(m.state)
        val scored = status == SportsEventStatus.LIVE || status == SportsEventStatus.FINAL || status == SportsEventStatus.DELAYED
        return SportsEvent(
            id = deviceEventId(m),
            leagueId = leagueId,
            title = m.title,
            away = if (scored) away.copy(score = SportsStatusOverlay.cleanScore(m.away.score)) else away,
            home = if (scored) home.copy(score = SportsStatusOverlay.cleanScore(m.home.score)) else home,
            startTimeMs = m.startTimeMs,
            status = status,
            statusDetail = if (status == SportsEventStatus.SCHEDULED) null else SportsStatusOverlay.cleanDetail(m.detail),
            venueName = m.venue,
            priority = 0,
            broadcasts = m.broadcasts.map(::feedBroadcast),
            updatedAtMs = m.updatedAtMs,
            channels = emptyList(),
            fight = null,
            // A live score read back from the persistent cache says how old it is until a fresh answer replaces it.
            scoreAsOfMs = if (m.cachedAtMs != null && (status == SportsEventStatus.LIVE || status == SportsEventStatus.DELAYED)) m.cachedAtMs else null,
        )
    }

    /**
     * A backend answer for [candidate] is used only if it is plainly the same game: same league, start within
     * [DEDUPE_WINDOW_MS], and both teams the SAME identity ([SportsStatusOverlay.teamIdentity]; never an
     * abbreviation alone) in exactly one orientation (home↔home and away↔away, or swapped for a listing that
     * flips sides). Both orientations matching means the identities are ambiguous: refused.
     */
    fun acceptsLink(candidate: SportsEvent, linked: SportsEvent): Boolean {
        // A UFC card (4.6.6, no teams): a stored card of the same league within [DEDUPE_WINDOW_MS] is that card (cards are
        // days apart: the same rule [discover] uses to hide a device card behind a backend one).
        if (candidate.fight != null) {
            if (!BACKEND_ID.matches(linked.id) || linked.leagueId != candidate.leagueId || linked.home != null || linked.away != null) return false
            if (abs(linked.startTimeMs - candidate.startTimeMs) > DEDUPE_WINDOW_MS) return false
            // ...and plainly the same card: the same card name, or the same two main-event fighters.
            val sameName = linked.title != null && candidate.title != null &&
                SportsStatusOverlay.norm(linked.title) == SportsStatusOverlay.norm(candidate.title)
            return sameName || sameMainEvent(candidate.fight, linked.fight)
        }
        if (!BACKEND_ID.matches(linked.id) || linked.leagueId != candidate.leagueId || linked.fight != null) return false
        if (abs(linked.startTimeMs - candidate.startTimeMs) > DEDUPE_WINDOW_MS) return false
        val lh = linked.home ?: return false
        val la = linked.away ?: return false
        val ch = candidate.home ?: return false
        val ca = candidate.away ?: return false
        val straight = sameTeam(lh, ch) && sameTeam(la, ca)
        val swapped = sameTeam(lh, ca) && sameTeam(la, ch)
        return straight != swapped
    }

    private fun sameMainEvent(a: SportsFight?, b: SportsFight?): Boolean {
        val x = a?.mainEvent?.fighters?.map { SportsStatusOverlay.norm(it.name) }?.toSet() ?: return false
        val y = b?.mainEvent?.fighters?.map { SportsStatusOverlay.norm(it.name) }?.toSet() ?: return false
        return x.size == 2 && x.none { it.isEmpty() } && x == y
    }

    /** A device UFC card: the card name as the title, no teams, the bouts ([SportsFightUi] shows it unchanged). */
    private fun fightEvent(m: NativeSportsMatch, leagueId: String): SportsEvent? {
        val title = m.title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val status = SportsStatusOverlay.statusOf(m.state)
        return SportsEvent(
            id = deviceEventId(m),
            leagueId = leagueId,
            title = title,
            away = null,
            home = null,
            startTimeMs = m.startTimeMs,
            status = status,
            statusDetail = if (status == SportsEventStatus.SCHEDULED) null else SportsStatusOverlay.cleanDetail(m.detail),
            venueName = m.venue,
            priority = 0,
            broadcasts = m.broadcasts.map(::feedBroadcast),
            updatedAtMs = m.updatedAtMs,
            fight = m.fight,
        )
    }

    /** A feed broadcast as the API's (TV, market from the feed's letter, no network key). */
    internal fun feedBroadcast(b: NativeBroadcast): SportsBroadcast = SportsBroadcast(b.name, "TV", marketName(b.market), null)

    /** The feed's market letter as the API's broadcast market (national when the feed does not say). */
    private fun marketName(m: String?): String = when (m) {
        "H" -> "HOME"
        "A" -> "AWAY"
        "R" -> "REGIONAL"
        else -> "NATIONAL"
    }

    private fun team(c: NativeCompetitor): SportsTeam? {
        val name = c.displayName.trim().take(MAX_NAME).takeIf { it.isNotEmpty() } ?: return null
        return SportsTeam(
            id = null,
            name = name,
            shortName = c.shortDisplayName?.trim()?.take(MAX_NAME)?.takeIf { it.isNotEmpty() },
            abbreviation = c.abbreviation?.trim()?.take(MAX_NAME)?.takeIf { it.isNotEmpty() },
            logoUrl = c.logoUrl,
            score = null,
            record = c.record,
        )
    }

    /**
     * Possibly the same game (either side) within [toleranceMs]: both teams SAME or AMBIGUOUS
     * ([SportsStatusOverlay.teamIdentity]). Used only to decide NOT to add a NOT-STARTED device game (or a feed
     * duplicate), so an ambiguous identity errs towards "already there" (a missing upcoming game beats a duplicate); it
     * never pairs, links or attaches anything, and never hides a live or final game (R4).
     */
    private fun sameGame(e: SportsEvent, m: NativeSportsMatch, toleranceMs: Long): Boolean {
        if (abs(e.startTimeMs - m.startTimeMs) > toleranceMs) return false
        val h = e.home ?: return false
        val a = e.away ?: return false
        return (possibly(h, m.home) && possibly(a, m.away)) || (possibly(h, m.away) && possibly(a, m.home))
    }

    private fun possibly(t: SportsTeam, c: NativeCompetitor): Boolean =
        SportsStatusOverlay.teamIdentity(t.name, t.shortName, t.abbreviation, c.displayName, c.shortDisplayName, c.abbreviation) != TeamIdentity.DIFFERENT

    private fun sameTeam(a: SportsTeam, b: SportsTeam): Boolean =
        SportsStatusOverlay.teamIdentity(a.name, a.shortName, a.abbreviation, b.name, b.shortName, b.abbreviation) == TeamIdentity.SAME
}
