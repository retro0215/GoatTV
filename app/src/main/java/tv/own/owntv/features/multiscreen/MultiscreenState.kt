package tv.own.owntv.features.multiscreen

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.playStreamUrl
import tv.own.owntv.core.epg.displayLogoUrl
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.network.StreamHeaders
import tv.own.owntv.player.LiveStreamQuirks
import tv.own.owntv.player.PlaybackFailure
import tv.own.owntv.player.PlayerErrors
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * Builds a tile's player (not yet loaded). [userAgent] is read for every request, so a recovery can switch the
 * tile's identity without a new player, surface or decoder.
 */
internal typealias MultiscreenPlayerFactory = (
    channel: ChannelEntity,
    source: SourceEntity,
    surroundMode: tv.own.owntv.player.SurroundMode,
    hwDecoding: Boolean,
    userAgent: () -> String,
) -> ExoPlayer

/** The tile's media item: HLS forced when the provider is known to answer `.ts` with a playlist. */
internal typealias MultiscreenMediaItemFactory = (url: String, asHls: Boolean) -> MediaItem

internal val defaultMultiscreenMediaItem: MultiscreenMediaItemFactory = { url, asHls ->
    MediaItem.Builder().setUri(url).apply { if (asHls) setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8) }.build()
}

/**
 * The tiles' players and everything that must outlive a recomposition: parking (decoder budget), audio, and per
 * tile recovery.
 *
 * Tile sessions (BUG-020 / 021 / 028): a player is built only with its playlist known (the User-Agent, HLS
 * preference and stream address all come from it); its listener lives as long as the player, not the tile's
 * composition, so an error while the tile is off screen is still handled; every delayed reload is checked against
 * the session it was planned for, so a callback from a removed, replaced or released tile can never touch another.
 *
 * Audio (AUDIO-013): no tile asks Android for audio focus itself any more; the audible tile is handed to the app's
 * PlaybackSession like every other engine. Silence is the audio track type switched off, not volume alone, so a
 * passthrough (bitstreamed) tile is silent too. Only a tile whose audibility changed is touched.
 *
 * Health (Phase 10O Stage 6B, MULTISCREEN-4TILE-FREEZE-001): one poll every [TileHealthMonitor.POLL_MS] samples the
 * tiles that are on screen (started, not parked, not failed, still allowed, no reload pending) and hands each
 * [TileHealthMonitor] verdict to the tile's own [MultiscreenTileRecovery]. Every action touches only that tile's
 * player. At most one tile is recovered by a health verdict at a time ([HEALTH_COOLDOWN_MS] between any two, and a
 * second tile waits until the first plays again or [RECOVERY_WINDOW_MS] passed), so several frozen tiles never restart
 * their decoders together on a box whose decoders are the scarce thing. A restart keeps the tile's player, surface,
 * audibility, mute and audio-track choice (the player's track parameters are not touched by a reload).
 * Start ([startGate]): a new tile's decoder starts only after the grid has been laid out with it, one tile at a time,
 * so the existing tiles are not resized in the same frame a new decoder is allocated.
 * Quality ([TileQuality]): lowered only for a tile that showed pressure (or on the system's critical memory warning),
 * only when its stream offers a smaller version, never in fullscreen, and given back after healthy playback.
 */
