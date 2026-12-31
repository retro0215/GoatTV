package tv.own.owntv.features.sports.live

import androidx.compose.runtime.Immutable

/**
 * GoatTV Sports Live — client models for the public DigitalOcean Sports API
 * (`/sports/home`, `/sports/events`, `/sports/leagues`). Sanitized metadata only: ids are GoatTV ids
 * (`nba`, `nba.phi`, `evt_…`), never provider ids, and nothing here can build a stream.
 */

@Immutable
data class SportsLeague(
    val id: String,
    val name: String,
    val shortName: String,
    val order: Int,
    val sport: String?,
    /** "team" for team sports; other kinds (athlete cards) may have null home/away. */
    val participantKind: String?,
    /** Soccer competition metadata (null for US leagues): league / cup / continental / international. */
    val competitionType: String? = null,
    val region: String? = null,
    val gender: String? = null,
    /** League mark when the backend serves one (`logoUrl`; null today): the row header shows it, else just the name. */
    val logoUrl: String? = null,
    /** True only when the backend marks the league logo's source approved; else the in-app league badge only. */
    val logoApproved: Boolean = false,
    /**
     * Whether the backend's own data for this league is current (`dataState` in /sports/home). An empty league
     * says "No games scheduled" only when this is not [SportsLeagueDataState.UNAVAILABLE]: a failed or stale
     * synchronization is shown as unavailable, never as an empty schedule.
     */
    val dataState: SportsLeagueDataState = SportsLeagueDataState.UNKNOWN,
)

/** Backend data health of one league. UNKNOWN = not reported (older backend, or no monitor verdict). */
enum class SportsLeagueDataState {
    OK, UNAVAILABLE, UNKNOWN;

    companion object {
        fun parse(raw: String?): SportsLeagueDataState = when (raw?.trim()?.lowercase()) {
            "ok" -> OK
            "unavailable" -> UNAVAILABLE
            else -> UNKNOWN
        }
    }
}

@Immutable
data class SportsTeam(
    val id: String?,
    val name: String,
    val shortName: String?,
    val abbreviation: String?,
    val logoUrl: String?,
    /** Score as sent by the API (a string); null while scheduled. Use [SportsEvent.showsScores]. */
    val score: String?,
    /**
     * Fallback colour slot (`art.palette`, 0 until [SportsArtworkStyle.PALETTE_SIZE]) when the backend sends one; null →
     * a deterministic slot from the team id / name ([SportsArtworkStyle.teamPalette]). Same in every brand.
     */
    val paletteIndex: Int? = null,
    /** Fallback badge text from the backend (`art.abbr`), when sent; else the abbreviation / name. */
    val artAbbreviation: String? = null,
    /**
     * True only when the backend marks [logoUrl]'s source approved (`logoApproved: true` or `art.source: "approved"`;
     * see [SportsArtworkPolicy]). False (today's backend) → the custom team badge only; the logo is never requested.
     */
    val logoApproved: Boolean = false,
    /** Overall win-loss record ("15-8", "17-10-1") from this device's ESPN scoreboard, only when stated (cards, Game Center). */
    val record: String? = null,
)

@Immutable
data class SportsBroadcast(
    val name: String,
    /** TV / STREAMING / RADIO */
    val type: String,
    /** NATIONAL / HOME / AWAY / REGIONAL */
    val market: String,
    val networkKey: String?,
)

enum class SportsEventStatus {
    SCHEDULED, LIVE, FINAL, DELAYED, POSTPONED, CANCELED,

    /** A status this app version doesn't know yet — rendered neutrally, never as live. */
    UNKNOWN;

    companion object {
        fun parse(raw: String?): SportsEventStatus =
            entries.firstOrNull { it != UNKNOWN && it.name.equals(raw?.trim(), ignoreCase = true) } ?: UNKNOWN
    }
}

/**
 * One matched channel for an event (Phase B contract). Present when the backend exposure gate
 * (`SPORTS_API_CHANNELS`) is on AND the app requests `?brand=` ([SportsChannelFeature]). [remoteId]
 * is the provider stream id resolved against the LOCAL source; the server never sends a URL.
 * [confidence] / [reason] are backend matching metadata: never shown to customers.
 */
