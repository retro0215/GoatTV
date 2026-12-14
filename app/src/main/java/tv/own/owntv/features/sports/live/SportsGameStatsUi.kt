package tv.own.owntv.features.sports.live

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import tv.own.owntv.R
import tv.own.owntv.ui.components.FocusableSurface
import tv.own.owntv.ui.components.dialogPanel
import tv.own.owntv.ui.components.longPressMenuGuard
import tv.own.owntv.ui.components.modalScrim
import tv.own.owntv.ui.components.trapAllFocusExit
import tv.own.owntv.ui.theme.GlassSurface
import tv.own.owntv.ui.theme.OwnTVTheme

/**
 * Period-by-period points (quarters, halves, periods, innings) with the game's own score as the total column.
 * A period not stated is left blank; nothing is summed or filled in. [compact] = the preview pane's glance.
 */
@Composable
internal fun GameLineScoreTable(event: SportsEvent, line: GameCenterLineScore, compact: Boolean, modifier: Modifier = Modifier) {
    val cell: TextStyle = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleSmall
    val teamWidth = if (compact) 44.dp else 72.dp
    val total = stringResource(R.string.sports_gc_line_total)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 6.dp)) {
        LineRow(null, line.labels, total, cell, teamWidth, muted = true)
        LineRow(event.away?.abbreviation ?: event.away?.shortName, line.away, event.away?.score, cell, teamWidth, muted = false)
        LineRow(event.home?.abbreviation ?: event.home?.shortName, line.home, event.home?.score, cell, teamWidth, muted = false)
    }
}

@Composable
private fun LineRow(team: String?, cells: List<String?>, total: String?, style: TextStyle, teamWidth: androidx.compose.ui.unit.Dp, muted: Boolean) {
    val color = if (muted) CardTextMuted else CardText
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(team.orEmpty(), style = style, fontWeight = FontWeight.Bold, color = CardText, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(teamWidth))
        for (c in cells) {
            Text(c.orEmpty(), style = style, color = color, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
        Text(total.orEmpty(), style = style, fontWeight = FontWeight.Bold, color = color, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1.2f))
    }
}

private enum class StatsTab { TEAM, AWAY, HOME, SCORING }

/**
 * Probable starters as display lines, one per role ("Probable pitchers: NYM Sean Manaea (0-0, 4.05)  ·  WSH DJ Herz").
 * Stat lines only as stated; empty when there are none.
 */
@Composable
internal fun probableLines(event: SportsEvent, probables: List<GameCenterProbable>): List<String> {
    if (probables.isEmpty()) return emptyList()
    val sep = stringResource(R.string.sports_list_separator)
    return GameCenterPresentation.probablesByRole(probables).map { (label, list) ->
        val role = when (label) {
            GameCenterProbable.PITCHER -> stringResource(R.string.sports_gc_probable_pitchers)
            GameCenterProbable.GOALIE -> stringResource(R.string.sports_gc_probable_goalies)
            else -> label
        }
        val players = list.map { p ->
            val named = p.summary?.let { stringResource(R.string.sports_gc_player_stats, p.athleteName, it) } ?: p.athleteName
            val team = (if (p.side == GameCenterSide.AWAY) event.away else event.home)?.let { it.abbreviation ?: it.shortName }
            team?.let { stringResource(R.string.sports_gc_probable_player, it, named) } ?: named
        }
        stringResource(R.string.sports_gc_probables_line, role, players.joinToString(sep))
    }
}

/** Attendance and officials as one line ("Attendance 23,753  ·  Officials: …"); null when neither is stated. */
@Composable
internal fun gameInfoLine(info: GameCenterGameInfo?): String? {
    if (info == null) return null
    val parts = listOfNotNull(
        info.attendance?.let { stringResource(R.string.sports_gc_attendance, java.text.NumberFormat.getIntegerInstance().format(it)) },
        GameCenterPresentation.officialsLine(info)?.let { stringResource(R.string.sports_gc_officials, it) },
    )
    return parts.takeIf { it.isNotEmpty() }?.joinToString(stringResource(R.string.sports_list_separator))
}

/**
 * Game Details → Game stats: the full period table, each team's box score and the scoring plays (no play-by-play).
 * Tabs across the top; the table area below takes focus and scrolls with Up / Down. Back returns to Game Details.
 */
