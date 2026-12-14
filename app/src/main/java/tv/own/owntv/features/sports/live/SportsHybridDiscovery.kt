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
 *  - no backend event of that league has the same two teams (either side, loose name match) within
 *    [DEDUPE_WINDOW_MS]: when in doubt the game is NOT added (a missing game beats a duplicate);
 *  - no other match already produced the same game (feed duplicates).
 *
 * A device event: stable `dev_` id derived from league + provider event id (a moved start time keeps
 * the id), no channels of its own (detail actions = Close only), no broadcasts, priority 0 (never Popular).
 * Team ids and logos come only from the backend team directory ([SportsTeamDirectory]), never from the feed. Channels come only from the backend channel match ([SportsDiscoveryLinker]) and are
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
    ): List<Discovered> {
        if (matches.isEmpty() || windows.isEmpty()) return emptyList()
        val out = ArrayList<Discovered>()
        val ids = HashSet<String>()
        for (m in matches.sortedBy { it.providerEventId }) {
            val league = NativeLeagueMap.goatLeagueId(m.leagueSlug) ?: continue
            val window = windows[league] ?: continue
            if (m.startTimeMs !in window || m.state == NativeMatchState.CANCELED || m.providerEventId.isBlank()) continue
            if (nowMs != null && SportsGameExpiry.isExpired(m, league, nowMs)) continue // stuck "in progress": never shown (P0-c)
            val event = toEvent(m, league) ?: continue
            if (!ids.add(event.id)) continue
            if (backend.any { it.leagueId == league && sameGame(it, m, DEDUPE_WINDOW_MS) }) continue
            if (out.any { it.event.leagueId == league && sameGame(it.event, m, SportsStatusOverlay.START_TOLERANCE_MS) }) continue
            out += Discovered(m, event)
        }
        return out
    }

    fun toEvent(m: NativeSportsMatch, leagueId: String): SportsEvent? {
        val home = team(m.home) ?: return null
        val away = team(m.away) ?: return null
        val status = SportsStatusOverlay.statusOf(m.state)
        val scored = status == SportsEventStatus.LIVE || status == SportsEventStatus.FINAL || status == SportsEventStatus.DELAYED
        return SportsEvent(
            id = deviceEventId(m),
            leagueId = leagueId,
            title = null,
            away = if (scored) away.copy(score = SportsStatusOverlay.cleanScore(m.away.score)) else away,
            home = if (scored) home.copy(score = SportsStatusOverlay.cleanScore(m.home.score)) else home,
            startTimeMs = m.startTimeMs,
            status = status,
            statusDetail = if (status == SportsEventStatus.SCHEDULED) null else SportsStatusOverlay.cleanDetail(m.detail),
            venueName = null,
            priority = 0,
            broadcasts = emptyList(),
            updatedAtMs = m.updatedAtMs,
            channels = emptyList(),
            fight = null,
        )
    }

    /**
     * A backend answer for [candidate] is used only if it is plainly the same game: same league, start within
     * [DEDUPE_WINDOW_MS], and both teams the SAME identity ([SportsStatusOverlay.teamIdentity]; never an
     * abbreviation alone) in exactly one orientation (home↔home and away↔away, or swapped for a listing that
     * flips sides). Both orientations matching means the identities are ambiguous: refused.
     */
    fun acceptsLink(candidate: SportsEvent, linked: SportsEvent): Boolean {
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

    private fun team(c: NativeCompetitor): SportsTeam? {
        val name = c.displayName.trim().take(MAX_NAME).takeIf { it.isNotEmpty() } ?: return null
        return SportsTeam(
            id = null,
            name = name,
            shortName = c.shortDisplayName?.trim()?.take(MAX_NAME)?.takeIf { it.isNotEmpty() },
            abbreviation = c.abbreviation?.trim()?.take(MAX_NAME)?.takeIf { it.isNotEmpty() },
            logoUrl = null,
            score = null,
        )
    }

    /**
     * Possibly the same game (either side) within [toleranceMs]: both teams SAME or AMBIGUOUS
     * ([SportsStatusOverlay.teamIdentity]). Used only to decide NOT to add a device game, so an ambiguous identity
     * errs towards "already there" (a missing game beats a duplicate); it never pairs, links or attaches anything.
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
