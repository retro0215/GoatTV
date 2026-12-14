package tv.own.owntv.features.sports.live

/**
 * Provider-independent live-status feed (scores / game state) that can be laid over the GoatTV
 * Sports API slate ([withStatusOverlay]). Its shape follows OwnTV's native Sports model
 * (league slug + match state PRE / IN / POST + competitors with display name, short name,
 * abbreviation and score), so an OwnTV-style source can plug in without touching the Sports UI.
 *
 * The GoatTV Sports API stays the source of truth for ids, channels and Game Center: in overlay mode
 * a feed only changes status, status detail and scores of events the API already returned; in hybrid
 * mode ([SportsHybridFeature]) it may also add games the API lacks, as device-only events (`dev_` id,
 * no Game Center). Their channels come only from the backend's channel match ([SportsDiscoveryLinker],
 * SB-069 Option C, separately gated) and are verified locally like every backend channel.
 *
 * The ESPN implementation ([EspnSportsStatusFeed]) is wired only when the SPORTS_ESPN_NETWORK build gate
 * is on, which is false in every build until the access requirements are resolved; otherwise
 * [SportsStatusFeed.Disabled] is used.
 */
interface SportsStatusFeed {
    /** Matches for [leagueIds] (GoatTV league ids) starting in [fromMs, toMs]. Throwing = unavailable. */
    suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long): List<NativeSportsMatch>

    /**
     * Scheduled feeds ([EspnSportsStatusFeed] with its own request scheduler): grows every time new data is stored,
     * so the screen applies it at once ([SportsLiveStore.applyDeviceUpdate]). Null = data only changes in [matches].
     */
    val revision: kotlinx.coroutines.flow.StateFlow<Long>? get() = null

    /** Runs the feed's request scheduler until cancelled (while Sports is on screen). No-op for unscheduled feeds. */
    suspend fun runScheduler() = Unit

    /** The default: no feed, nothing is ever overlaid. */
    object Disabled : SportsStatusFeed {
        override suspend fun matches(leagueIds: Set<String>, fromMs: Long, toMs: Long): List<NativeSportsMatch> = emptyList()
    }
}

/** OwnTV-compatible match state (ESPN-style "pre" / "in" / "post" plus the special outcomes). */
enum class NativeMatchState { PRE, IN, POST, DELAYED, POSTPONED, CANCELED }

/**
 * A TV / streaming broadcast as the feed lists it (radio is never included). [market]: "N" national, "H" home,
 * "A" away, "R" regional, or null when the feed does not say. Used only for the backend channel match.
 */
data class NativeBroadcast(val name: String, val market: String?)

data class NativeCompetitor(
    val displayName: String,
    val shortDisplayName: String?,
    val abbreviation: String?,
    val score: String?,
    /** Overall win-loss record as the feed states it ("15-8", "17-10-1"); null when not stated. */
    val record: String? = null,
    /** Points per period as stated (played games only); empty when not stated. */
    val lineScores: List<String?> = emptyList(),
    /** ESPN team logo (`team.logo` / `team.logos[0].href`), a.espncdn.com only; the badge is the fallback. */
    val logoUrl: String? = null,
)

/**
 * One match from a native feed. [providerEventId] is kept for diagnostics only: it is never sent
 * to the GoatTV backend or shown, and it is NOT used to find the GoatTV event (the app never sees
 * provider ids; events are paired by league, both teams and start time).
 */
