package tv.own.owntv.features.sports

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import tv.own.owntv.R
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.epg.displayLogoUrl
import tv.own.owntv.features.live.LiveViewModel
import tv.own.owntv.features.multiscreen.MultiscreenViewModel
import tv.own.owntv.features.sports.live.SportsEvent
import tv.own.owntv.features.sports.live.SportsFeedFixtureMode
import tv.own.owntv.features.sports.live.SportsEventDetails
import tv.own.owntv.features.sports.live.SportsEventRow
import tv.own.owntv.features.sports.live.SportsBrowseRestoration
import tv.own.owntv.features.sports.live.SportsBrowseRestorer
import tv.own.owntv.features.sports.live.SportsEventOkHandlers
import tv.own.owntv.features.sports.live.SportsEventVideoPane
import tv.own.owntv.features.sports.live.SportsEventsViewModel
import tv.own.owntv.features.sports.live.SportsWhereToWatchDialog
import tv.own.owntv.features.sports.live.SportsWhereToWatchPurpose
import tv.own.owntv.features.sports.live.SportsRowFocusRestore
import tv.own.owntv.features.sports.live.rememberSportsRowState
import tv.own.owntv.features.sports.live.SportsGameCenterPreview
import tv.own.owntv.features.sports.live.SportsPreviewMode
import tv.own.owntv.features.sports.live.SportsLiveState
import tv.own.owntv.features.sports.live.SportsRowHeader
import tv.own.owntv.features.sports.live.SportsSlateLogic
import tv.own.owntv.features.sports.live.SportsEmptyReason
import tv.own.owntv.player.ExoPreviewSurface
import tv.own.owntv.player.LivePreviewEngine
import tv.own.owntv.ui.components.FocusableSurface
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.OwnTVSpinner
import tv.own.owntv.ui.components.dialogPanel
import tv.own.owntv.ui.components.longPressMenuGuard
import tv.own.owntv.ui.components.modalScrim
import tv.own.owntv.ui.components.trapAllFocusExit
import tv.own.owntv.ui.theme.Dimens
import tv.own.owntv.ui.theme.GlassSurface
import tv.own.owntv.ui.theme.OwnTVTheme

