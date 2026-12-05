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
import kotlinx.coroutines.launch
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.playStreamUrl
import tv.own.owntv.core.epg.displayLogoUrl
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.network.StreamHeaders
import tv.own.owntv.player.LiveStreamQuirks
import tv.own.owntv.player.PlaybackFailure
import tv.own.owntv.player.PlayerErrors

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
) {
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
                val step = recovery.onError(error.errorCode, PlayerErrors.httpStatusOf(error))
                android.util.Log.w("MultiscreenDiag", "TILE_ERROR channelId=${channel.id} errorCode=${error.errorCode} next=${step.javaClass.simpleName}")
                execute(this@TileSession, step)
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (released || state != Player.STATE_READY) return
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
            load(recovery.url, recovery.asHls)
        }

        fun load(url: String, asHls: Boolean) {
            player.setMediaItem(mediaItemFor(url, asHls))
            player.prepare()
        }

        fun release() {
            released = true
            pending?.cancel()
            pending = null
            player.removeListener(listener)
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

    /** Tiles stopped while another tile is fullscreen: no decoder, no connection, player kept for the grid. */
    private val parked = mutableSetOf<Long>()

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
        return session.player
    }

    fun failureOf(channelId: Long): MultiscreenTileRecovery.Failure? = failures[channelId]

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
            }
            is MultiscreenTileRecovery.Step.Reload -> {
                s.failure.value = null
                s.hudError.value = null
                failures.remove(s.channel.id)
                s.pending = scope.launch {
                    if (step.delayMs > 0) delay(step.delayMs)
                    // A stale plan never touches another tile: the tile must still be this session, and not parked
                    // (a parked tile is prepared when it comes back).
                    if (s.released || sessions[s.channel.id] !== s || s.channel.id in parked || !isShown(s.channel.id)) return@launch
                    s.userAgent = s.userAgentFor(step.fallbackUserAgent)
                    s.load(step.url, step.asHls)
                }
            }
        }
    }

    private fun hudFailure(f: MultiscreenTileRecovery.Failure): PlaybackFailure = when (f) {
        MultiscreenTileRecovery.Failure.DECODER -> PlaybackFailure.DecoderBusy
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
                android.util.Log.d("MultiscreenDiag", "TILE_PARKED channelId=$id")
            } else if (active && parked.remove(id)) {
                s.player.prepare()
                android.util.Log.d("MultiscreenDiag", "TILE_RESUMED channelId=$id")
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
        sessions.forEach { (id, s) ->
            val audible = id == focusedId && muted[id] != true
            if (s.audible == audible) return@forEach
            s.audible = audible
            s.player.trackSelectionParameters = s.player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !audible)
                .build()
            s.player.volume = if (audible) s.engine.volume.value / 100f else 0f
            android.util.Log.d("Multiscreen", "MULTISCREEN_AUDIO channelId=$id audible=$audible")
        }
    }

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
    }

    fun releaseAll() {
        sessions.keys.toList().forEach(::release)
    }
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