data class NativeSportsMatch(
    val providerEventId: String,
    /** Provider league slug, e.g. "college-football", "mens-college-basketball". */
    val leagueSlug: String,
    val startTimeMs: Long,
    val state: NativeMatchState,
    /** Short provider status text ("Q3 4:12", "Halftime", "Final/OT"). */
    val detail: String?,
    val home: NativeCompetitor,
    val away: NativeCompetitor,
    /** When the feed produced this state; an overlay never applies data older than the API event. */
    val updatedAtMs: Long,
    /** Listed broadcasts (radio excluded), at most [MAX_BROADCASTS]. Not shown; channel match input only. */
    val broadcasts: List<NativeBroadcast> = emptyList(),
    /**
     * Set only for a game read back from the persistent cache ([SportsScoreCache]): when that answer was fetched.
     * Such a game shows a live score with an "As of" time until a fresh answer replaces it, and is never used to
     * discover or link games (it lacks broadcasts).
     */
    val cachedAtMs: Long? = null,
    /** `competitions[0].venue.fullName` when stated. */
    val venue: String? = null,
    /** `competitions[0].notes[].headline` (bowl / playoff / tournament note) when stated. */
    val title: String? = null,
) {
    companion object {
        const val MAX_BROADCASTS = 8
    }
}

/** Native league slugs → GoatTV league ids (team sports only; soccer and fight cards are excluded). */
object NativeLeagueMap {
    private val SLUGS = mapOf(
        "college-football" to "ncaaf",
        "mens-college-basketball" to "ncaab",
        "nfl" to "nfl",
        "nba" to "nba",
        "wnba" to "wnba",
        "nhl" to "nhl",
        "mlb" to "mlb",
    )

    fun goatLeagueId(slug: String): String? = SLUGS[slug.trim().lowercase()]

    val supportedLeagueIds: Set<String> = SLUGS.values.toSet()
}

/**
 * Independent switch for the status overlay. OFF by default and in every brand: with it off the
 * app is byte-for-byte the existing Sports API path. Rollback = keep/set it false (or pass a
 * runtime kill switch to [withStatusOverlay]); no data migration is involved.
 */
object SportsNativeOverlayFeature {
    /** Build gate + runtime kill switch ([SportsFeedFlags]); false in every customer build. */
    val ENABLED: Boolean get() = SportsFeedFlags.overlay()
}

/**
 * Independent switch for HYBRID mode (on top of the status overlay, which must also be on): the
 * device feed may additionally add games the backend does not have yet (upcoming schedules, new
 * game discovery) and move start times of backend games. OFF by default and in every brand.
 * Rollback = set it false (or pass a runtime kill switch): the next refresh reloads /home and every
 * device-discovered game disappears; backend games keep their ids, channels and Game Center.
 */
object SportsHybridFeature {
    /** Build gate + runtime kill switch ([SportsFeedFlags]); false in every customer build. */
    val ENABLED: Boolean get() = SportsFeedFlags.hybrid()
}

/** A device-discovered game offered to a [SportsDiscoveryLinker]: its device event and the feed match behind it. */
data class SportsLinkCandidate(val event: SportsEvent, val match: NativeSportsMatch)

/** What the backend says about one discovered game. */
sealed interface SportsLinkAnswer {
    /** The backend stores this game: [event] replaces the device event (its `evt_` id, channels, Game Center). */
    data class Stored(val event: SportsEvent) : SportsLinkAnswer

    /** Brand channels matched for the device event (id unchanged); empty = none. Verified locally before use. */
    data class Channels(val refs: List<SportsChannelRef>) : SportsLinkAnswer

    /** The backend cannot identify the game (unknown / ambiguous / placeholder teams, or not askable). */
    data object Unresolvable : SportsLinkAnswer
}

/**
 * Backend lookup for device-discovered games (SB-069 Option C, `GET /sports/channels/match`): "does the
 * GoatTV backend store this game, and if not, which brand channels match it?". [None] (the default, and every
 * build whose SPORTS_FEED_CHANNEL_MATCH gate is off) sends nothing and discovered games stay without channels.
 */
interface SportsDiscoveryLinker {
    /**
     * An answer per candidate, keyed by its device event id; a missing key = unavailable right now (asked again
     * later). Throwing = unavailable. Stored events are re-validated on the device (id format, league, both
     * teams, start time); channels go through the same local verification as backend channels.
     */
    suspend fun link(candidates: List<SportsLinkCandidate>): Map<String, SportsLinkAnswer>

    object None : SportsDiscoveryLinker {
        override suspend fun link(candidates: List<SportsLinkCandidate>): Map<String, SportsLinkAnswer> = emptyMap()
    }
}
