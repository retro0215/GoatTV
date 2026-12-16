package tv.own.owntv.features.sports.live

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import tv.own.owntv.R
import tv.own.owntv.ui.components.FocusableSurface
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.dialogPanel
import tv.own.owntv.ui.components.longPressMenuGuard
import tv.own.owntv.ui.components.modalScrim
import tv.own.owntv.ui.components.trapAllFocusExit
import tv.own.owntv.ui.format.rememberBestDateFormatter
import tv.own.owntv.ui.format.rememberSystemTimeFormatter
import tv.own.owntv.ui.theme.GlassSurface
import tv.own.owntv.ui.theme.OwnTVTheme

/** Broadcast-style live red (the theme has no error role); used only for LIVE indicators. */
internal val LiveRed = Color(0xFFE53935)

/** Near-white disc behind team logos (contrast for navy/black marks on dark cards). */
internal val LogoDisc = Color(0xFFF2F4F5)

/** Cards sit on their own dark backdrop, so their text is always light regardless of theme. */
internal val CardText = Color(0xFFF5F7F8)
internal val CardTextMuted = Color(0xFFB9C3C7)

private val FeaturedCardWidth = 400.dp
private val FeaturedCardHeight = 204.dp
private val StandardCardWidth = 300.dp
private val StandardCardHeight = 164.dp
private val CardShape = RoundedCornerShape(18.dp)

/**
 * One horizontal row: Popular Events (featured cards), a league, or a sport group (Soccer). Items
 * are keyed by event id, so focus survives refreshes and reordering.
 */
@Composable
fun SportsEventRow(
    section: SportsEventSection,
    leaguesById: Map<String, SportsLeague>,
    /** Click with the card's own [FocusRequester], so the caller can return focus after a dialog. */
    onEventClick: (SportsEvent, FocusRequester) -> Unit,
    onFocused: () -> Unit,
    modifier: Modifier = Modifier,
    /** A card gained focus (drives the sticky preview's Game Center; must stay cheap — no I/O). */
    onEventFocused: (SportsEvent) -> Unit = {},
    /** Keeps / restores this row's position and focused card across fullscreen / Multiscreen. */
    restorer: SportsBrowseRestorer? = null,
    /**
     * Event OK gestures (single → Where to Watch, double → Game Center ↔ video, long → Multiscreen).
     * Null while event channels are off: OK keeps opening Game Details via [onEventClick], undelayed.
     */
    okGestures: SportsEventOkHandlers? = null,
) {
    val featured = section.key == SportsSlateLogic.POPULAR_KEY
    val rowKey = "events:" + section.key
    val keys: List<Any> = remember(section.events) { section.events.map { it.id } }
    val listState = rememberSportsRowState(restorer, rowKey, keys)
    val requesters = remember(rowKey) { HashMap<Any, FocusRequester>() }
    SportsRowFocusRestore(restorer, rowKey, keys, listState, requesters)
    // NAV-ORPHAN-001: a dialog closed after its game left this row: focus the nearest card instead.
    SportsRowFocusReturn(restorer, rowKey, keys, listState, requesters)
    // AND-UX-2: a focused game that re-sorts (LIVE / Final) keeps focus; it never drops to the side menu.
    val focusMemo = remember(rowKey) {
        // A row restored to a saved place (back from fullscreen / Multiscreen) keeps that place.
        SportsRowFocusMemo().apply { entered = restorer?.restoring == true && restorer.state.rows[rowKey] != null }
    }
    SportsRowFocusFollow(focusMemo, keys, listState, requesters)
    SportsRowKeepStart(focusMemo, keys, listState)
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SportsRowHeader(
            title = section.title,
            subtitle = section.competitions.mapNotNull { SportsEventPresentation.competitionLabel(it) }
                .takeIf { it.size > 1 }
                ?.joinToString(stringResource(R.string.sports_list_separator)),
            league = section.league,
        )
        LazyRow(
            state = listState,
            modifier = Modifier.fillMaxWidth().onFocusChanged {
                focusMemo.rowFocused = it.hasFocus
                if (it.hasFocus) {
                    focusMemo.entered = true
                    onFocused()
                }
            },
            // Vertical room for the focus scale + glow, so the focused card is never clipped.
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            itemsIndexed(section.events, key = { _, e -> e.id }) { index, event ->
                val requester = remember(event.id) { requesters.getOrPut(event.id) { FocusRequester() } }
                val league = leaguesById[event.leagueId]
                // Mixed rows (Popular, sport groups) label each card with its competition.
                val showCompetition = section.league == null
                val cardModifier = Modifier
                    .focusRequester(requester)
                    .onFocusChanged {
                        if (it.hasFocus) {
                            focusMemo.last = SportsFocusTarget(rowKey, event.id, index)
                            restorer?.onItemFocused(rowKey, event.id, index)
                            onEventFocused(event)
                        }
                    }
                    .then(
                        if (okGestures != null) {
                            Modifier.sportsOkGestures(
                                onSingle = { okGestures.onSingle(event, requester) },
                                onDouble = { okGestures.onDouble(event) },
                                onLong = { okGestures.onLong(event, requester) },
                            )
                        } else {
                            Modifier
                        },
                    )
                if (SportsEventPresentation.isFightCard(event, league)) {
                    SportsFightCard(
                        event = event,
                        league = league,
                        featured = featured,
                        onClick = { onEventClick(event, requester) },
                        modifier = cardModifier,
                    )
                } else if (featured) {
                    SportsFeaturedCard(
                        event = event,
                        league = league,
                        onClick = { onEventClick(event, requester) },
                        modifier = cardModifier,
                    )
                } else {
                    SportsEventCard(
                        event = event,
                        league = league,
                        showCompetition = showCompetition,
                        onClick = { onEventClick(event, requester) },
                        modifier = cardModifier,
                    )
                }
            }
        }
    }
}

