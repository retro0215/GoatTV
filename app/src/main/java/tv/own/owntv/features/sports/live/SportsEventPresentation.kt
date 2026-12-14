package tv.own.owntv.features.sports.live

/**
 * Pure presentation rules for event cards and the details panel (unit-tested). Everything shown is
 * derived from backend fields only: no aggregate scores, shootout results or legs are computed here.
 */
internal object SportsEventPresentation {

    /** Status line content; the UI maps it to localized text. */
    sealed interface Status {
        data class Live(
            /** Backend detail as sent ("60'", "2nd Half", "Q3 4:12"); null when absent. */
            val detail: String?,
            val halftime: Boolean,
        ) : Status

        data class Final(val extra: FinalExtra?) : Status
        data object Scheduled : Status
        data object Delayed : Status
        data object Postponed : Status
        data object Canceled : Status
    }

    sealed interface FinalExtra {
        /** Soccer: decided after extra time (backend detail "AET"). */
        data object ExtraTime : FinalExtra

        /** Soccer: decided on penalties (backend detail "FT-Pens"); the result text is the event title. */
        data object Penalties : FinalExtra

        /** US overtime etc. as sent by the backend ("OT", "2OT", "10"): "Final/OT" → "OT". */
        data class Raw(val text: String) : FinalExtra
    }

    fun status(event: SportsEvent): Status = when (event.status) {
        // TV-listings games never show LIVE / Final / Delayed (nothing confirms them): their listed start time.
        SportsEventStatus.LIVE, SportsEventStatus.FINAL, SportsEventStatus.DELAYED, SportsEventStatus.UNKNOWN, SportsEventStatus.SCHEDULED
            -> if (event.isListingOnly) Status.Scheduled else liveOrFinal(event)
        SportsEventStatus.POSTPONED -> Status.Postponed
        SportsEventStatus.CANCELED -> Status.Canceled
    }

    private fun liveOrFinal(event: SportsEvent): Status = when (event.status) {
        SportsEventStatus.LIVE -> {
            val detail = event.statusDetail?.trim()?.takeIf { it.isNotEmpty() }
            val halftime = detail != null && (detail.equals("HT", ignoreCase = true) || detail.equals("Halftime", ignoreCase = true))
            Status.Live(if (halftime) null else detail, halftime)
        }
        SportsEventStatus.FINAL -> Status.Final(finalExtra(event.statusDetail))
        SportsEventStatus.DELAYED -> Status.Delayed
        SportsEventStatus.POSTPONED -> Status.Postponed
        SportsEventStatus.CANCELED -> Status.Canceled
        SportsEventStatus.SCHEDULED, SportsEventStatus.UNKNOWN -> Status.Scheduled
    }

    internal fun finalExtra(detail: String?): FinalExtra? {
        val d = detail?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val upper = d.uppercase()
        return when {
            upper == "AET" || upper.contains("EXTRA TIME") -> FinalExtra.ExtraTime
            upper.contains("PEN") -> FinalExtra.Penalties
            upper == "FT" || upper == "FINAL" || upper == "FULL TIME" -> null
            upper.startsWith("FINAL/") -> d.substringAfter('/').trim().takeIf { it.isNotEmpty() }?.let { FinalExtra.Raw(it) }
            else -> null
        }
    }

    /**
     * The game comes from the provider's TV listings only (backend `source: "catalog"`, or any `sourceNote`): the
     * card and the details panel say so ("Schedule from TV listings", localized in the UI).
     */
    fun fromTvListings(event: SportsEvent): Boolean = event.isListingOnly || event.sourceNote != null

    /**
     * R1 (owner, 14 Dec 2026): the provider listing times to show INSTEAD of a start ("TV listing 5:30 PM"), earliest to
     * latest; null when [SportsEvent.startTimeMs] is an official start (an ingested game, or a listing game the device
     * feed confirmed, R3). An uncertain listing (`timeUncertain`) spans every listed time.
     */
    fun listingTimes(event: SportsEvent): LongRange? {
        if (!event.startIsListing) return null
        val all = if (event.timeUncertain) event.listedStartsMs + event.startTimeMs else listOf(event.startTimeMs)
        return all.min()..all.max()
    }