@Composable
fun SportsScreen(
    onOpenChannel: (ChannelEntity, List<ChannelEntity>) -> Unit,
    onOpenMultiscreen: () -> Unit,
    onChildFocused: () -> Unit,
    modifier: Modifier = Modifier,
    /** True when coming back from fullscreen / Multiscreen: restore scroll, row positions and focus. */
    restoreFocus: Boolean = false,
    onRestored: () -> Unit = {},
) {
    val vm: SportsViewModel = koinViewModel()
    val liveVm: LiveViewModel = koinViewModel()
    val msVm: MultiscreenViewModel = koinViewModel()
    val builtSections by vm.sportsSections.collectAsStateWithLifecycle()
    // The preview's channel, arming and player state are observed only where they are drawn or acted on (the
    // driver and the pane below): a preview starting, buffering or switching never recomposes the whole screen.
    val colors = OwnTVTheme.colors

    val eventsVm: SportsEventsViewModel = koinViewModel()
    val eventsState by eventsVm.state.collectAsStateWithLifecycle()
    val eventsQuery by eventsVm.query.collectAsStateWithLifecycle()
    val readySections by eventsVm.readySections.collectAsStateWithLifecycle()
    // Fullscreen and Multiscreen replace Sports in the shell, so nothing remembered here survives them;
    // the browsing position lives in the (activity-scoped) view model instead. Decided once per entry:
    // returning restores it, entering from the menu starts at the top as before.
    val currentOnRestored by androidx.compose.runtime.rememberUpdatedState(onRestored)
    val restorer = remember {
        if (!restoreFocus) eventsVm.browse.clear()
        SportsBrowseRestorer(eventsVm.browse, restoring = restoreFocus) { currentOnRestored() }
    }
    val scroll = remember { ScrollState(eventsVm.browse.scrollY) }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { eventsVm.browse.scrollY = scroll.value }
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        if (!restorer.pending) return@LaunchedEffect
        androidx.compose.runtime.withFrameNanos { }
        // Content may have measured shorter on the first frame; re-apply the saved offset once, no animation.
        if (scroll.value != eventsVm.browse.scrollY) scroll.scrollTo(eventsVm.browse.scrollY)
        delay(600L)
        restorer.finish() // the focused row (if any) normally finishes first; never leave the shell waiting
    }
    val selectedEventId by eventsVm.selectedEventId.collectAsStateWithLifecycle()
    // The card that opened the details panel gets focus back when the panel closes.
    var eventReturnFocus by remember { mutableStateOf<androidx.compose.ui.focus.FocusRequester?>(null) }
    val whereToWatch by eventsVm.whereToWatch.collectAsStateWithLifecycle()
    val profileId by vm.activeProfileId.collectAsStateWithLifecycle()
    val channelAccess by vm.access.collectAsStateWithLifecycle()
    // BUG-025: the list kept since the last visit can be the previous profile's; it is checked again for this one.
    val sections = remember(builtSections, channelAccess) { vm.showable(builtSections) }
    // The long-press menu names a channel, so it does not outlive the profile that opened it.
    var contextChannel by remember(profileId) { mutableStateOf<ChannelEntity?>(null) }
    val eventOverlayOpen = selectedEventId != null || whereToWatch != null || contextChannel != null
    // The long-press Multiscreen menu is an event modal too: no automatic preview behind it.
    androidx.compose.runtime.LaunchedEffect(contextChannel != null) { eventsVm.setEventMenuOpen(contextChannel != null) }
    val currentEventsState by androidx.compose.runtime.rememberUpdatedState(eventsState)
    androidx.compose.runtime.LaunchedEffect(eventOverlayOpen) {
        if (!eventOverlayOpen) {
            val target = eventReturnFocus ?: return@LaunchedEffect
            androidx.compose.runtime.withFrameNanos { } // let the panel leave composition first
            // NAV-ORPHAN-001: the opener's game may have left the slate meanwhile (its card is gone): then the
            // nearest card in its row takes focus, never the side menu. The last focused card is the opener (no card
            // takes focus while a dialog is open).
            val opener = eventsVm.browse.focus?.takeIf { it.itemKey is String } // event cards (channel cards: Long ids)
            val listed = (currentEventsState as? SportsLiveState.Content)?.slate?.eventsById?.keys.orEmpty()
            if (SportsBrowseRestoration.returnToOpener(opener, listed)) {
                runCatching { target.requestFocus() }
            } else {
                restorer.returnTarget = opener
            }
            eventReturnFocus = null
        }
    }
    // One refresh loop, alive only while Sports is composed AND the app is started: leaving Sports or
    // backgrounding the app cancels it, so nothing polls off-screen and navigation never duplicates it.
    val lifecycleOwner = LocalLifecycleOwner.current
    androidx.compose.runtime.LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { eventsVm.runWhileVisible() }
    }

    val toast = tv.own.owntv.ui.components.rememberInAppToast()
    val multiscreenFullMessage = stringResource(R.string.content_multiscreen_full)
    val multiscreenConnectionLimitMessage = stringResource(R.string.content_multiscreen_connection_limit)
    val multiscreenNotAllowedMessage = stringResource(R.string.content_multiscreen_not_allowed)
    val channelGoneMessage = stringResource(R.string.content_channel_unavailable)

    SportsPreviewDriver(eventsVm, liveVm, channelAccess, vm::mayPlay)
    val onEventFocused = remember(eventsVm) { { event: SportsEvent -> eventsVm.onEventFocused(event) } }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val slateNow = (eventsState as? SportsLiveState.Content)?.slate

    // Event channel actions. Every play / add re-verifies the channel locally at action time.
    fun watchEventChannel(event: SportsEvent, channelId: Long) {
        scope.launch {
            val verified = eventsVm.verifiedChannels(event)
            // BUG-030: the feed went (or is no longer allowed): say so instead of doing nothing.
            val pick = verified.firstOrNull { it.channel.id == channelId } ?: run { toast.show(channelGoneMessage); return@launch }
            // Explicit choice first (the pane resumes this feed when fullscreen returns), then close:
            // closing a modal with an explicit feed playing never restarts the automatic dwell.
            eventsVm.previewFeed(event, pick.channel)
            eventsVm.closeWhereToWatch()
            eventsVm.closeEvent()
            onOpenChannel(pick.channel, verified.map { it.channel })
        }
    }
    fun previewEventChannel(event: SportsEvent, channelId: Long) {
        scope.launch {
            val pick = eventsVm.reverify(event, channelId) ?: run { toast.show(channelGoneMessage); return@launch }
            eventsVm.previewFeed(event, pick.channel) // intentional: plays now, no dwell
            eventsVm.closeWhereToWatch()
        }
    }
    fun addEventToMultiscreen(event: SportsEvent) {
        scope.launch {
            val verified = eventsVm.verifiedChannels(event)
            if (verified.size == 1) {
                contextChannel = verified.single().channel // the existing Multiscreen menu
            } else {
                eventsVm.openWhereToWatch(event, SportsWhereToWatchPurpose.MULTISCREEN) // 0 explains; 2+ pick first
            }
        }
    }
    val okGestures = remember(eventsVm) {
        if (!eventsVm.eventChannelsEnabled) {
            null
        } else {
            // An open event modal owns input: nothing fires through it from a background card.
            SportsEventOkHandlers(
                blocked = { eventsVm.isEventModalOpen },
                onSingle = { event, requester ->
                    eventReturnFocus = requester
                    eventsVm.onEventOk(event) // a completed game: Game Details at once
                },
                onDouble = { event -> eventsVm.toggleEventVideo(event) },
                onLong = { event, requester ->
                    eventReturnFocus = requester
                    addEventToMultiscreen(event)
                },
            )
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onFocusChanged { if (it.hasFocus) onChildFocused() }
            .focusGroup(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 16.dp),
        ) {
            // --- STICKY / FIXED TOP AREA ---
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.common_nav_sports).uppercase(),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
                // GoatTV Test fixture mode marker (null in every other build; label text lives in src/tutorialTest).
                val fixtureLabel = remember(eventsState) { SportsFeedFixtureMode.active()?.label }
                if (fixtureLabel != null) {
                    Spacer(Modifier.width(16.dp))
                    Text(
                        text = fixtureLabel,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = Color.Black,
                        modifier = Modifier
                            .padding(bottom = 12.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFFFFC107))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceContainerLowest),
                contentAlignment = Alignment.Center,
            ) {
                SportsPreviewPane(eventsVm, eventsState, liveVm, channelAccess, vm::mayPlay) { previewState ->
                    val previewChannel by liveVm.previewChannel.collectAsStateWithLifecycle()
                    val previewPlaying = previewState != LivePreviewEngine.State.ERROR &&
                        previewState != LivePreviewEngine.State.IDLE
                    val previewLoading = previewState == LivePreviewEngine.State.LOADING
                    // BUG-025: the last focused channel outlives a profile switch; its name, logo and picture must not.
                    val currentChannel = previewChannel?.takeIf { channelAccess != null && vm.mayPlay(it) }
                    if (currentChannel != null) {
                        // The customer's own playlist / EPG logo; its initials while missing, loading or broken.
                        tv.own.owntv.features.sports.live.SportsChannelArtwork(
                            name = currentChannel.name,
                            logoUrl = currentChannel.displayLogoUrl,
                            size = 90.dp,
                            shape = RoundedCornerShape(12.dp),
                        )
                        if (previewPlaying) {
                            ExoPreviewSurface(
                                engine = liveVm.previewEngine,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        if (previewLoading) {
                            OwnTVSpinner(sizeDp = 32)
                        }
                        // Overlay info bar at bottom of preview
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .fillMaxWidth()
                                .background(Color.Black.copy(alpha = 0.7f))
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = currentChannel.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(colors.primary)
                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.sports_live_badge),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onPrimary,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                            modifier = Modifier.padding(24.dp),
                        ) {
                            OwnTVIcon(
                                icon = OwnTVIcon.LIVE_TV,
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(40.dp),
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.content_focus_channel),
                                style = MaterialTheme.typography.bodyLarge,
                                color = colors.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // --- SCROLLABLE LOWER AREA ---
            // Sports Live event rows (DigitalOcean Sports API) first, then the existing sports channel
            // rows unchanged — they still drive the sticky preview, OK → fullscreen and long-press →
            // Multiscreen. Event cards never start playback (no channels are exposed in Phase C1).
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                SportsEventsArea(
                    state = eventsState,
                    onRetry = eventsVm::retryNow,
                    query = eventsQuery,
                    readySections = readySections,
                    onSectionTitles = eventsVm::setSectionTitles,
                    onEventClick = { event, requester ->
                        eventReturnFocus = requester
                        eventsVm.openEvent(event.id)
                    },
                    onFocused = onChildFocused,
                    onSectionFocused = eventsVm::onSectionFocused,
                    onEventFocused = onEventFocused,
                    restorer = restorer,
                    okGestures = okGestures,
                )

                if (sections.isEmpty()) {
                    Text(
                        text = stringResource(R.string.sports_empty_message),
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                } else {
                    // Traditional live sports channels: a complementary browsing mode, kept below the
                    // event rows (focus → sticky preview, OK → fullscreen, long-press → Multiscreen).
                    SportsRowHeader(
                        title = stringResource(R.string.sports_channels_heading).uppercase(),
                        prominent = true,
                    )
                    sections.forEach { sectionData ->
                        key(sectionData.section) {
                            SportsSectionRow(
                                sectionData = sectionData,
                                onChannelClick = { channel ->
                                    // BUG-025: checked again at play time, not only by what the row lists.
                                    if (vm.mayPlay(channel)) onOpenChannel(channel, sectionData.channels.filter(vm::mayPlay))
                                },
                                onChannelLongClick = { channel ->
                                    contextChannel = channel
                                },
                                onChannelFocused = { channel ->
                                    eventsVm.onChannelFocused()
                                    liveVm.onChannelFocused(channel)
                                },
                                onFocused = onChildFocused,
                                restorer = restorer,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(32.dp))
            }
        }

        // Event details (OK on an event card) — information only in Phase C1.
        val selectedEvent = selectedEventId?.let { id -> (eventsState as? SportsLiveState.Content)?.slate?.eventsById?.get(id) }
        // NAV-ORPHAN-001: a dialog state whose game is no longer listed is never drawn; the view model closes it on
        // the next slate, and Back always recovers in between instead of leaving the screen.
        val orphanedDialog = (selectedEventId != null && selectedEvent == null) ||
            (whereToWatch != null && slateNow?.eventsById?.containsKey(whereToWatch?.eventId) != true)
        androidx.activity.compose.BackHandler(enabled = orphanedDialog) { eventsVm.closeOrphanedModals() }
        if (selectedEvent != null) {
            val selectedLeague = (eventsState as? SportsLiveState.Content)?.slate?.leagues?.firstOrNull { it.id == selectedEvent.leagueId }
            if (tv.own.owntv.features.sports.live.SportsEventPresentation.isFightCard(selectedEvent, selectedLeague)) {
                tv.own.owntv.features.sports.live.SportsFightDetails(event = selectedEvent, league = selectedLeague, onDismiss = { eventsVm.closeEvent() })
            } else {
                // Actions over LOCALLY verified channels only (Close alone while event channels are off).
                // BUG-030: keyed on the event's channels and the profile's rules too (it was the id only), so channels
                // arriving or going while the panel is open change its Watch / Select Channel actions.
                val verified by androidx.compose.runtime.produceState<List<tv.own.owntv.features.sports.live.ResolvedSportsChannel>>(
                    emptyList(), selectedEvent.id, selectedEvent.channels, channelAccess,
                ) {
                    if (channelAccess == null) value = emptyList() // BUG-025: not the previous profile's actions meanwhile
                    value = eventsVm.verifiedChannels(selectedEvent)
                }
                // The focused card's Game Center detail (records, Game stats); only used when it is this event's.
                // Read inside [WithGameCenterDetail], never here: a statistics refresh then recomposes the dialog
                // alone, not this whole screen (rows, cards and preview behind it).
                WithGameCenterDetail(eventsVm) { gameCenter ->
                SportsEventDetails(
                    event = selectedEvent,
                    league = selectedLeague,
                    onDismiss = { eventsVm.closeEvent() },
                    gameCenter = gameCenter,
                    actions = tv.own.owntv.features.sports.live.SportsEventPresentation.detailActions(verified.size, eventsVm.eventChannelsEnabled),
                    onAction = { action ->
                        when (action) {
                            tv.own.owntv.features.sports.live.SportsEventAction.WATCH ->
                                verified.firstOrNull()?.let { watchEventChannel(selectedEvent, it.channel.id) }
                            tv.own.owntv.features.sports.live.SportsEventAction.SELECT_CHANNEL -> {
                                eventsVm.openWhereToWatch(selectedEvent, SportsWhereToWatchPurpose.WATCH)
                                eventsVm.closeEvent()
                            }
                            tv.own.owntv.features.sports.live.SportsEventAction.ADD_TO_MULTISCREEN -> {
                                eventsVm.closeEvent()
                                addEventToMultiscreen(selectedEvent)
                            }
                            tv.own.owntv.features.sports.live.SportsEventAction.CLOSE -> eventsVm.closeEvent()
                        }
                    },
                )
                }
            }
        }

        // Where to Watch (single OK on an event; long press picks the Multiscreen feed).
        whereToWatch?.let { wtw ->
            val wtwEvent = slateNow?.eventsById?.get(wtw.eventId)
            if (wtwEvent == null) {
                androidx.compose.runtime.LaunchedEffect(wtw.eventId) { eventsVm.closeWhereToWatch() }
            } else {
                SportsWhereToWatchDialog(
                    event = wtwEvent,
                    league = slateNow.leagues.firstOrNull { it.id == wtwEvent.leagueId },
                    state = wtw,
                    onPick = { channelId ->
                        if (wtw.purpose == SportsWhereToWatchPurpose.MULTISCREEN) {
                            scope.launch {
                                val pick = eventsVm.reverify(wtwEvent, channelId) ?: run { toast.show(channelGoneMessage); return@launch }
                                contextChannel = pick.channel
                                eventsVm.closeWhereToWatch()
                            }
                        } else {
                            watchEventChannel(wtwEvent, channelId)
                        }
                    },
                    onPreview = { channelId -> previewEventChannel(wtwEvent, channelId) },
                    onGameDetails = {
                        eventsVm.openEvent(wtwEvent.id)
                        eventsVm.closeWhereToWatch()
                    },
                    onDismiss = { eventsVm.closeWhereToWatch() },
                )
            }
        }

        // Long press context menu modal
        contextChannel?.let { ch ->
            SportsContextMenu(
                channel = ch,
                isInMultiscreen = msVm.isInMultiscreen(ch.id),
                onToggleMultiscreen = {
                    if (msVm.isInMultiscreen(ch.id)) {
                        msVm.removeChannel(ch.id)
                    } else {
                        when (msVm.addChannel(ch)) {
                            tv.own.owntv.features.multiscreen.MultiscreenAddResult.FULL -> toast.show(multiscreenFullMessage)
                            tv.own.owntv.features.multiscreen.MultiscreenAddResult.NOT_ALLOWED -> toast.show(multiscreenNotAllowedMessage)
                            tv.own.owntv.features.multiscreen.MultiscreenAddResult.ADDED -> Unit
                            tv.own.owntv.features.multiscreen.MultiscreenAddResult.CONNECTION_LIMIT -> toast.show(multiscreenConnectionLimitMessage)
                        }
                    }
                    contextChannel = null
                },
                onOpenMultiscreen = {
                    contextChannel = null
                    onOpenMultiscreen()
                },
                onDismiss = { contextChannel = null },
            )
        }
    }
}

/**
 * The ONE in-pane playback driver (one preview engine, one audio path):
 *  - channel mode: the existing channel preview after the 400ms focus debounce;
 *  - event Game Center: stops the pane video (crossing event cards stops nothing twice — no-op when idle);
 *  - event video: tunes the event's locally verified channel (its dwell already happened).
 * Reads the preview mode here, not in [SportsScreen], so a card focus change never recomposes the rows.
 */
@Composable
private fun SportsPreviewDriver(
    eventsVm: SportsEventsViewModel,
    liveVm: LiveViewModel,
    access: tv.own.owntv.core.content.LiveChannelAccess?,
    mayPlay: (ChannelEntity) -> Boolean,
) {
    androidx.compose.runtime.DisposableEffect(liveVm) { onDispose { liveVm.cancelPreviewLookup() } }
    val previewChannel by liveVm.previewChannel.collectAsStateWithLifecycle()
    val previewArmed by liveVm.previewArmed.collectAsStateWithLifecycle()
    val previewMode by eventsVm.previewMode.collectAsStateWithLifecycle()
    val channelKey = if (previewMode == SportsPreviewMode.ChannelVideo) previewChannel?.id else null
    // BUG-025: every preview is checked against the active profile's rules right before it plays. A feed
    // remembered from before a profile switch, or any channel the profile may not watch, never starts; the
    // effect re-runs when the rules change, so a refused feed stops and an allowed one resumes.
    val previewReady by liveVm.previewReady.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(previewMode, channelKey, previewArmed, access, previewReady) {
        driveSportsPreview(
            mode = previewMode,
            focusedChannel = previewChannel,
            armed = previewArmed,
            mayPlay = mayPlay,
            settle = { delay(400L) }, // 400ms Sports focus debounce
            play = { liveVm.previewFromSports(it, mayPlay) },
            stop = liveVm::stopPanePreview,
        )
    }
}

/**
 * Observes the focused event's Game Center detail in its own recomposition scope and hands it to [content]
 * (null unless Ready). A statistics refresh restarts only this scope and what [content] draws with it.
 */
@Composable
private fun WithGameCenterDetail(
    eventsVm: SportsEventsViewModel,
    content: @Composable (tv.own.owntv.features.sports.live.GameCenterDetail?) -> Unit,
) {
    val gcState by eventsVm.gameCenterDetail.collectAsStateWithLifecycle()
    content((gcState as? tv.own.owntv.features.sports.live.GameCenterDetailState.Ready)?.detail)
}

/**
 * Sticky preview content: the focused event's Game Center, otherwise [channelContent] (the existing
 * channel video preview). The only place that observes focus-driven preview state.
 */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.SportsPreviewPane(
    eventsVm: SportsEventsViewModel,
    eventsState: SportsLiveState,
    liveVm: LiveViewModel,
    access: tv.own.owntv.core.content.LiveChannelAccess?,
    mayPlay: (ChannelEntity) -> Boolean,
    channelContent: @Composable androidx.compose.foundation.layout.BoxScope.(LivePreviewEngine.State) -> Unit,
) {
    val engineState by liveVm.previewEngine.state.collectAsStateWithLifecycle()
    val previewMode by eventsVm.previewMode.collectAsStateWithLifecycle()
    val gameCenterDetail by eventsVm.gameCenterDetail.collectAsStateWithLifecycle()
    val slate = (eventsState as? SportsLiveState.Content)?.slate
    val focusedEvent = when (val mode = previewMode) {
        is SportsPreviewMode.EventGameCenter -> mode.eventId
        is SportsPreviewMode.EventVideo -> mode.eventId
        SportsPreviewMode.ChannelVideo -> null
    }?.let { id -> slate?.eventsById?.get(id) }
    // BUG-025: the event video names its channel, so it shows only while this profile may watch it (else Game Center).
    val videoMode = (previewMode as? SportsPreviewMode.EventVideo)?.takeIf { access != null && mayPlay(it.channel) }
    if (focusedEvent != null && videoMode != null) {
        SportsEventVideoPane(
            event = focusedEvent,
            channel = videoMode.channel,
            engine = liveVm.previewEngine,
            engineState = engineState,
            onFailed = { eventsVm.onEventVideoFailed(focusedEvent.id) },
            onThisChannel = { liveVm.previewIsOn(videoMode.channel) },
        )
    } else if (focusedEvent != null) {
        SportsGameCenterPreview(
            event = focusedEvent,
            league = slate?.leagues?.firstOrNull { it.id == focusedEvent.leagueId },
            detailState = gameCenterDetail,
            modifier = Modifier.fillMaxSize(),
        )
    } else {
        channelContent(engineState)
    }
}

/**
 * Popular Events + league rows from the Sports API. Loading / unavailable states render inline and
 * never displace the channel rows below; once a slate exists it stays visible through failed refreshes.
 */
@Composable
private fun SportsEventsArea(
    state: SportsLiveState,
    /** BUG-024: refresh now (the automatic retry may be minutes away). */
    onRetry: () -> Unit,
    query: String,
    /** Rows computed by [SportsEventsViewModel.readySections]; null until its first result. */
    readySections: tv.own.owntv.features.sports.live.SportsReadySections?,
    onSectionTitles: (tv.own.owntv.features.sports.live.SportsSectionTitles) -> Unit,
    onEventClick: (SportsEvent, androidx.compose.ui.focus.FocusRequester) -> Unit,
    onFocused: () -> Unit,
    /** 4.6.7: a row gained focus: its sport is loaded first. */
    onSectionFocused: (tv.own.owntv.features.sports.live.SportsEventSection) -> Unit,
    onEventFocused: (SportsEvent) -> Unit,
    restorer: SportsBrowseRestorer,
    okGestures: SportsEventOkHandlers?,
) {
    val colors = OwnTVTheme.colors
    when (state) {
        SportsLiveState.Loading -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(start = 4.dp),
        ) {
            OwnTVSpinner(sizeDp = 24)
            Text(stringResource(R.string.sports_events_loading), style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
        }
        SportsLiveState.TemporarilyUnavailable -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(start = 4.dp),
        ) {
            Text(
                text = stringResource(R.string.sports_events_unavailable),
                style = MaterialTheme.typography.bodyLarge,
                color = colors.onSurfaceVariant,
            )
            tv.own.owntv.ui.components.OwnTVButton(
                label = stringResource(R.string.common_retry),
                onClick = onRetry,
                compact = true,
                modifier = Modifier.onFocusChanged { if (it.isFocused) onFocused() },
            )
        }
        is SportsLiveState.Content -> {
            val popularTitle = stringResource(R.string.sports_popular_events)
            // One row per grouped sport (Soccer = every enabled competition); titles localized here.
            val soccerTitle = stringResource(R.string.sports_section_soccer)
            val mmaTitle = stringResource(R.string.sports_section_mma)
            val boxingTitle = stringResource(R.string.sports_section_boxing)
            val sectionTitles = remember(popularTitle, soccerTitle, mmaTitle, boxingTitle) {
                tv.own.owntv.features.sports.live.SportsSectionTitles(
                    popularTitle, mapOf("soccer" to soccerTitle, "mma" to mmaTitle, "boxing" to boxingTitle),
                )
            }
            androidx.compose.runtime.LaunchedEffect(sectionTitles) { onSectionTitles(sectionTitles) }
            // 4.6.6 perf: the rows come ready from the view model (computed off the main thread, re-checked when the next
            // game could expire, also while the slate is frozen offline). Until its first result arrives (first frame
            // only) they are computed here once.
            val eventSections = readySections?.sections ?: remember(state.slate, query, sectionTitles) {
                tv.own.owntv.features.sports.live.SportsSectionsPipeline.build(state.slate, query, sectionTitles, System.currentTimeMillis())
            }
            val leaguesById = remember(state.slate.leagues) { state.slate.leagues.associateBy { it.id } }
            // 4.6.5: the device feed's per-league progress, so an empty row says "Loading games…" until an answer
            // confirms it (never a misleading "No games scheduled" while loading).
            val feedStatus by tv.own.owntv.features.sports.live.SportsFeedFocus.leagueStatus.collectAsStateWithLifecycle()
            val emptyReasons = remember(eventSections, state.stale, feedStatus) {
                eventSections.filter { it.isEmptyLeague }.associate { it.key to SportsSlateLogic.emptyReason(it, appStale = state.stale, feed = feedStatus) }
            }
            if (state.stale) {
                Text(
                    text = stringResource(R.string.sports_events_stale),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
            // Every row empty: "Loading games…" while any first answer is pending; the general "No games" line only
            // when every row's answer confirms it (unavailable / stale rows explain themselves).
            val allEmptyText = when {
                eventSections.any { !it.isEmptyLeague } -> null
                emptyReasons.values.any { it == SportsEmptyReason.LOADING } -> R.string.sports_events_loading
                emptyReasons.values.all { it == SportsEmptyReason.NO_GAMES } -> R.string.sports_events_empty
                else -> null
            }
            if (allEmptyText != null) {
                Text(
                    text = stringResource(allEmptyText),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
            eventSections.forEach { section ->
                // Keyed by section so an inserted/removed row never re-creates (and unfocuses) the others.
                key(section.key) {
                    if (section.isEmptyLeague) {
                        // One focusable status card: reachable by D-pad and scrolled into view; never a trap
                        // (Left / Right have nowhere to go, Up / Down move on). Unavailable data is never "No games".
                        tv.own.owntv.features.sports.live.SportsEmptyLeagueRow(
                            section = section,
                            reason = emptyReasons[section.key] ?: SportsSlateLogic.emptyReason(section, appStale = state.stale, feed = feedStatus),
                            onFocused = { onFocused(); onSectionFocused(section) },
                        )
                    } else {
                        SportsEventRow(
                            section = section,
                            leaguesById = leaguesById,
                            onEventClick = onEventClick,
                            onFocused = { onFocused(); onSectionFocused(section) },
                            onEventFocused = onEventFocused,
                            restorer = restorer,
                            okGestures = okGestures,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SportsSectionRow(
    sectionData: SportsSectionData,
    onChannelClick: (ChannelEntity) -> Unit,
    onChannelLongClick: (ChannelEntity) -> Unit,
    onChannelFocused: (ChannelEntity) -> Unit,
    onFocused: () -> Unit,
    restorer: SportsBrowseRestorer,
) {
    val colors = OwnTVTheme.colors
    // Stable identity: the channel id (same key the LazyRow uses).
    val rowKey = "channels:" + sectionData.section.name
    val keys: List<Any> = remember(sectionData.channels) { sectionData.channels.map { it.id } }
    val listState = rememberSportsRowState(restorer, rowKey, keys)
    val requesters = remember(rowKey) { HashMap<Any, androidx.compose.ui.focus.FocusRequester>() }
    SportsRowFocusRestore(restorer, rowKey, keys, listState, requesters)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(sectionData.section.labelRes),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurface,
            modifier = Modifier.padding(start = 4.dp),
        )

        LazyRow(
            state = listState,
            modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.hasFocus) onFocused() },
            contentPadding = PaddingValues(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            itemsIndexed(sectionData.channels, key = { _, ch -> ch.id }) { index, channel ->
                val requester = remember(channel.id) { requesters.getOrPut(channel.id) { androidx.compose.ui.focus.FocusRequester() } }
                SportsChannelCard(
                    channel = channel,
                    onClick = { onChannelClick(channel) },
                    onLongClick = { onChannelLongClick(channel) },
                    onFocusChanged = { focused ->
                        if (focused) {
                            restorer.onItemFocused(rowKey, channel.id, index)
                            onChannelFocused(channel)
                        }
                    },
                    modifier = Modifier.focusRequester(requester),
                )
            }
        }
    }
}

@Composable
private fun SportsChannelCard(
    channel: ChannelEntity,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OwnTVTheme.colors

    FocusableSurface(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier
            .width(180.dp)
            .aspectRatio(16f / 10f)
            .onFocusChanged { onFocusChanged(it.hasFocus) },
        shape = RoundedCornerShape(Dimens.CardCorner),
        focusedContainerColor = colors.surfaceContainerHigh,
        unfocusedContainerColor = colors.surfaceContainer,
        contentAlignment = Alignment.Center,
    ) { focused ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            // The customer's own playlist / EPG logo; the channel's initials while missing, loading or broken.
            tv.own.owntv.features.sports.live.SportsChannelArtwork(
                name = channel.name,
                logoUrl = channel.displayLogoUrl,
                size = 56.dp,
                shape = RoundedCornerShape(8.dp),
            )

            Spacer(Modifier.height(8.dp))

            Text(
                text = channel.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (focused) colors.onSurface else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SportsContextMenu(
    channel: ChannelEntity,
    isInMultiscreen: Boolean,
    onToggleMultiscreen: () -> Unit,
    onOpenMultiscreen: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = OwnTVTheme.colors
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    androidx.activity.compose.BackHandler { onDismiss() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .modalScrim()
            .trapAllFocusExit()
            .focusGroup()
            .longPressMenuGuard(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.dialogPanel(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = channel.name,
                style = MaterialTheme.typography.titleMedium,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))

            // Add/Remove from Multiview
            FocusableSurface(
                onClick = onToggleMultiscreen,
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                shape = RoundedCornerShape(12.dp),
                surface = GlassSurface.DIALOGS,
                contentAlignment = Alignment.CenterStart,
            ) { focused ->
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OwnTVIcon(
                        icon = OwnTVIcon.ADD,
                        tint = if (focused) colors.onPrimaryContainer else colors.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = if (isInMultiscreen) stringResource(R.string.content_multiscreen_remove) else stringResource(R.string.content_multiscreen_add),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (focused) colors.onPrimaryContainer else colors.onSurface,
                    )
                }
            }

            // Open Multiview
            FocusableSurface(
                onClick = onOpenMultiscreen,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                surface = GlassSurface.DIALOGS,
                contentAlignment = Alignment.CenterStart,
            ) { focused ->
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OwnTVIcon(
                        icon = OwnTVIcon.ZOOM,
                        tint = if (focused) colors.onPrimaryContainer else colors.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = stringResource(R.string.content_multiscreen),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (focused) colors.onPrimaryContainer else colors.onSurface,
                    )
                }
            }

            Spacer(Modifier.height(4.dp))

            // Close
            FocusableSurface(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                surface = GlassSurface.DIALOGS,
                contentAlignment = Alignment.CenterStart,
            ) { focused ->
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OwnTVIcon(
                        icon = OwnTVIcon.CLOSE,
                        tint = if (focused) colors.onPrimaryContainer else colors.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = stringResource(R.string.content_close),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (focused) colors.onPrimaryContainer else colors.onSurface,
                    )
                }
            }
        }
    }
}