/** Section heading shared by event rows and the Sports Channels section; a league row leads with its league badge. */
@Composable
fun SportsRowHeader(title: String, subtitle: String? = null, prominent: Boolean = false, league: SportsLeague? = null) {
    val colors = OwnTVTheme.colors
    Row(
        modifier = Modifier.padding(start = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .width(4.dp)
                .height(if (prominent) 26.dp else 20.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(colors.primary),
        )
        if (league != null) SportsLeagueBadge(league, league.id, height = if (prominent) 32.dp else 28.dp)
        if (league == null || !title.equals(SportsLeagueBadgeStyle.label(league, league.id), ignoreCase = true)) Text(
            text = title,
            style = if (prominent) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle != null) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * An enabled league (or grouped sport) with no games right now (P0-c): its header (league badge kept) and ONE
 * focusable status card. Before, nothing here was focusable, so focus-driven scrolling skipped the row and it was
 * never on screen. The card takes focus like any card (D-pad Up / Down lands on it, the scroll brings it into view,
 * Left / Right have nowhere to go), OK does nothing, and it never changes the sticky preview.
 * The message follows [reason]: "No games scheduled" only when the data behind it is believed current.
 */
@Composable
fun SportsEmptyLeagueRow(
    section: SportsEventSection,
    reason: SportsEmptyReason,
    onFocused: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OwnTVTheme.colors
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SportsRowHeader(
            title = section.title,
            subtitle = section.competitions.mapNotNull { SportsEventPresentation.competitionLabel(it) }
                .takeIf { it.size > 1 }
                ?.joinToString(stringResource(R.string.sports_list_separator)),
            league = section.league,
        )
        FocusableSurface(
            onClick = {},
            modifier = Modifier
                .padding(horizontal = 4.dp)
                .fillMaxWidth() // full width: in the D-pad beam from every column above and below
                .height(EmptyLeagueCardHeight)
                .onFocusChanged { if (it.isFocused) onFocused() }
                .testTag("sports-empty-league:${section.key}"),
            shape = CardShape,
            unfocusedContainerColor = colors.card.copy(alpha = 0.55f),
            focusedContainerColor = colors.card,
            contentAlignment = Alignment.CenterStart,
        ) { _ ->
            Text(
                text = stringResource(
                    when (reason) {
                        SportsEmptyReason.NO_GAMES -> R.string.sports_league_no_games
                        SportsEmptyReason.LOADING -> R.string.sports_events_loading
                        SportsEmptyReason.STALE -> R.string.sports_league_no_games_stale
                        SportsEmptyReason.UNAVAILABLE -> R.string.sports_league_unavailable
                        SportsEmptyReason.PARTLY_UNAVAILABLE -> R.string.sports_league_partly_unavailable
                    },
                ),
                style = MaterialTheme.typography.bodyLarge,
                color = colors.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }
    }
}

private val EmptyLeagueCardHeight = 84.dp

/** Popular Events: larger, cinematic matchup card. */
@Composable
fun SportsFeaturedCard(
    event: SportsEvent,
    league: SportsLeague?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val kind = SportsEventPresentation.visualKind(league, event.leagueId)
    val awayAccent = rememberTeamAccent(event.away)
    val homeAccent = rememberTeamAccent(event.home)
    FocusableSurface(
        onClick = onClick,
        modifier = modifier.width(FeaturedCardWidth).height(FeaturedCardHeight),
        shape = CardShape,
        focusedScale = 1.035f,
        glowElevation = 14,
        unfocusedContainerColor = backdropPalette(kind).bottom,
        focusedContainerColor = backdropPalette(kind).bottom,
        contentAlignment = Alignment.TopStart,
    ) { focused ->
        val focusAmount by animateFloatAsState(if (focused) 1f else 0f, label = "featuredFocus")
        Box(
            Modifier
                .fillMaxSize()
                .sportsBackdrop(kind, { focusAmount }, awayAccent, homeAccent, accentY = 0.48f),
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                CardTopRow(event, league, SportsEventPresentation.competitionLabel(league) ?: event.leagueId.uppercase())
                if (event.isTeamEvent) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        FeaturedTeam(event.away!!, Modifier.weight(1f))
                        MatchupCenter(event, compact = false, modifier = Modifier.widthIn(min = 72.dp))
                        FeaturedTeam(event.home!!, Modifier.weight(1f))
                    }
                } else {
                    EventHeadline(event, maxLines = 2, large = true)
                }
                CardFooter(event, centered = event.isTeamEvent)
            }
        }
    }
}