    /**
     * Secondary line from the backend title for team events: leg ("1st Leg"), a shootout result
     * ("Toluca win 6-5 on penalties") or a round name. Title-only events use the title as their headline
     * instead, so they get no note.
     */
    fun note(event: SportsEvent): String? =
        if (event.isTeamEvent) event.title?.trim()?.takeIf { it.isNotEmpty() } else null

    /** Short competition label for a card ("EPL", "UCL", "Liga MX"); null when the league is unknown. */
    fun competitionLabel(league: SportsLeague?): String? =
        league?.shortName?.takeIf { it.isNotBlank() } ?: league?.name?.takeIf { it.isNotBlank() }

    /** Up to two initials for a fighter badge fallback ("Natalia Silva" → "NS"). */
    fun initials(name: String): String =
        name.split(Regex("\\s+")).filter { it.isNotEmpty() }.let { parts ->
            (parts.firstOrNull()?.take(1).orEmpty() + (if (parts.size > 1) parts.last().take(1) else "")).uppercase()
        }

    /** Fight cards (MMA / boxing) render as fight cards, never as team matchups. */
    fun isFightCard(event: SportsEvent, league: SportsLeague?): Boolean =
        event.fight != null || league?.sport?.lowercase() in setOf("mma", "boxing")

    /** Bouts for the details panel: main event first, then the rest of the card in reverse provider order. */
    fun boutsForDetails(fight: SportsFight): List<SportsBout> {
        val main = fight.mainEvent
        return listOfNotNull(main) + fight.bouts.filter { it !== main }.sortedByDescending { it.order }
    }

    /**
     * Groups of bouts sharing a provider start time (the provider's own card segments), latest first.
     * Segment NAMES (main card / prelims) are not supplied by the provider, so groups are labelled by time.
     */
    fun boutGroups(fight: SportsFight): List<Pair<Long?, List<SportsBout>>> =
        fight.bouts.groupBy { it.startTimeMs }.entries
            .sortedByDescending { it.key ?: Long.MIN_VALUE }
            .map { (time, bouts) -> time to bouts.sortedByDescending { it.order } }

    /** Which local backdrop a card uses. College football is distinct; everything else by sport. */
    fun visualKind(league: SportsLeague?, leagueId: String): SportsVisualKind {
        if (leagueId == "ncaaf") return SportsVisualKind.COLLEGE_FOOTBALL
        return when (league?.sport?.lowercase()) {
            "football" -> SportsVisualKind.FOOTBALL
            "basketball" -> SportsVisualKind.BASKETBALL
            "baseball" -> SportsVisualKind.BASEBALL
            "hockey" -> SportsVisualKind.HOCKEY
            "soccer" -> SportsVisualKind.SOCCER
            "mma" -> SportsVisualKind.MMA
            "boxing" -> SportsVisualKind.BOXING
            else -> SportsVisualKind.GENERIC
        }
    }

    /**
     * Details-panel actions. While [channelsEnabled] is false (Phase C1, `SPORTS_API_CHANNELS` off) the
     * only valid action is Close — Watch / Select Channel / Multiscreen are never offered without a
     * resolved channel. C2 adds them here; the panel renders whatever this returns.
     */
    fun detailActions(event: SportsEvent, channelsEnabled: Boolean = SportsChannelFeature.ENABLED): List<SportsEventAction> =
        detailActions(verifiedChannelCount = event.channels.size, channelsEnabled = channelsEnabled)

    /**
     * Actions for [verifiedChannelCount] channels that passed LOCAL verification (never the raw backend
     * count): none → Close only; one → Watch / Add to Multiscreen / Close; several → also Select Channel.
     */
    fun detailActions(verifiedChannelCount: Int, channelsEnabled: Boolean): List<SportsEventAction> {
        if (!channelsEnabled || verifiedChannelCount <= 0) return listOf(SportsEventAction.CLOSE)
        return buildList {
            add(SportsEventAction.WATCH)
            if (verifiedChannelCount > 1) add(SportsEventAction.SELECT_CHANNEL)
            add(SportsEventAction.ADD_TO_MULTISCREEN)
            add(SportsEventAction.CLOSE)
        }
    }
}

enum class SportsVisualKind { FOOTBALL, COLLEGE_FOOTBALL, BASKETBALL, BASEBALL, HOCKEY, SOCCER, MMA, BOXING, GENERIC }

enum class SportsEventAction { WATCH, SELECT_CHANNEL, ADD_TO_MULTISCREEN, CLOSE }