@Immutable
data class SportsChannelRef(
    val channelId: String,
    val remoteId: String,
    val epgChannelId: String?,
    val name: String,
    val category: String?,
    val logoUrl: String?,
    val networkKey: String?,
    val confidence: Int,
    val reason: String,
)

/**
 * Why a device-discovered game shows no channel yet (Where to Watch wording):
 *  - [PENDING]: its channel match has not been answered yet ("Finding available channels…");
 *  - [RETRYING]: the last check failed (backend busy, network); it is retried automatically;
 *  - [NONE]: the backend answered: no channel in this brand's catalog, or the game cannot be identified.
 */
enum class SportsChannelStatus { PENDING, RETRYING, NONE }

@Immutable
data class SportsEvent(
    val id: String,
    val leagueId: String,
    val title: String?,
    val away: SportsTeam?,
    val home: SportsTeam?,
    val startTimeMs: Long,
    val status: SportsEventStatus,
    val statusDetail: String?,
    val venueName: String?,
    val priority: Int,
    val broadcasts: List<SportsBroadcast>,
    val updatedAtMs: Long,
    /** Backend-ranked channels; always empty while the channel feature is off. */
    val channels: List<SportsChannelRef> = emptyList(),
    /** Fight cards (MMA / boxing) only: the card's bouts. Null for every other event. */
    val fight: SportsFight? = null,
    /** A live score from this device's persistent score cache: when it was fetched (shown as "As of"). Null = current. */
    val scoreAsOfMs: Long? = null,
    /**
     * Where the backend got this game: null for ingested games, [SOURCE_CATALOG] for a game listed only in the provider's
     * TV listings (P1-a catalog schedule: never live, no scores, status SCHEDULED until start then UNKNOWN + stale).
     */
    val source: String? = null,
    /** The backend's own note for [source] ("Schedule from TV listings"); the app shows its localized wording. */
    val sourceNote: String? = null,
    /** SB-070: the backend could not confirm the stored status (served as UNKNOWN). */
    val statusStale: Boolean = false,
    /**
     * Where [startTimeMs] comes from (`timeSource`): [TIME_SOURCE_LISTING] = a provider TV-listing time (a broadcast or
     * stream start, often the pre-game), never the official start. Null = the official schedule.
     */
    val timeSource: String? = null,
    /** `timeUncertain`: the provider's listings disagree; [listedStartsMs] holds every listed time. */
    val timeUncertain: Boolean = false,
    /** `listedStarts`: every listed start of an uncertain listing game (epoch ms, ascending, distinct). */
    val listedStartsMs: List<Long> = emptyList(),
    /**
     * 4.6.6 (owner, 16 Dec 2026): `startTimeKind: "kickoff"` on a listing soccer game whose kick-off the backend
     * verified from the listings (fixture-style title or two independent listings agreeing). [startTimeMs] is then the
     * kick-off and is shown as the start; `"broadcast"` or absent keeps the "TV listing" label.
     */
    val kickoffVerified: Boolean = false,
    /**
     * R3 (owner, 14 Dec 2026): the device feed (ESPN, authoritative) paired with this game and applied its official start,
     * status and score. A TV-listings game confirmed this way is no longer listing-only: it keeps its channels, and
     * shows ESPN's start, live state and score.
     */
    val feedConfirmed: Boolean = false,
    /**
     * 4.6.6 (MATCH-LATENCY): where the channel match of a device-discovered game stands while it has no channels
     * ([SportsChannelStatus]); null for backend games and for games whose channels are known.
     */
    val channelStatus: SportsChannelStatus? = null,
) {
    /**
     * A TV-listings game (no score source at all) that the device feed has not confirmed ([feedConfirmed]): never a
     * score, never a LIVE badge.
     */
    val isListingOnly: Boolean get() = source == SOURCE_CATALOG && !feedConfirmed

    /** R1: [startTimeMs] is a provider listing time, shown as "TV listing …", never as the start. */
    val startIsListing: Boolean get() = !feedConfirmed && !kickoffVerified && (timeSource == TIME_SOURCE_LISTING || isListingOnly)

    val isLive: Boolean get() = status == SportsEventStatus.LIVE && !isListingOnly

    /** Scores are only meaningful once play has started — never show a scheduled placeholder "0". */
    val showsScores: Boolean
        get() = !isListingOnly &&
            (status == SportsEventStatus.LIVE || status == SportsEventStatus.FINAL || status == SportsEventStatus.DELAYED) &&
            (home?.score != null || away?.score != null)

    val isTeamEvent: Boolean get() = home != null && away != null

    /** First TV broadcast (national first), else the first broadcast of any non-radio type. */
    val primaryBroadcast: SportsBroadcast?
        get() {
            val visual = broadcasts.filter { !it.type.equals("RADIO", ignoreCase = true) }
            return visual.firstOrNull { it.type.equals("TV", ignoreCase = true) && it.market.equals("NATIONAL", ignoreCase = true) }
                ?: visual.firstOrNull { it.type.equals("TV", ignoreCase = true) }
                ?: visual.firstOrNull()
        }

    companion object {
        /** `source` of a P1-a provider-catalog schedule game. */
        const val SOURCE_CATALOG = "catalog"

        /** `timeSource` of a start taken from provider TV listings (backend TIME_SOURCE_LISTING). */
        const val TIME_SOURCE_LISTING = "provider_listing"

        /** `startTimeKind` of a listing soccer game whose kick-off the backend verified. */
        const val START_KIND_KICKOFF = "kickoff"
    }
}