/** League / sport-group rows: compact two-line matchup card. */
@Composable
fun SportsEventCard(
    event: SportsEvent,
    league: SportsLeague?,
    /** Competition badge for mixed rows (Soccer group); a single-league row already says it. */
    showCompetition: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val kind = SportsEventPresentation.visualKind(league, event.leagueId)
    val awayAccent = rememberTeamAccent(event.away)
    val homeAccent = rememberTeamAccent(event.home)
    FocusableSurface(
        onClick = onClick,
        modifier = modifier.width(StandardCardWidth).height(StandardCardHeight),
        shape = CardShape,
        focusedScale = 1.04f,
        glowElevation = 10,
        unfocusedContainerColor = backdropPalette(kind).bottom,
        focusedContainerColor = backdropPalette(kind).bottom,
        contentAlignment = Alignment.TopStart,
    ) { focused ->
        val focusAmount by animateFloatAsState(if (focused) 1f else 0f, label = "cardFocus")
        Box(
            Modifier
                .fillMaxSize()
                .sportsBackdrop(kind, { focusAmount }, awayAccent, homeAccent, accentY = 0.55f),
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 11.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                CardTopRow(event, league, if (showCompetition) SportsEventPresentation.competitionLabel(league) ?: event.leagueId.uppercase() else null)
                if (event.isTeamEvent) {
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        TeamLine(event.away!!, event, isHome = false)
                        TeamLine(event.home!!, event, isHome = true)
                    }
                } else {
                    EventHeadline(event, maxLines = 2, large = false)
                }
                CardFooter(event, centered = false)
            }
        }
    }
}

@Composable
private fun CardTopRow(event: SportsEvent, league: SportsLeague?, competition: String?) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (competition != null) CompetitionChip(competition, league, event.leagueId) else Spacer(Modifier.width(1.dp))
        EventStatusChip(event)
    }
}

/** Competition identity ("EPL", "UCL", "Liga MX", "NFL"): the league badge (sport glyph + label, brand colours). */
@Composable
fun CompetitionChip(label: String, league: SportsLeague?, leagueId: String) {
    SportsLeagueBadge(
        label = label,
        glyph = SportsLeagueBadgeStyle.glyph(league, leagueId),
        logoUrl = SportsArtworkPolicy.leagueLogoUrl(league),
        height = 24.dp,
    )
}

