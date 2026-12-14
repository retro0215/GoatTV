package tv.own.owntv.features.sports.live

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tv.own.owntv.core.database.entity.ChannelEntity
import kotlin.coroutines.cancellation.CancellationException

/**
 * What the sticky Sports preview shows. Event metadata/stats ([EventGameCenter]) never touch the
 * player; [ChannelVideo] and [EventVideo] both drive the ONE existing in-pane preview engine.
 */
sealed interface SportsPreviewMode {
    /** A traditional Sports channel is (or was last) focused: the existing channel video preview. */
    data object ChannelVideo : SportsPreviewMode

    /** An event card is focused: Game Center, rendered immediately from the event's local data. */
    data class EventGameCenter(val eventId: String) : SportsPreviewMode

    /** A LIVE event's locally verified channel playing in the pane (dwell, double OK or Where to Watch). */
    data class EventVideo(val eventId: String, val channel: ChannelEntity) : SportsPreviewMode

    companion object {
        /** Stable focus on a LIVE event with a verified channel before Game Center hands over to video. */
        const val EVENT_VIDEO_SETTLE_MS: Long = 3000L
    }
}

/**
 * Preview mode + Game Center detail + event video for the focused event.
 *
 * Focus changes are synchronous state writes (no I/O, no player work), so crossing many cards with the
 * D-pad costs nothing: the previous event's detail request and its video dwell are cancelled before
 * anything starts for the next one, and late results for an event that is no longer focused are
 * ignored. Channel resolution (local DB only) runs only once a dwell completes or on an explicit
 * action — never per card crossed.
 */