/** A fighter as the API sends it (GoatTV id; provider ids never reach the app). */
@Immutable
data class SportsFighter(
    val id: String?,
    val name: String,
    val shortName: String?,
    /** Overall record as stated by the provider ("23-14-0"). */
    val record: String?,
    val country: String?,
    /** Country flag image (optional presentation; initials fallback when null). */
    val flagUrl: String?,
)

@Immutable
data class SportsBout(
    /** Provider order, 1-based: ascending start, main event last. */
    val order: Int,
    val weightClass: String?,
    val scheduledRounds: Int?,
    val startTimeMs: Long?,
    val status: SportsEventStatus,
    /** Current (live) or ending (final) round; null before the bout. */
    val round: Int?,
    val clock: String?,
    val mainEvent: Boolean,
    val fighters: List<SportsFighter>,
    /** Index into [fighters] of the winner, when the provider states one. */
    val winner: Int?,
    /** "KO/TKO", "Submission" or "Decision" when the provider states it; null otherwise. */
    val method: String?,
)

@Immutable
data class SportsFight(val bouts: List<SportsBout>) {
    /** The main event: flagged by the backend (provider order puts it last). */
    val mainEvent: SportsBout? get() = bouts.firstOrNull { it.mainEvent } ?: bouts.lastOrNull()
}

/** GET /sports/home */
data class SportsHomePayload(
    val generatedAtMs: Long,
    val cursor: String,
    val leagues: List<SportsLeague>,
    val popular: List<String>,
    val events: List<SportsEvent>,
    /** Remote kill switch grant (`deviceFeed`); null = off, missing or invalid ([SportsDeviceFeedRemote]). */
    val deviceFeed: SportsDeviceFeedGrant? = null,
)

/** GET /sports/events[?since=] */
data class SportsEventsPayload(
    val cursor: String,
    val events: List<SportsEvent>,
    /** Remote kill switch grant, also carried by every events answer ([SportsDeviceFeedRemote]). */
    val deviceFeed: SportsDeviceFeedGrant? = null,
)

/**
 * Android-side feature boundary for Sports channels (Phase C2). The build's brand
 * (`BuildConfig.SPORTS_CHANNEL_BRAND`: "goat" for GoatTV, empty for brands without a curated channel
 * index) is the ONLY identifier sent to the Sports API (`?brand=`). Without one the app never asks
 * for channel data and never offers Watch / Select Channel, even if a response carried channels.
 * Every backend channel is still verified locally ([SportsChannelResolver]) before it can be shown.
 */
object SportsChannelFeature {
    // Declared first: object properties initialize in order, and BRAND below uses it.
    private val BRAND_ID = Regex("^[a-z0-9-]{1,32}$")

    /** The `?brand=` value for this build, or null when this build has no event channels. */
    val BRAND: String? = brandOrNull(tv.own.owntv.BuildConfig.SPORTS_CHANNEL_BRAND)

    val ENABLED: Boolean get() = BRAND != null

    /** A configured brand id, or null when empty / not a plain brand id. */
    internal fun brandOrNull(raw: String?): String? = raw?.trim()?.lowercase()?.takeIf { BRAND_ID.matches(it) }
}