@UnstableApi
@Stable
class MultiscreenState internal constructor(
    private val newPlayer: MultiscreenPlayerFactory,
    private val scope: CoroutineScope,
    private val mediaItemFor: MultiscreenMediaItemFactory = defaultMultiscreenMediaItem,
    /** Whether the tile is still one the profile may watch (its rules can change while a reload waits). */
    private val isShown: (Long) -> Boolean = { true },
    /** Monotonic clock for the recovery budget's healthy minute. */
    private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    /**
     * 6B-2: awaited before a new tile's decoder starts (the screen passes "the grid has been laid out with it"). Null
     * starts a tile at once, as before.
     */
    private val startGate: (suspend () -> Unit)? = null,
    /** 6B-1: how often the tiles' health is sampled; 0 turns the health checks off. */
    private val healthPollMs: Long = TileHealthMonitor.POLL_MS,
) {
    /** What a tile is doing besides playing, for its on-screen indicator. */
    enum class TileStatus { BUFFERING, RECONNECTING }

    private inner class TileSession(val channel: ChannelEntity, source: SourceEntity) {
        private val headers = StreamHeaders.decode(channel.httpHeaders)
        private val configuredUa = StreamHeaders.userAgentOf(headers) ?: source.userAgent?.takeIf { it.isNotBlank() }
        private val url = channel.playStreamUrl(source)
        val recovery = MultiscreenTileRecovery(
            originalUrl = url,
            customUserAgent = configuredUa != null,
            startOnFallbackUserAgent = LiveStreamQuirks.blocksDefaultUserAgent(url),
            startAsHls = LiveStreamQuirks.isKnownHlsHost(url) && !LiveStreamQuirks.isExplicitHlsUrl(url),
            now = now,
        )

        @Volatile var userAgent: String = userAgentFor(recovery.fallbackUserAgent)
        val player: ExoPlayer = newPlayer(channel, source, surroundMode, hwDecoding) { userAgent }
        val failure = MutableStateFlow<MultiscreenTileRecovery.Failure?>(null)
        /** BUG-020: the same failure in the HUD's terms (the engine's error flow was a constant null). */
        val hudError = MutableStateFlow<PlaybackFailure?>(null)
        var pending: Job? = null
        var released = false
        /** 6B-2: the decoder has been started (a tile waits for its [startGate] first). */
        var started = false
        /** 6B-1: the tile's health, and the frames its video renderer handed to the screen. */
        val monitor = TileHealthMonitor()
        /** P2-E: the share of frames it drops (Performance Mode's "sustained drops"). */
        val drops = TileDropWindow()
        val frames = java.util.concurrent.atomic.AtomicLong()
        private val frameListener = androidx.media3.exoplayer.video.VideoFrameMetadataListener { _, _, _, _ -> frames.incrementAndGet() }
        var polls = 0
        var deferLogged = false
        /** 6B-2: quality lowered by the tile's own pressure (0..[TileQuality.MAX_PRESSURE_LEVEL]) or by memory. */
        var pressureLevel = 0
        var memoryCapped = false
        var appliedCapHeight: Int? = null
        var healthySinceMs: Long? = null
        /** Null until first applied, so the first [applyAudioFocus] always sets the tile's state. */
        var audible: Boolean? = null
        val engine: MultiscreenExoEngine by lazy {
            MultiscreenExoEngine(player, channel, hudError, onRetry = { retry(channel.id) }, onToggleMute = { toggleMute(channel.id) })
        }

        fun userAgentFor(fallback: Boolean): String =
            configuredUa ?: if (fallback) HttpClient.FALLBACK_USER_AGENT else HttpClient.DEFAULT_USER_AGENT

        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (released) return
                val exhausted = MultiscreenTileRecovery.isDecoderExhausted(error.errorCode, MultiscreenTileRecovery.causeTextsOf(error))
                val step = recovery.onError(error.errorCode, PlayerErrors.httpStatusOf(error), decoderExhausted = exhausted)
                SafeLog.w("MultiscreenDiag", "TILE_ERROR channelId=${channel.id} errorCode=${error.errorCode} next=${step.javaClass.simpleName}")
                execute(this@TileSession, step)
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (released) return
                if (state == Player.STATE_BUFFERING && tileStatus[channel.id] != TileStatus.RECONNECTING) tileStatus[channel.id] = TileStatus.BUFFERING
                if (state != Player.STATE_READY) return
                tileStatus.remove(channel.id)
                recovery.onPlaying()
                failure.value = null
                hudError.value = null
                failures.remove(channel.id)
                // A lesson worth sharing with Live TV, recorded only once it has worked.
                if (recovery.fallbackUserAgent && configuredUa == null) LiveStreamQuirks.rememberBlocksDefaultUserAgent(url)
            }
        }

        init {
            player.addListener(listener)
            // Best effort: without the frame hook the position and buffering checks still work.
            runCatching { player.setVideoFrameMetadataListener(frameListener) }
            if (startGate == null) start()
        }

        fun start() {
            started = true
            load(recovery.url, recovery.asHls)
        }

        /** [restart]: stop first, which releases the tile's decoder, so the stream comes back on a new one. */
        fun load(url: String, asHls: Boolean, restart: Boolean = false) {
            if (restart) player.stop()
            player.setMediaItem(mediaItemFor(url, asHls))
            player.prepare()
            monitor.reset(now())
        }

        fun release() {
            released = true
            pending?.cancel()
            pending = null
            player.removeListener(listener)
            runCatching { player.clearVideoFrameMetadataListener(frameListener) }
            player.release()
        }
    }

    // The settings in force when a player is built (a change rebuilds nothing: the same as before).
    private var surroundMode: tv.own.owntv.player.SurroundMode = tv.own.owntv.player.SurroundMode.AUTO
    private var hwDecoding: Boolean = true

    private val sessions = mutableMapOf<Long, TileSession>()

    val players = mutableStateMapOf<Long, ExoPlayer>()

    /** Failed tiles (after their automatic recovery ran out), for the tile overlay and OK = Retry. */
    private val failures = mutableStateMapOf<Long, MultiscreenTileRecovery.Failure>()

    /** Tiles the customer muted from the HUD: silent even when they have the audio focus. */
    private val muted = mutableStateMapOf<Long, Boolean>()
    private var lastFocusedId: Long? = null

    /**
     * WP-C: the tile that is audible now: the focused tile, or, while the focused tile has failed, the first playing
     * tile ([MultiscreenAudio.audibleTile]). The screen gives this tile to PlaybackSession and marks it as audible.
     */
    val audibleId = androidx.compose.runtime.mutableStateOf<Long?>(null)

    /** Tiles stopped while another tile is fullscreen: no decoder, no connection, player kept for the grid. */
    private val parked = mutableSetOf<Long>()

    /** 6B-1: buffering or reconnecting tiles, for their spinner and "Reconnecting" chip. */
    private val tileStatus = mutableStateMapOf<Long, TileStatus>()
    private var healthJob: Job? = null
    private var lastHealthActionAtMs: Long? = null
    private var recoveringId: Long? = null

    /**
     * When [recoveringId]'s turn began. Only a new tile taking the turn moves it: the recovering tile's own later steps
     * (restart, then reloads) must not keep the other tiles waiting forever.
     */
    private var recoveryTurnStartedAtMs = 0L
    private val startMutex = Mutex()

    // 6B-2: the layout as the screen last reported it.
    private var fullscreenId: Long? = null
    private var tileHeightsPx: Map<Long, Int> = emptyMap()
    private var lastCriticalMemoryAtMs: Long? = null

    /**
     * The tile's player, built once. BUG-028: only with its playlist known: the caller shows the tile without a
     * player until then, so a tile can no longer be built with the wrong address or User-Agent for its whole life.
     */
    fun getOrCreatePlayer(
        channel: ChannelEntity,
        source: SourceEntity,
        surroundMode: tv.own.owntv.player.SurroundMode,
        hwDecoding: Boolean,
    ): ExoPlayer {
        sessions[channel.id]?.let { return it.player }
        this.surroundMode = surroundMode
        this.hwDecoding = hwDecoding
        val session = TileSession(channel, source)
        sessions[channel.id] = session
        players[channel.id] = session.player
        if (startGate != null) scheduleStart(session)
        ensureHealthLoop()
        return session.player
    }

    /** 6B-2: one tile at a time, each after the grid has been laid out with it. */
    private fun scheduleStart(s: TileSession) {
        scope.launch {
            startMutex.withLock {
                startGate?.invoke()
                if (s.started || s.released || sessions[s.channel.id] !== s || s.channel.id in parked) return@withLock
                s.start()
                SafeLog.d("MultiscreenDiag", "TILE_START channelId=${s.channel.id}")
                delay(START_STAGGER_MS)
            }
        }
    }

    fun failureOf(channelId: Long): MultiscreenTileRecovery.Failure? = failures[channelId]

    /** 6B-1: what the tile is doing besides playing (null: playing, failed or not started). */
    fun statusOf(channelId: Long): TileStatus? = tileStatus[channelId]

    /** OK on a failed tile, or the HUD's Retry: the recovery ladder again, at once. */
    fun retry(channelId: Long) {
        val s = sessions[channelId] ?: return
        execute(s, s.recovery.manualRetry())
    }

    fun isMuted(channelId: Long): Boolean = muted[channelId] == true

    fun toggleMute(channelId: Long) {
        if (muted.remove(channelId) == null) muted[channelId] = true
        applyAudioFocus(lastFocusedId)
    }

    /** The HUD and PlaybackSession's view of a tile (one per player, kept with it). */
    fun engineFor(channelId: Long): MultiscreenExoEngine? = sessions[channelId]?.engine

    private fun execute(s: TileSession, step: MultiscreenTileRecovery.Step) {
        s.pending?.cancel()
        when (step) {
            is MultiscreenTileRecovery.Step.Fail -> {
                s.failure.value = step.failure
                s.hudError.value = hudFailure(step.failure)
                failures[s.channel.id] = step.failure
                tileStatus.remove(s.channel.id)
                if (recoveringId == s.channel.id) recoveringId = null
                applyAudioFocus(lastFocusedId) // WP-C: a failed audible tile hands the sound to a playing one
            }
            is MultiscreenTileRecovery.Step.Reload -> {
                s.failure.value = null
                s.hudError.value = null
                val wasFailed = failures.remove(s.channel.id) != null
                if (wasFailed) applyAudioFocus(lastFocusedId) // WP-C: the sound returns to the focused tile on Retry
                tileStatus[s.channel.id] = TileStatus.RECONNECTING
                s.pending = scope.launch {
                    if (step.delayMs > 0) delay(step.delayMs)
                    // A stale plan never touches another tile: the tile must still be this session, and not parked
                    // (a parked tile is prepared when it comes back).
                    if (s.released || sessions[s.channel.id] !== s || s.channel.id in parked || !isShown(s.channel.id)) return@launch
                    s.userAgent = s.userAgentFor(step.fallbackUserAgent)
                    s.load(step.url, step.asHls, step.restart)
                }
            }
        }
    }

    private fun hudFailure(f: MultiscreenTileRecovery.Failure): PlaybackFailure = when (f) {
        MultiscreenTileRecovery.Failure.DECODER, MultiscreenTileRecovery.Failure.CAPACITY -> PlaybackFailure.DecoderBusy
        MultiscreenTileRecovery.Failure.NETWORK -> PlaybackFailure.LostConnection
        MultiscreenTileRecovery.Failure.CONNECTION_LIMIT, MultiscreenTileRecovery.Failure.CHANNEL -> PlaybackFailure.Channel
    }

    fun isParked(channelId: Long): Boolean = channelId in parked

    /**
     * Only the tiles in [activeIds] keep a decoder (see [MultiscreenDecoders]). The others are stopped,
     * which releases their MediaCodec and stream; once active again they are prepared from the live edge.
     *
     * Hidden tiles used to keep running: when the grid made way for a fullscreen tile, Media3 moved each
     * hidden decoder onto a placeholder surface and kept decoding, then moved it onto a new SurfaceView on
     * the way back. Every round trip re-allocated four hardware decoders' output buffers, and on the onn
     * the second trip exhausted the Amlogic codec memory (codec_mm "No mem") and failed every tile.
     */
    fun setActive(activeIds: Set<Long>) {
        sessions.forEach { (id, s) ->
            val active = id in activeIds
            if (!active && parked.add(id)) {
                s.pending?.cancel() // no reload may start a parked tile's decoder
                s.player.stop()
                tileStatus.remove(id)
                if (recoveringId == id) recoveringId = null
                SafeLog.d("MultiscreenDiag", "TILE_PARKED channelId=$id")
            } else if (active && parked.remove(id)) {
                // A tile parked before its decoder ever started starts now; the others resume their stream.
                if (!s.started) s.start() else {
                    s.player.prepare()
                    s.monitor.reset(now())
                }
                SafeLog.d("MultiscreenDiag", "TILE_RESUMED channelId=$id")
            }
        }
    }

    /**
     * AUDIO-013: exactly one tile is audible: [focusedId], unless the customer muted it. The others have the audio
     * track type switched off (a passthrough stream is silenced too, which volume alone could not do) and volume
     * 0. No tile handles Android audio focus; the screen gives the audible tile to PlaybackSession. A tile whose
     * audibility did not change is left alone, so moving the focus no longer deselects and reselects every tile's
     * audio.
     */
    fun applyAudioFocus(focusedId: Long?) {
        lastFocusedId = focusedId
        val target = MultiscreenAudio.audibleTile(
            focusedId = focusedId,
            order = sessions.keys.toList(),
            failed = failures.keys,
            parked = parked,
            muted = muted.filterValues { it }.keys,
            started = sessions.filterValues { it.started && !it.released }.keys,
        )
        audibleId.value = target
        sessions.forEach { (id, s) ->
            val audible = id == target && muted[id] != true
            if (s.audible == audible) return@forEach
            s.audible = audible
            s.player.trackSelectionParameters = s.player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !audible)
                .build()
            s.player.volume = if (audible) s.engine.volume.value / 100f else 0f
            SafeLog.d("Multiscreen", "MULTISCREEN_AUDIO channelId=$id audible=$audible")
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Phase 10O Stage 6B-1: health

    private fun ensureHealthLoop() {
        if (healthPollMs <= 0 || healthJob?.isActive == true) return
        healthJob = scope.launch {
            while (isActive) {
                delay(healthPollMs)
                pollHealth()
            }
        }
    }

    private fun eligible(id: Long, s: TileSession): Boolean =
        s.started && !s.released && id !in parked && id !in failures && s.pending?.isActive != true && isShown(id)

    private fun sampleOf(s: TileSession, at: Long): TileHealthMonitor.Sample {
        val p = s.player
        val phase = when (p.playbackState) {
            Player.STATE_READY -> TileHealthMonitor.Phase.READY
            Player.STATE_BUFFERING -> TileHealthMonitor.Phase.BUFFERING
            Player.STATE_ENDED -> TileHealthMonitor.Phase.ENDED
            else -> TileHealthMonitor.Phase.IDLE
        }
        val counters = runCatching { p.videoDecoderCounters?.also { it.ensureUpdated() } }.getOrNull()
        return TileHealthMonitor.Sample(
            atMs = at,
            phase = phase,
            playWhenReady = p.playWhenReady,
            positionMs = p.currentPosition,
            hasVideo = p.videoFormat != null,
            renderedFrames = s.frames.get(),
            droppedFrames = counters?.let { it.droppedBufferCount.toLong() + it.skippedOutputBufferCount } ?: 0L,
            queuedInput = counters?.queuedInputBufferCount?.toLong() ?: 0L,
        )
    }

    /** One look at every playing tile (the audible one first). Internal for tests. */
    internal fun pollHealth() {
        val at = now()
        relieveMemoryCaps(at)
        val tiles = sessions.entries.filter { (id, s) -> eligible(id, s) }.sortedByDescending { it.value.audible == true }
        for ((id, s) in tiles) {
            val sample = sampleOf(s, at)
            val result = s.monitor.sample(sample)
            notePerformance(id, s, sample, at)
            s.recovery.noteHealth(at, result.healthy)
            if (result.healthy) {
                if (recoveringId == id) recoveringId = null
                relieveQuality(s, at)
            } else {
                s.healthySinceMs = null
            }
            if (++s.polls % HEALTH_LOG_EVERY == 0) {
                val bufferedMs = s.player.totalBufferedDuration
                val cap = s.appliedCapHeight ?: 0
                SafeLog.d("MultiscreenDiag", "TILE_HEALTH channelId=$id phase=${sample.phase} pos=${sample.positionMs} frames=${sample.renderedFrames} dropped=${sample.droppedFrames} queued=${sample.queuedInput} bufferedMs=$bufferedMs cap=$cap")
            }
            val verdict = result.verdict
            if (verdict == null) {
                s.deferLogged = false
                continue
            }
            // An overloaded picture first gets a lower quality, when the stream offers one; that needs no restart.
            if (verdict == TileHealthMonitor.Verdict.OVERLOADED && lowerQuality(s, at, verdict)) {
                s.monitor.reset(at)
                continue
            }
            if (!mayAct(id, at)) {
                if (!s.deferLogged) SafeLog.i("MultiscreenDiag", "TILE_DEFERRED channelId=$id verdict=$verdict recovering=$recoveringId")
                s.deferLogged = true
                continue
            }
            s.deferLogged = false
            if (verdict.isPicture && verdict != TileHealthMonitor.Verdict.OVERLOADED) {
                lowerQuality(s, at, verdict)
            }
            val step = s.recovery.onHealth(verdict)
            // Never the step itself: a reload carries the stream address, which may hold the account's login.
            val reload = step as? MultiscreenTileRecovery.Step.Reload
            val delayMs = reload?.delayMs ?: -1L
            SafeLog.w("MultiscreenDiag", "TILE_VERDICT channelId=$id verdict=$verdict next=${step.javaClass.simpleName} delayMs=$delayMs")
            // The cool-down runs from when the decoder work really happens: a reload that waits must not land
            // next to another tile's restart.
            lastHealthActionAtMs = at + delayMs.coerceAtLeast(0L)
            if (recoveringId != id) recoveryTurnStartedAtMs = at
            recoveringId = id
            s.monitor.reset(at)
            execute(s, step)
        }
    }

    /** At most one tile is recovered by a health verdict at a time (see the class comment). */
    private fun mayAct(id: Long, at: Long): Boolean {
        val last = lastHealthActionAtMs ?: return true
        if (at - last < HEALTH_COOLDOWN_MS) return false
        val busy = recoveringId ?: return true
        if (busy == id) return true
        val other = sessions[busy]
        if (other == null || other.released || busy in failures || busy in parked) return true
        // The turn is over after its window, however often the recovering tile has acted since.
        return at - recoveryTurnStartedAtMs >= RECOVERY_WINDOW_MS
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Phase 10O Stage 6B-2: layout and quality

    /**
     * The screen's layout: [fullscreen] (null in the grid) and each tile's height on screen in pixels. A change gives
     * every tile a grace period (a resize can drop frames for a moment) and re-applies the quality caps (none in
     * fullscreen).
     */
    fun onLayout(fullscreen: Long?, heightsPx: Map<Long, Int>) {
        if (fullscreen == fullscreenId && heightsPx == tileHeightsPx) return
        fullscreenId = fullscreen
        tileHeightsPx = heightsPx
        val until = now() + LAYOUT_GRACE_MS
        dropGraceUntilMs = until
        sessions.values.forEach { s ->
            s.monitor.extendGrace(until)
            s.drops.clear()
            applyQuality(s)
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // P2-E: Performance Mode inputs (the decisions are in MultiscreenPerformance.kt)

    private var dropGraceUntilMs = 0L

    /** Feeds a playing tile's frame counters to its drop window and remembers the height its picture really has. */
    private fun notePerformance(id: Long, s: TileSession, sample: TileHealthMonitor.Sample, at: Long) {
        val playing = sample.phase == TileHealthMonitor.Phase.READY && sample.playWhenReady && sample.hasVideo
        if (!playing || at < dropGraceUntilMs) {
            s.drops.clear()
            return
        }
        val height = runCatching { s.player.videoFormat?.height ?: 0 }.getOrDefault(0)
        if (height > 0 && sample.renderedFrames > 0) measuredHeights[id] = height
        val was = s.drops.dropping
        val now = s.drops.add(at, sample.renderedFrames, sample.droppedFrames)
        if (now != was) SafeLog.i("MultiscreenDiag", "TILE_DROPS channelId=$id dropping=$now ratio=${s.drops.lastRatio} height=$height")
    }

    /** Tiles on screen that drop too many frames now. */
    fun droppingIds(): Set<Long> = sessions.filterValues { it.drops.dropping && !it.released }.keys.toSet()

    /** The height [channelId] was last seen playing at on this device (in this app run), or null if never measured. */
    fun measuredHeight(channelId: Long): Int? = measuredHeights[channelId]

    private fun videoHeights(p: ExoPlayer): List<Int> = runCatching {
        p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
            .flatMap { g -> (0 until g.length).map { g.getTrackFormat(it).height } }
    }.getOrDefault(emptyList())

    /** One more level of the tile's own pressure cap, when that really lowers what it plays. */
    private fun lowerQuality(s: TileSession, at: Long, why: TileHealthMonitor.Verdict): Boolean {
        val id = s.channel.id
        if (id == fullscreenId || s.pressureLevel >= TileQuality.MAX_PRESSURE_LEVEL) return false
        val next = s.pressureLevel + 1
        val cap = TileQuality.maxHeight(TileQuality.effectiveLevel(next, s.memoryCapped, fullscreen = false), tileHeightsPx[id] ?: 0) ?: return false
        if (!TileQuality.wouldLower(cap, videoHeights(s.player), s.player.videoFormat?.height ?: 0)) return false
        s.pressureLevel = next
        s.healthySinceMs = at
        SafeLog.i("MultiscreenDiag", "TILE_QUALITY channelId=$id level=$next cap=${cap}p reason=$why")
        applyQuality(s)
        return true
    }

    /** After [TileQuality.QUALITY_RELIEF_MS] of healthy playback a tile gets one level back. */
    private fun relieveQuality(s: TileSession, at: Long) {
        val since = s.healthySinceMs ?: at.also { s.healthySinceMs = it }
        if (s.pressureLevel > 0 && at - since >= TileQuality.QUALITY_RELIEF_MS) {
            s.pressureLevel--
            s.healthySinceMs = at
            SafeLog.i("MultiscreenDiag", "TILE_QUALITY channelId=${s.channel.id} level=${s.pressureLevel} reason=relief")
            applyQuality(s)
        }
    }

    private fun applyQuality(s: TileSession) {
        if (s.released) return
        val id = s.channel.id
        val level = TileQuality.effectiveLevel(s.pressureLevel, s.memoryCapped, fullscreen = id == fullscreenId)
        val cap = TileQuality.maxHeight(level, tileHeightsPx[id] ?: 0)
        if (cap == s.appliedCapHeight) return
        s.appliedCapHeight = cap
        s.player.trackSelectionParameters = s.player.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(Int.MAX_VALUE, cap ?: Int.MAX_VALUE)
            .build()
    }

    /**
     * The system's memory warning (Application.onTrimMemory). On a critical one, the tiles that are neither audible
     * nor fullscreen step down one level where their stream offers a smaller version. Nothing is paused, and the cap
     * is lifted once no warning came for [TileQuality.MEMORY_RELIEF_MS].
     */
    fun onMemoryPressure(level: Int) {
        @Suppress("DEPRECATION")
        // Only the running-critical warning: the higher levels mean the app was hidden (Home), not memory trouble while
        // the grid plays, and the hidden grid's tiles are parked anyway.
        if (level != android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) return
        val at = now()
        lastCriticalMemoryAtMs = at
        var capped = 0
        sessions.values.forEach { s ->
            val id = s.channel.id
            if (s.released || !s.started || s.memoryCapped || s.audible == true || id == fullscreenId || id in parked) return@forEach
            val cap = TileQuality.maxHeight(TileQuality.effectiveLevel(s.pressureLevel, true, fullscreen = false), tileHeightsPx[id] ?: 0) ?: return@forEach
            if (!TileQuality.wouldLower(cap, videoHeights(s.player), s.player.videoFormat?.height ?: 0)) return@forEach
            s.memoryCapped = true
            applyQuality(s)
            capped++
        }
        SafeLog.w("MultiscreenDiag", "TILE_MEMORY level=$level capped=$capped")
    }

    private fun relieveMemoryCaps(at: Long) {
        val last = lastCriticalMemoryAtMs ?: return
        if (at - last < TileQuality.MEMORY_RELIEF_MS) return
        lastCriticalMemoryAtMs = null
        sessions.values.filter { it.memoryCapped }.forEach { s ->
            s.memoryCapped = false
            applyQuality(s)
        }
        android.util.Log.i("MultiscreenDiag", "TILE_MEMORY relieved")
    }

    /** Test view of a tile's applied quality cap (null = none). */
    internal fun capOf(channelId: Long): Int? = sessions[channelId]?.appliedCapHeight

    fun releaseUnused(currentIds: Set<Long>) {
        sessions.keys.filter { it !in currentIds }.forEach(::release)
    }

    /** Free one tile's player now (Replace), rather than after the grid recomposes without it. */
    fun release(channelId: Long) {
        sessions.remove(channelId)?.release()
        players.remove(channelId)
        failures.remove(channelId)
        muted.remove(channelId)
        parked.remove(channelId)
        tileStatus.remove(channelId)
        if (recoveringId == channelId) recoveringId = null
        if (sessions.isEmpty()) {
            healthJob?.cancel()
            healthJob = null
        }
    }

    fun releaseAll() {
        sessions.keys.toList().forEach(::release)
    }

    companion object {
        /**
         * P2-E: heights measured from the decoder, by channel id, for the whole app run (a channel measured once, then
         * replaced, is still known). Only measured values: a channel's name never fills this.
         */
        internal val measuredHeights = java.util.concurrent.ConcurrentHashMap<Long, Int>()

        /** Between two health-driven recoveries, of any tiles. */
        const val HEALTH_COOLDOWN_MS = 5_000L

        /** How long a second tile waits for the first one's recovery to play again. */
        const val RECOVERY_WINDOW_MS = 15_000L

        /** After a layout change no verdict (the resize and a new decoder can stall every tile for a moment). */
        const val LAYOUT_GRACE_MS = 8_000L

        /** Between two tiles' decoder starts. */
        const val START_STAGGER_MS = 300L

        /** A TILE_HEALTH line every this many polls (about every 10 s). */
        const val HEALTH_LOG_EVERY = 4
    }
}

/**
 * 6B-2: hands the Application's memory warnings to the open Multiscreen (at most one, on the main thread).
 */
internal object MultiscreenMemoryPressure {
    @Volatile private var listener: ((Int) -> Unit)? = null

    fun register(l: (Int) -> Unit) { listener = l }

    fun unregister(l: (Int) -> Unit) { if (listener === l) listener = null }

    fun onTrimMemory(level: Int) { listener?.invoke(level) }
}

/** The HUD's and PlaybackSession's view of one tile's player. Multiscreen is ExoPlayer only. */
@UnstableApi
class MultiscreenExoEngine internal constructor(
    private val player: ExoPlayer,
    channel: ChannelEntity,
    hudError: StateFlow<PlaybackFailure?>,
    private val onRetry: () -> Unit,
    private val onToggleMute: () -> Unit,
) : tv.own.owntv.player.PlaybackEngine {
    private val _isPlaying = MutableStateFlow(player.isPlaying)
    override val isPlaying = _isPlaying.asStateFlow()
    private val _buffering = MutableStateFlow(false)
    override val buffering = _buffering.asStateFlow()
    private val _currentMeta = MutableStateFlow(tv.own.owntv.player.MediaMeta(title = channel.name, logoUrl = channel.displayLogoUrl))
    override val currentMeta = _currentMeta.asStateFlow()
    override val isLiveContent = true
    override val engineChip = MutableStateFlow<String?>(null).asStateFlow()
    private val _volume = MutableStateFlow(100)
    override val volume = _volume.asStateFlow()
    override val zoomMode = MutableStateFlow(tv.own.owntv.player.ZoomMode.FIT).asStateFlow()

    /** BUG-020: the tile's failure reaches the HUD (it was a constant null). */
    override val error = hudError
    override val errorInfo = MutableStateFlow<tv.own.owntv.player.ErrorInfo?>(null).asStateFlow()
    override val videoRes = MutableStateFlow<String?>(null).asStateFlow()
    override val streamChips = MutableStateFlow(emptyList<String>()).asStateFlow()
    override val audioCount = MutableStateFlow(0).asStateFlow()
    override val subCount = MutableStateFlow(0).asStateFlow()
    override val audioOnly = MutableStateFlow(false).asStateFlow()
    override val position = MutableStateFlow(0L).asStateFlow()
    override val duration = MutableStateFlow(0L).asStateFlow()
    override val speed = MutableStateFlow(1.0).asStateFlow()
    override val nav = MutableStateFlow(tv.own.owntv.player.NavState(false, false)).asStateFlow()
    override val nextUpTitle = MutableStateFlow<String?>(null).asStateFlow()
    override val audioDelayMs = MutableStateFlow(0).asStateFlow()
    override val subDelayMs = MutableStateFlow(0).asStateFlow()
    override val seekStepMs = MutableStateFlow(10000L).asStateFlow()

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) { _isPlaying.value = isPlaying }
        override fun onPlaybackStateChanged(state: Int) { _buffering.value = state == Player.STATE_BUFFERING }
    }

    init {
        player.addListener(listener)
    }

    override fun togglePlayPause() { if (player.playWhenReady) player.pause() else player.play() }
    override fun retry() = onRetry()
    override fun setZoomMode(mode: tv.own.owntv.player.ZoomMode) {}
    /** PlaybackSession's ducking. Applied to the player only while this tile is the audible one. */
    override fun adjustVolume(delta: Int) {
        _volume.value = (_volume.value + delta).coerceIn(0, 100)
        if (player.volume > 0f) player.volume = _volume.value / 100f
    }
    override fun setZoomModeByUser(mode: tv.own.owntv.player.ZoomMode) {}
    override fun adjustVolumeByUser(delta: Int) {}
    /** AUDIO-013: mute switches the tile's audio track off (silences passthrough too), not just the volume. */
    override fun toggleMute() = onToggleMute()
    override fun selectAudio(id: Int) {}
    override fun selectSubtitle(id: Int) {}
    override fun disableSubtitles() {}
    override fun addExternalSubtitle(path: String, title: String, lang: String?) {}
    override fun audioTracks() = emptyList<tv.own.owntv.player.TrackOption>()
    override fun textTracks() = emptyList<tv.own.owntv.player.TrackOption>()
    override suspend fun streamInfo() = emptyList<tv.own.owntv.player.StreamInfoRow>()
    override fun setBitrateTrackingEnabled(enabled: Boolean) {}
    override fun refreshStreamChips() {}
    override fun setSpeed(speed: Double) {}
    override fun adjustAudioDelay(deltaMs: Int) {}
    override fun adjustSubtitleDelay(deltaMs: Int) {}
    override fun resetSubtitleDelay() {}
    override fun previous() {}
    override fun next() {}
    override fun seekBy(deltaMs: Long) {}
    override fun cancelAutoNext() {}
    override fun enterAudioOnly() {}
    override fun exitAudioOnly() {}
}