class SportsPreviewController(
    private val scope: CoroutineScope,
    private val source: GameCenterDetailSource,
    /** The event's channels that passed LOCAL verification, in backend rank order. */
    private val channels: suspend (SportsEvent) -> List<ResolvedSportsChannel> = { emptyList() },
    private val channelsEnabled: Boolean = false,
    private val dwell: suspend () -> Unit = { delay(SportsPreviewMode.EVENT_VIDEO_SETTLE_MS) },
    /**
     * Every Game Center wait: the stable-focus settle ([DETAIL_SETTLE_MS]) before the first request and
     * the refresh/retry delays after it. Injectable so tests control time.
     */
    private val detailWait: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = System::currentTimeMillis,
    /** Whether device-derived Game Center data may still be shown (the device feed's remote grant). */
    private val deviceAllowed: () -> Boolean = { true },
) {
    private val _mode = MutableStateFlow<SportsPreviewMode>(SportsPreviewMode.ChannelVideo)
    val mode: StateFlow<SportsPreviewMode> = _mode.asStateFlow()

    private val _detail = MutableStateFlow<GameCenterDetailState>(GameCenterDetailState.Idle)
    val detail: StateFlow<GameCenterDetailState> = _detail.asStateFlow()

    private var detailJob: Job? = null
    private var videoJob: Job? = null
    /** A Game Center request is on its way now (not waiting between requests). */
    private var detailFetching = false

    /** Game Center responses for this Sports session (in memory only; freshness = backend refresh hint). */
    private val detailCache = GameCenterSessionCache(clock)

    /** Feed the user picked per event (this Sports session only; never persisted). */
    private val selectedFeed = HashMap<String, Long>()

    /**
     * Events whose video failed: no AUTOMATIC retry while the event stays focused (no retry loop).
     * Cleared when focus leaves the event, or by a deliberate action (double OK / picking a feed).
     */
    private val failedVideo = HashSet<String>()

    /** True while an event modal (Where to Watch, Game Details, the event's Multiscreen menu) is open. */
    private var modalOpen = false

    /** The focused event when the modal opened: the only one whose dwell may restart on close. */
    private var modalEventId: String? = null

    /** The current [SportsPreviewMode.EventVideo] came from the dwell (not an explicit user choice). */
    private var autoVideo = false

    fun onEventFocused(event: SportsEvent) {
        val previous = focusedEventId()
        if (previous == event.id) return // same card (e.g. back from a dialog): keep its state
        previous?.let { failedVideo -= it } // leaving a failed event re-allows it next time
        cancelVideoWork()
        autoVideo = false
        _mode.value = SportsPreviewMode.EventGameCenter(event.id)
        loadDetail(event.id)
        startDwell(event)
    }

    /**
     * An event modal opened or closed. Opening suspends automatic preview: the running dwell is
     * cancelled and an auto-started video behind it returns to Game Center (an explicitly chosen feed
     * keeps playing). Closing with the same event still focused, still existing and still eligible
     * starts a FRESH dwell from zero — never the remainder of the old one. [latest] returns the event's
     * current data (null if it no longer exists).
     */
    fun setModalOpen(open: Boolean, latest: (String) -> SportsEvent?) {
        if (open == modalOpen) return
        modalOpen = open
        if (open) {
            modalEventId = focusedEventId()
            cancelVideoWork()
            val current = _mode.value
            if (current is SportsPreviewMode.EventVideo && autoVideo) {
                autoVideo = false
                _mode.value = SportsPreviewMode.EventGameCenter(current.eventId)
            }
            // Game Stats priority: Game Details opened while its detail is missing or waiting for a retry asks again
            // now (what is held stays on screen meanwhile), never at the end of the earlier retry wait.
            val id = modalEventId
            if (id != null && visible && !detailFetching && needsDetailNow(id)) loadDetail(id, immediate = true)
            return
        }
        val id = modalEventId
        modalEventId = null
        if (id == null || focusedEventId() != id || _mode.value != SportsPreviewMode.EventGameCenter(id)) return
        val event = latest(id) ?: return
        startDwell(event)
    }

    /**
     * BUG-025 (Phase 10M): the profile changed. Everything that names a channel belongs to the previous profile: the
     * event video showing it, a match still running, the feeds picked and the failures. The pane goes back to Game
     * Center (events and scores are not profile content). The focused event may start over under the new profile's
     * rules, with a fresh dwell. [latest] returns the event's current data (null if it no longer exists).
     */
    fun onProfileChanged(latest: (String) -> SportsEvent?) {
        profileEpoch++
        cancelVideoWork()
        selectedFeed.clear()
        failedVideo.clear()
        autoVideo = false
        (_mode.value as? SportsPreviewMode.EventVideo)?.let { _mode.value = SportsPreviewMode.EventGameCenter(it.eventId) }
        focusedEventId()?.let(latest)?.let(::startDwell)
    }

    /** Counts profile changes: a match started before the last one is dropped, even if it could not be cancelled. */
    private var profileEpoch = 0

    private fun startDwell(event: SportsEvent) {
        if (!visible || modalOpen || !autoPreviewEligible(event)) return
        val epoch = profileEpoch
        videoJob = scope.launch {
            dwell()
            val channel = pick(event) ?: return@launch
            if (epoch == profileEpoch && !modalOpen && _mode.value == SportsPreviewMode.EventGameCenter(event.id)) {
                autoVideo = true
                _mode.value = SportsPreviewMode.EventVideo(event.id, channel)
            }
        }
    }

    /**
     * BUG-022: Sports left the screen (another section, fullscreen, Multiscreen) or the app went to the background.
     * The Game Center refresh loop and any pending auto-preview stop; the focused event and its cached detail stay,
     * so [onVisible] resumes exactly where the customer was. Before, this activity-scoped loop kept asking the
     * backend every refresh interval for as long as the app ran.
     */
    fun onHidden() {
        visible = false
        detailJob?.cancel()
        detailJob = null
        cancelVideoWork()
    }

    /** Sports is on screen again: the focused event's detail is shown from the session cache and refreshed on
     *  its normal schedule — one loop, never a duplicate. */
    fun onVisible() {
        if (visible) return
        visible = true
        val eventId = focusedEventId() ?: return
        if (detailJob?.isActive != true) loadDetail(eventId)
    }

    private var visible = true

    fun onChannelFocused() {
        focusedEventId()?.let { failedVideo -= it }
        autoVideo = false
        cancelVideoWork()
        detailJob?.cancel()
        detailJob = null
        if (_mode.value != SportsPreviewMode.ChannelVideo) _mode.value = SportsPreviewMode.ChannelVideo
    }

    /**
     * Double OK. Event Video → Game Center; Game Center → Event Video when the event is LIVE and has a
     * verified channel. Otherwise nothing changes (no error for the normal no-channel case).
     */
    fun toggleEventVideo(event: SportsEvent) {
        val current = _mode.value
        if (current is SportsPreviewMode.EventVideo && current.eventId == event.id) {
            cancelVideoWork()
            autoVideo = false
            _mode.value = SportsPreviewMode.EventGameCenter(event.id)
            return
        }
        if (!channelsEnabled || event.status != SportsEventStatus.LIVE || focusedEventId() != event.id) return
        cancelVideoWork()
        val epoch = profileEpoch
        videoJob = scope.launch {
            val channel = pick(event) ?: return@launch
            if (epoch != profileEpoch || focusedEventId() != event.id) return@launch
            failedVideo -= event.id
            autoVideo = false
            _mode.value = SportsPreviewMode.EventVideo(event.id, channel)
        }
    }

    /** Where to Watch → Preview: play [channel] (already re-verified) for [event] and remember the feed. */
    fun selectFeed(event: SportsEvent, channel: ChannelEntity) {
        cancelVideoWork()
        selectedFeed[event.id] = channel.id
        failedVideo -= event.id
        autoVideo = false
        _mode.value = SportsPreviewMode.EventVideo(event.id, channel)
    }

    /** Remember the feed chosen for fullscreen too, so returning shows the same feed. */
    fun rememberFeed(eventId: String, channelId: Long) {
        selectedFeed[eventId] = channelId
    }

    /**
     * The event's video (automatic or explicit) could not be played: back to Game Center, and no
     * automatic dwell retries it until focus leaves the event or the user acts deliberately.
     */
    fun onEventVideoFailed(eventId: String) {
        val current = _mode.value
        if (current !is SportsPreviewMode.EventVideo || current.eventId != eventId) return
        cancelVideoWork()
        failedVideo += eventId
        autoVideo = false
        _mode.value = SportsPreviewMode.EventGameCenter(eventId)
    }

    fun selectedFeedFor(eventId: String): Long? = selectedFeed[eventId]

    private fun autoPreviewEligible(event: SportsEvent): Boolean =
        channelsEnabled && event.status == SportsEventStatus.LIVE && event.id !in failedVideo

    /** The user's feed for this event if it still verifies, else the highest-ranked verified channel. */
    private suspend fun pick(event: SportsEvent): ChannelEntity? {
        val accepted = try {
            channels(event)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        val chosen = selectedFeed[event.id]
        return (accepted.firstOrNull { it.channel.id == chosen } ?: accepted.firstOrNull())?.channel
    }

    /**
     * Game Center for the focused event, progressively: the pane already shows the event itself; a
     * cached response (this session) shows at once; the network is asked only after [DETAIL_SETTLE_MS] of
     * stable focus (a fast D-pad sweep sends nothing), and then again only when the backend's
     * `refreshAfterSeconds` says so — while the event stays focused. Leaving the event cancels the
     * request and the schedule; a late response for another event is never shown. Failures keep
     * whatever is shown (last good detail, or the basic event) and retry only on the normal schedule.
     */
    private fun loadDetail(eventId: String, immediate: Boolean = false) {
        detailJob?.cancel()
        detailFetching = false
        // Game Stats at once: with nothing from this session, a detail the source still holds in memory (the last
        // device summary of this game) is shown now and refreshed right after the settle, as for a first request.
        val cached = detailCache.get(eventId) ?: heldBySource(eventId)?.let { held ->
            detailCache.put(held.copy(refreshAfterMs = 0L), deviceAllowed())
            detailCache.get(eventId)
        }
        _detail.value = cached?.let { stateFor(it.detail) } ?: GameCenterDetailState.Pending(eventId)
        if (!visible) return // BUG-022: no request while Sports is off screen; [onVisible] starts it
        detailJob = scope.launch {
            when (val wait = cached?.let { detailCache.millisUntilRefresh(eventId) }) {
                null -> if (cached == null) detailWait(DETAIL_SETTLE_MS) else if (!immediate) return@launch // final/unavailable: nothing to refresh
                else -> if (!immediate) detailWait(if (wait > 0) wait else DETAIL_SETTLE_MS)
            }
            var lastHintMs = cached?.detail?.refreshAfterMs
            while (focusedEventId() == eventId) {
                detailFetching = true
                val result = try {
                    source.fetch(eventId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    GameCenterFetch.Failed()
                } finally {
                    detailFetching = false
                }
                if (focusedEventId() != eventId) return@launch // focus moved on; obsolete
                val next = when (result) {
                    is GameCenterFetch.Loaded -> {
                        _detail.value = stateFor(detailCache.put(result.detail, deviceAllowed()))
                        lastHintMs = result.detail.refreshAfterMs
                        result.detail.refreshAfterMs ?: return@launch
                    }
                    is GameCenterFetch.Failed -> {
                        // Keep the last good detail (a live game's marked possibly delayed); with nothing to show, the
                        // basic event stays.
                        when (val shown = _detail.value) {
                            is GameCenterDetailState.Ready ->
                                if (shown.detail.phase == GameCenterPhase.LIVE && !shown.detail.stale) {
                                    _detail.value = shown.copy(detail = shown.detail.copy(stale = true))
                                }
                            else -> _detail.value = GameCenterDetailState.Unavailable(eventId)
                        }
                        result.retryAfterMs ?: maxOf(lastHintMs ?: 0L, FAILURE_RETRY_MS)
                    }
                }
                detailWait(next)
            }
        }
    }

    private fun heldBySource(eventId: String): GameCenterDetail? = try {
        source.cached(eventId)?.takeIf {
            it.eventId == eventId && it.availability == GameCenterAvailability.AVAILABLE && (deviceAllowed() || !it.fromDevice)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** Game Details needs its detail now: nothing shown yet, or no Game stats yet while a refresh is still to come. */
    private fun needsDetailNow(eventId: String): Boolean {
        val shown = _detail.value
        if (shown !is GameCenterDetailState.Ready || shown.eventId != eventId) return true
        if (GameCenterPresentation.hasGameStats(shown.detail)) return false
        return detailCache.millisUntilRefresh(eventId)?.let { it > 0 } ?: false
    }

    /**
     * The remote switch withdrew the device feed: every device-derived detail goes at once, shown or cached, and
     * the focused event asks again (the backend's own answer only, from now on).
     */
    fun onDeviceFeedWithdrawn() {
        detailCache.dropDevice()
        val shown = (_detail.value as? GameCenterDetailState.Ready)?.detail ?: return
        if (!shown.fromDevice) return
        _detail.value = GameCenterDetailState.Pending(shown.eventId)
        if (focusedEventId() == shown.eventId) loadDetail(shown.eventId)
    }

    private fun stateFor(detail: GameCenterDetail): GameCenterDetailState = when (detail.availability) {
        GameCenterAvailability.AVAILABLE -> GameCenterDetailState.Ready(detail.eventId, detail)
        GameCenterAvailability.PENDING -> GameCenterDetailState.Pending(detail.eventId)
        GameCenterAvailability.UNAVAILABLE -> GameCenterDetailState.Unavailable(detail.eventId)
    }

    private fun cancelVideoWork() {
        videoJob?.cancel()
        videoJob = null
    }

    companion object {
        /** Stable focus before the first Game Center request for an event. */
        const val DETAIL_SETTLE_MS = 400L

        /** Retry after a transient failure, unless the backend's own hint is longer. */
        const val FAILURE_RETRY_MS = 30_000L
    }

    private fun focusedEventId(): String? = when (val m = _mode.value) {
        is SportsPreviewMode.EventGameCenter -> m.eventId
        is SportsPreviewMode.EventVideo -> m.eventId
        SportsPreviewMode.ChannelVideo -> null
    }
}

/**
 * In-memory Game Center responses for one Sports session (never persisted). An entry is fresh until
 * its backend `refreshAfterSeconds` elapses; entries without a hint (final confirmed, unavailable) stay
 * fresh for the session. Bounded: the oldest entries go first.
 */
internal class GameCenterSessionCache(private val clock: () -> Long, private val maxEntries: Int = 64) {
    data class Entry(val detail: GameCenterDetail, val storedAtMs: Long)

    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > maxEntries
    }

    fun get(eventId: String): Entry? = entries[eventId]

    /**
     * Stores a response and returns what should be shown; the last good detail of the SAME event is never lost to
     * a poorer answer:
     *  - no data now (PENDING / UNAVAILABLE): the held detail stays, on the new schedule (marked possibly delayed
     *    when it describes a live game, whose numbers no longer move);
     *  - an older state than the one held (a lagging snapshot): the held, newer detail stays;
     *  - a newer answer missing what was shown (e.g. final declared before its box score): the newer answer, with
     *    the missing statistics kept from the held one and marked possibly delayed until fresh ones arrive.
     * Device-derived data ([GameCenterDetail.fromDevice]) is never held once [deviceAllowed] is false.
     */
    fun put(detail: GameCenterDetail, deviceAllowed: Boolean = true): GameCenterDetail {
        val held = entries[detail.eventId]?.detail
            ?.takeIf { it.availability == GameCenterAvailability.AVAILABLE && (deviceAllowed || !it.fromDevice) }
        val shown = when {
            held == null -> detail
            detail.availability != GameCenterAvailability.AVAILABLE ->
                held.copy(refreshAfterMs = detail.refreshAfterMs, stale = held.stale || held.phase == GameCenterPhase.LIVE)
            detail.phase != null && held.phase != null && rank(detail.phase) < rank(held.phase) ->
                held.copy(refreshAfterMs = detail.refreshAfterMs)
            else -> withHeldStatistics(detail, held)
        }
        entries[detail.eventId] = Entry(shown, clock())
        return shown
    }

    private fun withHeldStatistics(detail: GameCenterDetail, held: GameCenterDetail): GameCenterDetail {
        val merged = detail.copy(
            teamStats = detail.teamStats.ifEmpty { held.teamStats },
            leaders = detail.leaders.ifEmpty { held.leaders },
            playerGroups = detail.playerGroups.ifEmpty { held.playerGroups },
            scoring = detail.scoring.ifEmpty { held.scoring },
            lineScore = detail.lineScore ?: held.lineScore,
            awayRecord = detail.awayRecord ?: held.awayRecord,
            homeRecord = detail.homeRecord ?: held.homeRecord,
        )
        return if (merged == detail) detail else merged.copy(stale = true, fromDevice = detail.fromDevice || held.fromDevice)
    }

    /** An interrupted game can resume, so it ranks with live play: only a final answer outranks both. */
    private fun rank(p: GameCenterPhase): Int = when (p) {
        GameCenterPhase.UPCOMING -> 0
        GameCenterPhase.LIVE, GameCenterPhase.INTERRUPTED -> 1
        GameCenterPhase.FINAL -> 2
    }

    /** Forgets every device-derived entry (the remote switch withdrew the device feed). */
    fun dropDevice() {
        entries.values.removeAll { it.detail.fromDevice }
    }

    /** Millis until the entry should be refreshed (≤ 0 = due now); null = no refresh needed. */
    fun millisUntilRefresh(eventId: String): Long? {
        val e = entries[eventId] ?: return 0L
        val hint = e.detail.refreshAfterMs ?: return null
        return e.storedAtMs + hint - clock()
    }
}