@Composable
private fun TeamLine(team: SportsTeam, event: SportsEvent, isHome: Boolean) {
    val loser = event.status == SportsEventStatus.FINAL && event.showsScores && isLoser(event, isHome)
    val textColor = if (loser) CardTextMuted else CardText
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        TeamLogo(team, size = 40.dp)
        Text(
            text = SportsArtworkStyle.displayName(team, roomChars = 20),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = if (loser) FontWeight.Medium else FontWeight.SemiBold,
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        // The overall record, before the score, only when stated (the name keeps its room first).
        team.record?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.labelMedium, color = CardTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, softWrap = false)
        }
        if (event.showsScores) {
            Text(
                text = team.score ?: stringResource(R.string.sports_score_unknown),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = textColor,
            )
        }
    }
}

@Composable
private fun FeaturedTeam(team: SportsTeam, modifier: Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        TeamLogo(team, size = 60.dp)
        Text(
            text = team.name,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = CardText,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        team.record?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.labelMedium, color = CardTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        }
    }
}

/** Center of a matchup: the score once play has started, otherwise "at" + kickoff. */
@Composable
private fun MatchupCenter(event: SportsEvent, compact: Boolean, modifier: Modifier = Modifier) {
    Column(modifier = modifier.padding(horizontal = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (event.showsScores) {
            Text(
                text = stringResource(
                    R.string.sports_score_line,
                    event.away?.score ?: stringResource(R.string.sports_score_unknown),
                    event.home?.score ?: stringResource(R.string.sports_score_unknown),
                ),
                style = if (compact) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = CardText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Text(
                text = stringResource(R.string.sports_event_at).uppercase(),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = CardTextMuted,
            )
        }
    }
}

@Composable
private fun EventHeadline(event: SportsEvent, maxLines: Int, large: Boolean) {
    Text(
        text = event.title ?: listOfNotNull(event.away?.name, event.home?.name).joinToString(stringResource(R.string.sports_list_separator)),
        style = if (large) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = CardText,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Bottom line: the backend note (leg / shootout result), "Schedule from TV listings" and the primary broadcast. */
@Composable
private fun CardFooter(event: SportsEvent, centered: Boolean) {
    val listings = if (SportsEventPresentation.fromTvListings(event)) stringResource(R.string.sports_source_tv_listings) else null
    val parts = listOfNotNull(SportsEventPresentation.note(event), listings, event.primaryBroadcast?.name)
    Text(
        text = parts.joinToString(stringResource(R.string.sports_list_separator)),
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Medium,
        color = CardTextMuted,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = if (centered) TextAlign.Center else TextAlign.Start,
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun isLoser(event: SportsEvent, isHome: Boolean): Boolean {
    val home = event.home?.score?.toIntOrNull() ?: return false
    val away = event.away?.score?.toIntOrNull() ?: return false
    return if (isHome) home < away else away < home
}

/**
 * The team's artwork everywhere in Sports: the custom team badge ([SportsTeamBadge]), the permanent default in every
 * brand. The served team logo ([SportsArtworkPolicy]) covers it only once it has loaded.
 */
@Composable
fun TeamLogo(team: SportsTeam, size: Dp) {
    SportsTeamBadge(team, size)
}

/**
 * SCHEDULED → local day/time · LIVE → red pill + detail ("60'", "Halftime") · FINAL (+ AET / Pens /
 * OT as sent) · DELAYED / POSTPONED / CANCELED → labelled pill.
 */
@Composable
fun EventStatusChip(event: SportsEvent) {
    val sep = stringResource(R.string.sports_list_separator)
    when (val s = SportsEventPresentation.status(event)) {
        is SportsEventPresentation.Status.Live -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Pill(stringResource(R.string.sports_live_badge), LiveRed, Color.White)
            val detail = if (s.halftime) stringResource(R.string.sports_status_halftime) else s.detail
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = CardText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            // A live score from this device's score cache: how old it is, until a fresh answer replaces it.
            event.scoreAsOfMs?.let { asOf ->
                val time = rememberSystemTimeFormatter()
                Text(
                    stringResource(R.string.sports_score_as_of, time(asOf)),
                    style = MaterialTheme.typography.labelMedium, color = CardTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        SportsEventPresentation.Status.Scheduled -> Text(
            text = rememberEventStartLabel(event),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = CardText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        is SportsEventPresentation.Status.Final -> {
            val extra = when (val x = s.extra) {
                SportsEventPresentation.FinalExtra.ExtraTime -> stringResource(R.string.sports_final_extra_time)
                SportsEventPresentation.FinalExtra.Penalties -> stringResource(R.string.sports_final_penalties)
                is SportsEventPresentation.FinalExtra.Raw -> x.text
                null -> null
            }
            Pill(
                text = listOfNotNull(stringResource(R.string.sports_status_final), extra).joinToString(sep),
                background = Color.White.copy(alpha = 0.16f),
                content = CardText,
            )
        }
        SportsEventPresentation.Status.Delayed -> Pill(stringResource(R.string.sports_status_delayed), Color(0xFFB8860B), Color.White)
        SportsEventPresentation.Status.Postponed -> Pill(stringResource(R.string.sports_status_postponed), Color.White.copy(alpha = 0.12f), CardTextMuted)
        SportsEventPresentation.Status.Canceled -> Pill(stringResource(R.string.sports_status_canceled), Color.White.copy(alpha = 0.12f), CardTextMuted)
    }
}

@Composable
internal fun Pill(text: String, background: Color, content: Color) {
    Box(
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(background).padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = content, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Wake a moment after midnight, so the new day is certainly the current one. */
private const val MIDNIGHT_MARGIN_MS = 1_000L

/** "Today 7:30 PM" / "Tomorrow 1:00 PM" / "Sat, Oct 4 1:00 PM" in the device's zone and locale. */
@Composable
fun rememberStartLabel(startMs: Long): String = rememberTimeLabel(startMs..startMs, listing = false)

/**
 * The start line of an event: its start ([rememberStartLabel]), or for a provider listing time (R1) "TV listing 5:30 PM"
 * (or the listed range when the listings disagree), never presented as the start.
 */
@Composable
fun rememberEventStartLabel(event: SportsEvent): String {
    val listing = SportsEventPresentation.listingTimes(event)
    return rememberTimeLabel(listing ?: (event.startTimeMs..event.startTimeMs), listing = listing != null)
}

@Composable
private fun rememberTimeLabel(range: LongRange, listing: Boolean): String {
    val time = rememberSystemTimeFormatter()
    val date = rememberBestDateFormatter("EEEMMMd")
    val today = stringResource(R.string.sports_day_today)
    val tomorrow = stringResource(R.string.sports_day_tomorrow)
    val dayTime = stringResource(R.string.sports_day_time)
    val single = stringResource(R.string.sports_listing_time)
    val rangeFormat = stringResource(R.string.sports_listing_time_range)
    // BUG-031: the label was computed once per card, so it said "Tomorrow" all the next day. The current day is now
    // part of the key, and it ticks at local midnight (one wake-up per day, only while a card is on screen).
    val day by androidx.compose.runtime.produceState(SportsTimeLabels.dayKey(System.currentTimeMillis())) {
        while (true) {
            kotlinx.coroutines.delay(SportsTimeLabels.millisUntilNextDay(System.currentTimeMillis()) + MIDNIGHT_MARGIN_MS)
            value = SportsTimeLabels.dayKey(System.currentTimeMillis())
        }
    }
    // The device zone is part of the key: a zone change (auto time zone after boot, travel) re-labels the card.
    val zone = java.util.TimeZone.getDefault()
    return remember(range, listing, time, date, today, tomorrow, dayTime, single, rangeFormat, day, zone.id) {
        val now = System.currentTimeMillis()
        if (listing) SportsTimeLabels.listingLabel(range, now, zone, time, date, today, tomorrow, dayTime, single, rangeFormat)
        else SportsTimeLabels.startLabel(range.first, now, zone, time, date, today, tomorrow, dayTime)
    }
}

/**
 * Game details (OK on a card). The action bar renders [SportsEventPresentation.detailActions]: while
 * channels are off (Phase C1) that is Close only — never Watch / Select Channel without a resolved
 * channel. Phase C2 adds its actions to that list and handlers here, without redesigning the panel.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SportsEventDetails(
    event: SportsEvent,
    league: SportsLeague?,
    onDismiss: () -> Unit,
    /** From [SportsEventPresentation.detailActions] over LOCALLY verified channels (Close only otherwise). */
    actions: List<SportsEventAction> = SportsEventPresentation.detailActions(event),
    onAction: (SportsEventAction) -> Unit = {},
    /** This event's Game Center detail when loaded (records, and the Game stats panel); null = none. */
    gameCenter: GameCenterDetail? = null,
) {
    val colors = OwnTVTheme.colors
    val firstAction = remember { FocusRequester() }
    val detail = gameCenter?.takeIf { it.eventId == event.id && it.availability == GameCenterAvailability.AVAILABLE }
    val statsAction = remember { FocusRequester() }
    var showStats by androidx.compose.runtime.saveable.rememberSaveable(event.id) { androidx.compose.runtime.mutableStateOf(false) }
    var backFromStats by androidx.compose.runtime.saveable.rememberSaveable(event.id) { androidx.compose.runtime.mutableStateOf(false) }
    if (showStats && detail != null && event.isTeamEvent) {
        SportsGameStatsPanel(event, detail, onDismiss = { showStats = false; backFromStats = true })
        return
    }
    // The actions arrive after local channel verification (Close alone until then), and the focused Close leaves
    // with that change: focus fell through to the sidebar behind the dialog (device check 6 Dec). Whenever the
    // first action changes and the dialog does not hold focus, focus goes to it (or back to Game stats when
    // returning from that panel); a viewer already moving inside the dialog is never pulled back.
    var focusInside by remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(actions.firstOrNull()) {
        androidx.compose.runtime.withFrameNanos { } // the new action row is placed first
        if (focusInside) return@LaunchedEffect
        val toStats = backFromStats && runCatching { statsAction.requestFocus() }.isSuccess
        backFromStats = false
        if (!toStats) runCatching { firstAction.requestFocus() }
    }
    BackHandler { onDismiss() }
    val kind = SportsEventPresentation.visualKind(league, event.leagueId)
    val awayAccent = rememberTeamAccent(event.away)
    val homeAccent = rememberTeamAccent(event.home)
    val sep = stringResource(R.string.sports_list_separator)

    Box(
        modifier = Modifier.fillMaxSize().modalScrim().trapAllFocusExit().onFocusChanged { focusInside = it.hasFocus }.focusGroup()
            .longPressMenuGuard(),
        contentAlignment = Alignment.Center,
    ) {
        Column(modifier = Modifier.dialogPanel(width = 780.dp, corner = 24.dp, padding = 0.dp)) {
            // --- Hero: competition, status, crests, score ---
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (event.isTeamEvent) 268.dp else 180.dp)
                    .sportsBackdrop(kind, { 0.65f }, awayAccent, homeAccent, accentY = 0.50f),
            ) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = league?.name ?: event.leagueId.uppercase(),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = CardText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        EventStatusChip(event)
                    }
                    if (event.isTeamEvent) {
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            DetailTeam(event.away!!, GameCenterPresentation.record(detail?.awayRecord, event.away), Modifier.weight(1f))
                            MatchupCenter(event, compact = false, modifier = Modifier.widthIn(min = 120.dp))
                            DetailTeam(event.home!!, GameCenterPresentation.record(detail?.homeRecord, event.home), Modifier.weight(1f))
                        }
                    } else {
                        EventHeadline(event, maxLines = 2, large = true)
                    }
                    Text(
                        text = SportsEventPresentation.note(event).orEmpty(),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = CardTextMuted,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // --- Info + broadcasts + actions ---
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                val start = rememberEventStartLabel(event)
                val info = listOfNotNull(
                    // A listing time is already labelled "TV listing …" (R1): never "Starts …".
                    if (event.status == SportsEventStatus.SCHEDULED && !event.startIsListing) stringResource(R.string.sports_event_starts, start) else start,
                    GameCenterPresentation.venue(event, detail),
                    if (SportsEventPresentation.fromTvListings(event)) stringResource(R.string.sports_source_tv_listings) else null,
                )
                Text(
                    text = info.joinToString(sep),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                // Attendance / officials and (before the game) probable starters, each only when stated.
                val facts = listOfNotNull(gameInfoLine(detail?.gameInfo)) +
                    (if (event.isTeamEvent && GameCenterPresentation.phase(event) == GameCenterPhase.UPCOMING) probableLines(event, detail?.probables.orEmpty()) else emptyList())
                if (facts.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        facts.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.sports_event_broadcasts).uppercase(),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurfaceVariant,
                    )
                    val visible = event.broadcasts.filter { !it.type.equals("RADIO", ignoreCase = true) }
                    if (visible.isEmpty()) {
                        Text(stringResource(R.string.sports_event_no_broadcasts), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            visible.forEach { BroadcastChip(it.name) }
                        }
                    }
                }

                // Wraps: Game stats + Watch + Select channel + Add to Multiscreen + Close do not fit one line, and a
                // plain Row squeezed Close to an empty sliver (device check 6 Dec).
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Box score, period scores and scoring plays: only when this game's detail has any of them.
                    if (event.isTeamEvent && GameCenterPresentation.hasGameStats(detail)) {
                        DetailActionButton(
                            icon = OwnTVIcon.INFO,
                            label = stringResource(R.string.sports_gc_game_stats),
                            onClick = { showStats = true },
                            modifier = Modifier.focusRequester(statsAction),
                        )
                    }
                    actions.forEachIndexed { index, action ->
                        val focusModifier = if (index == 0) Modifier.focusRequester(firstAction) else Modifier
                        when (action) {
                            SportsEventAction.CLOSE -> DetailActionButton(
                                icon = OwnTVIcon.CLOSE,
                                label = stringResource(R.string.content_close),
                                onClick = onDismiss,
                                modifier = focusModifier,
                            )
                            SportsEventAction.WATCH -> DetailActionButton(
                                icon = OwnTVIcon.PLAY,
                                label = stringResource(R.string.sports_event_watch),
                                onClick = { onAction(action) },
                                modifier = focusModifier,
                            )
                            SportsEventAction.SELECT_CHANNEL -> DetailActionButton(
                                icon = OwnTVIcon.LIVE_TV,
                                label = stringResource(R.string.sports_event_select_channel),
                                onClick = { onAction(action) },
                                modifier = focusModifier,
                            )
                            SportsEventAction.ADD_TO_MULTISCREEN -> DetailActionButton(
                                icon = OwnTVIcon.ADD,
                                label = stringResource(R.string.content_multiscreen_add),
                                onClick = { onAction(action) },
                                modifier = focusModifier,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailTeam(team: SportsTeam, record: String?, modifier: Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TeamLogo(team, size = 92.dp)
        Text(
            text = team.name,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = CardText,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        record?.let { Text(it, style = MaterialTheme.typography.titleSmall, color = CardTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center) }
    }
}

@Composable
private fun BroadcastChip(name: String) {
    val colors = OwnTVTheme.colors
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(colors.surfaceContainerHighest)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OwnTVIcon(icon = OwnTVIcon.LIVE_TV, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
        Text(name, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun DetailActionButton(icon: OwnTVIcon, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = OwnTVTheme.colors
    FocusableSurface(
        onClick = onClick,
        modifier = modifier.widthIn(min = 160.dp),
        shape = RoundedCornerShape(12.dp),
        surface = GlassSurface.DIALOGS,
        contentAlignment = Alignment.Center,
    ) { focused ->
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OwnTVIcon(icon = icon, tint = if (focused) colors.onPrimaryContainer else colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, color = if (focused) colors.onPrimaryContainer else colors.onSurface)
        }
    }
}

/**
 * What single / double / long OK do on an event card (each receives the card's focus requester to
 * return to). While [blocked] is true (an event modal owns input) none of them fires.
 */
class SportsEventOkHandlers(
    private val blocked: () -> Boolean = { false },
    onSingle: (SportsEvent, FocusRequester) -> Unit,
    onDouble: (SportsEvent) -> Unit,
    onLong: (SportsEvent, FocusRequester) -> Unit,
) {
    val onSingle: (SportsEvent, FocusRequester) -> Unit = { e, r -> if (!blocked()) onSingle(e, r) }
    val onDouble: (SportsEvent) -> Unit = { e -> if (!blocked()) onDouble(e) }
    val onLong: (SportsEvent, FocusRequester) -> Unit = { e, r -> if (!blocked()) onLong(e, r) }
}
