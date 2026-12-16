package tv.own.owntv.features.sports.live

import androidx.lifecycle.ViewModel
import tv.own.owntv.BuildConfig
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * Event side of the Sports screen. The channel rows keep their own [tv.own.owntv.features.sports.SportsViewModel];
 * this one only exposes the app-scoped [SportsLiveStore] plus UI selection/search state and the
 * sticky preview's mode / Game Center detail ([SportsPreviewController]).
 */
class SportsEventsViewModel(
    private val store: SportsLiveStore,
    gameCenter: SportsGameCenterConfig,
    private val connectivity: tv.own.owntv.core.network.ConnectivityObserver,
    settings: tv.own.owntv.features.settings.data.SettingsRepository,
) : ViewModel() {

    /** The store's slate; in debug fixture mode, with the Game Center fixtures at the front of Popular. */
    val state: StateFlow<SportsLiveState> = gameCenter.fixtures?.let { fixtures ->
        store.state
            .map { SportsGameCenterFixtureMerge.withFixtures(it, fixtures, System.currentTimeMillis()) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, SportsGameCenterFixtureMerge.withFixtures(store.state.value, fixtures, System.currentTimeMillis()))
    } ?: store.state

    private val channelSource = gameCenter.channelSource
    private val resolver = gameCenter.resolver

    /** Event channel actions (Where to Watch, event video, event Multiscreen): off in release today. */
    val eventChannelsEnabled: Boolean = gameCenter.channelsEnabled

    private val preview = SportsPreviewController(
        scope = viewModelScope,
        source = gameCenter.detailSource,
        channels = { event -> verifiedChannels(event) },
        channelsEnabled = eventChannelsEnabled,
        deviceAllowed = SportsFeedFlags::network,
    )

    /** Remote withdrawal of the device feed: device-derived Game Center data leaves the screen at once. */
    private val onDeviceFeedOff: () -> Unit = { viewModelScope.launch { preview.onDeviceFeedWithdrawn() } }

    /** Sticky preview content: channel video, the focused event's Game Center, or its event video. */
    val previewMode: StateFlow<SportsPreviewMode> = preview.mode

    /** Game Center detail for the focused event (guarded by event id). */
    val gameCenterDetail: StateFlow<GameCenterDetailState> = preview.detail

    /** Sports browsing position, kept while fullscreen / Multiscreen replaces the Sports screen. */
    val browse = SportsBrowseState()

    private val _query = MutableStateFlow("")
    /** Search across team names/abbreviations/titles (architecture for C2 search UI). */
    val query: StateFlow<String> = _query.asStateFlow()

    private val sectionTitles = MutableStateFlow<SportsSectionTitles?>(null)

    /**
     * The event rows for the current slate, query and titles, computed off the main thread (4.6.6 perf; the screen
     * computed them in composition after every device update). Null until the screen gave its titles.
     */
    val readySections: StateFlow<SportsReadySections?> =
        SportsSectionsPipeline.sections(state, query, sectionTitles, kotlinx.coroutines.Dispatchers.Default, System::currentTimeMillis)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(SECTIONS_STOP_MS), null)

    /** The screen's localized row titles (they follow the app language). */
    fun setSectionTitles(titles: SportsSectionTitles) { sectionTitles.value = titles }

    private val _selectedEventId = MutableStateFlow<String?>(null)
    /** Event whose detail panel is open (OK on a card). */
    val selectedEventId: StateFlow<String?> = _selectedEventId.asStateFlow()

    private val _whereToWatch = MutableStateFlow<SportsWhereToWatchState?>(null)
    /** The Where to Watch dialog (single OK / long press on an event), or null when closed. */
    val whereToWatch: StateFlow<SportsWhereToWatchState?> = _whereToWatch.asStateFlow()
    private var whereToWatchJob: kotlinx.coroutines.Job? = null

    /** Counts profile changes: channels matched before the last one are never shown. */
    private var profileEpoch = 0

    init {
        SportsDeviceFeedRemote.onDisabled(onDeviceFeedOff)
        // BUG-025 (Phase 10M): this view model outlives a profile switch, and what it holds names channels. Where to
        // Watch stayed open with the previous profile's list, and the pane kept its event video and feed.
        viewModelScope.launch {
            var last: Long? = null
            settings.activeProfileId.collect { id ->
                if (last != null && id != last) onProfileChanged()
                last = id
            }
        }
        // NAV-ORPHAN-001: an event dialog follows the slate. When its game leaves it (the window moves on, the game
        // expires, the device feed is withdrawn, the app returns from the screensaver or background to a newer
        // slate) the dialog cannot be drawn any more, so it is closed instead of staying open invisibly, where it
        // blocked every event card's OK. Score updates and re-sorting keep the event id, so open dialogs stay.
        viewModelScope.launch { state.collect { closeOrphanedModals() } }
    }

    override fun onCleared() {
        SportsDeviceFeedRemote.removeOnDisabled(onDeviceFeedOff)
        super.onCleared()
    }

    private fun onProfileChanged() {
        profileEpoch++
        closeWhereToWatch()
        preview.onProfileChanged(::latestEvent)
    }

    private fun latestEvent(id: String): SportsEvent? = (state.value as? SportsLiveState.Content)?.slate?.eventsById?.get(id)

    /**
     * The event's channels that pass LOCAL verification right now (active Xtream source, sourceId +
     * remoteId, EPG / name agreement), in backend rank order. Empty whenever event channels are off.
     */
    suspend fun verifiedChannels(event: SportsEvent): List<ResolvedSportsChannel> {
        if (!eventChannelsEnabled) return emptyList()
        val r = resolver ?: return emptyList()
        val refs = channelSource.refs(event)
        if (refs.isEmpty()) return emptyList()
        val resolution = r.resolve(refs)
        if (BuildConfig.DEBUG) {
            // Counts only (no URLs, no credentials): how backend matches fare on this device.
            val reasons = resolution.rejected.groupingBy { it.reason }.eachCount()
            SafeLog.d(TAG, "event=${event.id} refs=${refs.size} accepted=${resolution.accepted.size} rejected=$reasons")
        }
        return resolution.accepted
    }

    companion object {
        private const val TAG = "SportsChannels"
        private const val SECTIONS_STOP_MS = 5_000L

        /** A completed game: OK opens its Game Details (stats) instead of Where to Watch. */
        fun okOpensGameDetails(e: SportsEvent): Boolean = e.status == SportsEventStatus.FINAL
    }

    /** BUG-026: why an event has no channel to offer, when the customer can do something about it. */
    suspend fun needsActivePlaylist(event: SportsEvent): Boolean {
        if (!eventChannelsEnabled) return false
        val r = resolver ?: return false
        val refs = channelSource.refs(event)
        if (refs.isEmpty()) return false
        return r.resolve(refs).rejected.any { it.reason == RejectReason.NO_ACTIVE_PLAYLIST }
    }

    /** Re-verify one channel at action time; null if it no longer passes (never play an unverified feed). */
    suspend fun reverify(event: SportsEvent, channelId: Long): ResolvedSportsChannel? =
        verifiedChannels(event).firstOrNull { it.channel.id == channelId }

    fun openWhereToWatch(event: SportsEvent, purpose: SportsWhereToWatchPurpose) {
        if (!eventChannelsEnabled) return
        if (latestEvent(event.id) == null) return // NAV-ORPHAN-001: never a dialog for a game no longer listed
        whereToWatchJob?.cancel()
        val opened = latestEvent(event.id) ?: event
        _whereToWatch.value = SportsWhereToWatchState(event.id, purpose, channels = null, channelStatus = opened.channelStatus)
        syncEventModal()
        SportsFeedWiring.prioritizeMatch(setOf(event.id)) // asked first, now (MATCH-LATENCY)
        val epoch = profileEpoch
        whereToWatchJob = viewModelScope.launch {
            // 4.6.6 MATCH-LATENCY: the dialog follows the game: a channel answer arriving while it is open fills the list
            // in place (rows keep their keys, so focus stays on the same channel).
            state.map { latestEvent(event.id) ?: event }
                .map { it.channels to it.channelStatus }
                .distinctUntilChanged()
                .collectLatest { (_, status) ->
                    val current = latestEvent(event.id) ?: event
                    val list = verifiedChannels(current)
                    val choose = list.isEmpty() && needsActivePlaylist(current)
                    if (epoch == profileEpoch && _whereToWatch.value?.eventId == event.id) {
                        _whereToWatch.value = SportsWhereToWatchState(
                            event.id, purpose, list, preview.selectedFeedFor(event.id), needsActivePlaylist = choose,
                            channelStatus = if (list.isEmpty()) status else null,
                        )
                    }
                }
        }
    }

    /**
     * Single OK on an event card (event channels on). A completed game (owner 14 Dec 2026) opens Game Details with its
     * Game stats (final score, box score, team and player stats, summary) at once, never a "no channels" Where to
     * Watch: finals past ~18 h come with no channels at all. Every other game opens Where to Watch.
     */
    fun onEventOk(event: SportsEvent) {
        if (okOpensGameDetails(latestEvent(event.id) ?: event)) openEvent(event.id)
        else openWhereToWatch(event, SportsWhereToWatchPurpose.WATCH)
    }

    fun closeWhereToWatch() {
        whereToWatchJob?.cancel()
        _whereToWatch.value = null
        syncEventModal()
    }

    /** Double OK on an event card. */
    fun toggleEventVideo(event: SportsEvent) = preview.toggleEventVideo(event)

    /** Where to Watch → Preview: the pane plays this (re-verified) feed and remembers it for the event. */
    fun previewFeed(event: SportsEvent, channel: tv.own.owntv.core.database.entity.ChannelEntity) = preview.selectFeed(event, channel)

    fun rememberFeed(eventId: String, channelId: Long) = preview.rememberFeed(eventId, channelId)

    /** The pane's event video failed to start / died: back to Game Center, no automatic retry. */
    fun onEventVideoFailed(eventId: String) = preview.onEventVideoFailed(eventId)

    fun setQuery(value: String) { _query.value = value }
    fun openEvent(id: String) {
        if (latestEvent(id) == null) return // NAV-ORPHAN-001: a game no longer listed opens nothing invisible
        _selectedEventId.value = id
        syncEventModal()
    }
    fun closeEvent() { _selectedEventId.value = null; syncEventModal() }

    private var eventMenuOpen = false

    /** The event's Multiscreen menu (long press) is showing — an event modal like the others. */
    fun setEventMenuOpen(open: Boolean) { eventMenuOpen = open; syncEventModal() }

    /**
     * True while any event modal owns input (Where to Watch, Game Details, the event Multiscreen menu):
     * automatic preview is suspended and event-card OK gestures are ignored.
     */
    val isEventModalOpen: Boolean
        // Only a dialog that can be drawn counts: one whose game is still in the slate (NAV-ORPHAN-001).
        get() = _whereToWatch.value?.eventId?.let(::latestEvent) != null ||
            _selectedEventId.value?.let(::latestEvent) != null ||
            eventMenuOpen

    /**
     * NAV-ORPHAN-001: closes Game Details (with its Game stats) and Where to Watch when their game is no longer in
     * the slate. Returns true when something was closed. Runs on every slate change and on Back.
     */
    fun closeOrphanedModals(): Boolean {
        var closed = false
        val selected = _selectedEventId.value
        if (selected != null && latestEvent(selected) == null) {
            _selectedEventId.value = null
            closed = true
        }
        val wtw = _whereToWatch.value
        if (wtw != null && latestEvent(wtw.eventId) == null) {
            whereToWatchJob?.cancel()
            _whereToWatch.value = null
            closed = true
        }
        if (closed) syncEventModal()
        return closed
    }

    private fun syncEventModal() {
        preview.setModalOpen(isEventModalOpen, ::latestEvent)
    }

    /** An event card gained focus: Game Center immediately; a LIVE event with a verified channel may
     *  hand over to video after the stable-focus dwell. No player work and no I/O happen here. */
    fun onEventFocused(event: SportsEvent) = preview.onEventFocused(event)

    /** A Sports channel gained focus: the existing channel video preview takes the pane back. */
    fun onChannelFocused() = preview.onChannelFocused()

    /**
     * Refresh loop for the visible screen: call from a lifecycle-scoped effect (cancelled when Sports
     * leaves composition or the app stops), so there is never more than one loop and nothing polls in
     * the background. Respects the store's schedule, so returning to Sports doesn't refetch early.
     */
    suspend fun runWhileVisible() {
        // BUG-022: the Game Center loop now follows the same window as the slate loop (Sports composed AND the app
        // started): it stops when this is cancelled and resumes when it runs again.
        preview.onVisible()
        SportsFeedFocus.visible = true
        SportsTiming.visible()
        try {
            kotlinx.coroutines.coroutineScope {
                launch { store.state.collect { SportsTiming.slate(it) } } // counts-only timing lines (measurements)
                launch { store.state.collect { SportsTrace.slate(it) } } // GoatTV Test only, adb-enabled per-event trace
                // Adaptive device polling: the league of the game in the pane / Game Center / detail panel is "in view".
                launch {
                    kotlinx.coroutines.flow.combine(previewMode, selectedEventId, state, whereToWatch) { mode, selected, slateState, wtw ->
                        val byId = (slateState as? SportsLiveState.Content)?.slate?.eventsById.orEmpty()
                        val focused = when (mode) {
                            is SportsPreviewMode.EventGameCenter -> mode.eventId
                            is SportsPreviewMode.EventVideo -> mode.eventId
                            SportsPreviewMode.ChannelVideo -> null
                        }
                        val ids = listOfNotNull(wtw?.eventId, focused, selected).filterTo(LinkedHashSet()) { it in byId }
                        ids to ids.mapNotNullTo(HashSet()) { byId[it]?.leagueId }
                    }.distinctUntilChanged().collect { (ids, leagues) ->
                        // 4.6.6 MATCH-LATENCY: the game in Where to Watch / Game Center / the pane is matched first.
                        SportsFeedWiring.prioritizeMatch(ids)
                        if (leagues != SportsFeedFocus.leagues) {
                            SportsFeedFocus.leagues = leagues
                            SportsFeedWiring.wakeFeed()
                        }
                    }
                }
                // Device ESPN scores: their own request scheduler (only while Sports is visible, like this loop; it
                // works off the main thread), and every stored answer applied to the screen at once instead of at the
                // next backend refresh (no backend request for that). Answers close together are one pass (4.6.6 perf).
                launch { SportsFeedWiring.runScheduler() }
                // 4.6.6 MATCH-LATENCY: channel matching runs on its own queue (never inside a backend refresh), and each
                // answer is applied like a score answer: at once, paced with them, off the main thread.
                // Started at once (before the first refresh below), so a refresh never sends match requests itself.
                launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { SportsFeedWiring.runMatcher() }
                launch {
                    kotlinx.coroutines.flow.merge(SportsFeedWiring.revisions(), SportsFeedWiring.matchRevisions())
                        .collectPaced(DEVICE_APPLY_MIN_SPACING_MS) { if (store.applyDeviceUpdate()) wake.trySend(Unit) }
                }
                // BUG-024: back on screen after a failure (TV wake, Wi-Fi just back): try now, not after the back-off.
                store.refreshNowIfFailing()
                // GoatTV Test device feed not filled yet: ask now, so the league in view appears first and quickly.
                store.refreshSoonIfFilling()
                // ...and the moment the network returns while it is failing (a change only; not the current value).
                launch {
                    connectivity.isOnline
                        .distinctUntilChanged()
                        .drop(1)
                        .filter { it }
                        .collect { if (store.refreshNowIfFailing()) wake.trySend(Unit) }
                }
                while (true) {
                    val wait = store.millisUntilDue()
                    if (wait > 0) {
                        // A refresh made in between (Retry, network back) moves the schedule: wake and re-read it.
                        kotlinx.coroutines.withTimeoutOrNull(wait) { wake.receive() }
                        continue
                    }
                    store.refresh()
                }
            }
        } finally {
            preview.onHidden()
            SportsFeedFocus.visible = false
            SportsFeedFocus.leagues = emptySet()
            SportsFeedWiring.prioritizeMatch(emptySet())
        }
    }

    /** Wakes the refresh loop after a refresh made outside it (Retry, network back), so it never repeats one. */
    private val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /** BUG-024: the Retry button on "temporarily unavailable". */
    fun retryNow() {
        viewModelScope.launch { if (store.refreshNowIfFailing()) wake.trySend(Unit) }
    }
}

enum class SportsWhereToWatchPurpose {
    /** Single OK: watch (fullscreen) or preview a feed. */
    WATCH,

    /** Long press: pick the feed to add to Multiscreen. */
    MULTISCREEN,
}

/** Where to Watch dialog state. [channels] is null while the local verification runs. */
data class SportsWhereToWatchState(
    val eventId: String,
    val purpose: SportsWhereToWatchPurpose,
    val channels: List<ResolvedSportsChannel>?,
    /** The feed already chosen for this event in this session, if any (marked in the list). */
    val selectedChannelId: Long? = null,
    /** BUG-026: nothing to offer because several Xtream playlists exist and none is the active one. */
    val needsActivePlaylist: Boolean = false,
    /** 4.6.6 MATCH-LATENCY: why a device game has no channel yet (finding / retrying / none); null = known. */
    val channelStatus: SportsChannelStatus? = null,
)