@Composable
internal fun SportsGameStatsPanel(event: SportsEvent, detail: GameCenterDetail, onDismiss: () -> Unit) {
    BackHandler { onDismiss() }
    val tabs = buildList {
        if (GameCenterPresentation.fullTeamStats(detail.teamStats).isNotEmpty() || GameCenterPresentation.visibleLeaders(detail.leaders, Int.MAX_VALUE).isNotEmpty()) add(StatsTab.TEAM)
        if (detail.playerGroups.any { it.side == GameCenterSide.AWAY && GameCenterPresentation.boxRows(it).isNotEmpty() }) add(StatsTab.AWAY)
        if (detail.playerGroups.any { it.side == GameCenterSide.HOME && GameCenterPresentation.boxRows(it).isNotEmpty() }) add(StatsTab.HOME)
        if (detail.scoring.isNotEmpty()) add(StatsTab.SCORING)
    }
    // The detail keeps refreshing while the panel is open (a summary can arrive after it opened): the tab shown is
    // the chosen one while it still exists, else the first; focus moves to the tabs as soon as there are any.
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = chosen?.takeIf { name -> tabs.any { it.name == name } } ?: tabs.firstOrNull()?.name
    val hasTabs = tabs.isNotEmpty()
    val firstTab = remember { FocusRequester() }
    val holder = remember { FocusRequester() }
    LaunchedEffect(hasTabs) { runCatching { if (hasTabs) firstTab.requestFocus() else holder.requestFocus() } }

    Box(
        modifier = Modifier.fillMaxSize().modalScrim().trapAllFocusExit().focusGroup().longPressMenuGuard(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.dialogPanel(width = 900.dp, corner = 24.dp, padding = 24.dp, scroll = false),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.sports_gc_game_stats),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = CardText,
                    modifier = Modifier.weight(1f),
                )
                if (detail.stale) Text(stringResource(R.string.sports_gc_stale), style = MaterialTheme.typography.labelMedium, color = CardTextMuted)
            }
            // Without tabs the table itself holds focus, so the D-pad never reaches the screen behind the panel.
            Box(modifier = if (hasTabs) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().focusRequester(holder).focusable()) {
                detail.lineScore?.let { GameLineScoreTable(event, it, compact = false, modifier = Modifier.fillMaxWidth()) }
            }
            if (hasTabs) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    tabs.forEachIndexed { i, tab ->
                        val label = when (tab) {
                            StatsTab.TEAM -> stringResource(R.string.sports_gc_team_stats)
                            StatsTab.AWAY -> event.away?.name.orEmpty()
                            StatsTab.HOME -> event.home?.name.orEmpty()
                            StatsTab.SCORING -> stringResource(R.string.sports_gc_scoring)
                        }
                        TabChip(label, selected == tab.name, onClick = { chosen = tab.name }, modifier = if (i == 0) Modifier.focusRequester(firstTab) else Modifier)
                    }
                }
                ScrollArea(Modifier.fillMaxWidth().height(300.dp), key = selected) {
                    when (selected) {
                        StatsTab.TEAM.name -> TeamStats(event, detail)
                        StatsTab.AWAY.name -> BoxScore(detail.playerGroups.filter { it.side == GameCenterSide.AWAY })
                        StatsTab.HOME.name -> BoxScore(detail.playerGroups.filter { it.side == GameCenterSide.HOME })
                        StatsTab.SCORING.name -> ScoringPlays(event, detail.scoring)
                    }
                }
            }
        }
    }
}

@Composable
private fun TabChip(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val colors = OwnTVTheme.colors
    FocusableSurface(
        onClick = onClick,
        modifier = modifier.widthIn(min = 120.dp).onFocusChanged { if (it.isFocused) onClick() },
        selected = selected,
        shape = RoundedCornerShape(12.dp),
        surface = GlassSurface.DIALOGS,
        contentAlignment = Alignment.Center,
    ) { focused ->
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (focused) colors.onPrimaryContainer else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

/** A scroll-only area: it owns focus and turns Up / Down into scrolling (Up at the top leaves it, to the tabs). */
@Composable
private fun ScrollArea(modifier: Modifier, key: String?, content: @Composable () -> Unit) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(key) { scroll.scrollTo(0) }
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.key) {
                    Key.DirectionDown -> { scope.launch { scroll.animateScrollBy(SCROLL_STEP) }; true }
                    Key.DirectionUp -> if (scroll.value == 0) false else { scope.launch { scroll.animateScrollBy(-SCROLL_STEP) }; true }
                    else -> false
                }
            }
            .focusable()
            .border(if (focused) 2.dp else 1.dp, if (focused) Color.White.copy(alpha = 0.7f) else Color.White.copy(alpha = 0.12f), shape)
            .padding(12.dp),
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(14.dp)) { content() }
    }
}

private const val SCROLL_STEP = 220f

@Composable
private fun BoxScore(groups: List<GameCenterPlayerGroup>) {
    // One scope per group, keyed by its identity: a refresh that changes one group's lines redraws that group
    // only (an unchanged group is equal and skips), and a group appearing or going never re-creates the others.
    for (g in groups) {
        key(g.side, g.label) { BoxGroup(g) }
    }
}

@Composable
private fun BoxGroup(g: GameCenterPlayerGroup) {
    val rows = GameCenterPresentation.boxRows(g)
    if (rows.isEmpty()) return
    val cols = GameCenterPresentation.boxColumns(g.columns)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(g.label.uppercase(), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = CardTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(NAME_WEIGHT))
            for (i in cols) Text(g.columns[i], style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = CardTextMuted, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
        for (r in rows) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(r.athleteName, style = MaterialTheme.typography.labelLarge, color = CardText, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(NAME_WEIGHT))
                for (i in cols) Text(r.values[i], style = MaterialTheme.typography.labelMedium, color = CardText, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
        }
        // The team totals as stated (blank cells stay blank).
        g.totals?.takeIf { it.size == g.columns.size }?.let { totals ->
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.sports_gc_box_totals), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = CardText, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(NAME_WEIGHT))
                for (i in cols) Text(totals[i], style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = CardText, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
        }
    }
}

private const val NAME_WEIGHT = 3.2f

/** Every team comparison (away | label | home), then each category's game leader: only stated values. */
@Composable
private fun TeamStats(event: SportsEvent, detail: GameCenterDetail) {
    val stats = GameCenterPresentation.fullTeamStats(detail.teamStats)
    if (stats.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(event.away?.abbreviation ?: event.away?.shortName.orEmpty(), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = CardTextMuted, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(stringResource(R.string.sports_gc_team_stats).uppercase(), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = CardTextMuted, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(2f))
                Text(event.home?.abbreviation ?: event.home?.shortName.orEmpty(), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = CardTextMuted, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
            for (st in stats) {
                key(st.key) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(st.away.orEmpty(), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = CardText, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(st.labelRes?.let { stringResource(it) } ?: st.label, style = MaterialTheme.typography.labelLarge, color = CardTextMuted, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(2f))
                        Text(st.home.orEmpty(), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = CardText, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
    val leaders = GameCenterPresentation.visibleLeaders(detail.leaders, Int.MAX_VALUE)
    if (leaders.isNotEmpty()) {
        val sep = stringResource(R.string.sports_list_separator)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.sports_gc_leaders).uppercase(), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = CardTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            for (l in leaders) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(l.label, style = MaterialTheme.typography.labelMedium, color = CardTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(150.dp))
                    Text(GameCenterPresentation.leaderTeam(event, l)?.abbreviation.orEmpty(), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = CardText, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(52.dp))
                    Text(l.athleteName, style = MaterialTheme.typography.labelLarge, color = CardText, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(l.statParts.joinToString(sep), style = MaterialTheme.typography.labelMedium, color = CardText, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1.4f))
                }
            }
        }
    }
}

@Composable
private fun ScoringPlays(event: SportsEvent, plays: List<GameCenterScoringPlay>) {
    val sep = stringResource(R.string.sports_list_separator)
    for (p in plays) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            Text(
                listOfNotNull(p.periodLabel, p.clock).joinToString(sep),
                style = MaterialTheme.typography.labelMedium, color = CardTextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(110.dp),
            )
            val team = when (p.side) {
                GameCenterSide.AWAY -> event.away?.abbreviation
                GameCenterSide.HOME -> event.home?.abbreviation
                null -> null
            }
            Text(team.orEmpty(), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = CardText, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(52.dp))
            Text(p.text, style = MaterialTheme.typography.bodyMedium, color = CardText, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            // The score after the play, away first (as the period table), only when both are stated.
            if (p.awayScore != null && p.homeScore != null) {
                Text(
                    stringResource(R.string.sports_score_line, p.awayScore, p.homeScore),
                    style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = CardText, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(min = 56.dp),
                    textAlign = TextAlign.End,
                )
            }
        }
    }
}
