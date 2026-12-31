package tv.own.owntv.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import tv.own.owntv.BuildConfig
import tv.own.owntv.core.network.HttpClient
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * ExoPlayer engine for the Home screen hero preview.
 *
 * It is intentionally small: VOD start-position support, no HUD integration, and a single surface.
 * The Home screen keeps it alive while the hero is focused so the preview starts quickly and can be
 * reused across hero items without rebuilding the player each time.
 *
 * Audio follows the "Preview audio" setting.
 */
@UnstableApi
class HeroPreviewEngine(
    private val context: Context,
    private val streamingHttp: tv.own.owntv.core.network.StreamingHttpClient,
    settings: tv.own.owntv.features.settings.data.SettingsRepository? = null,
    /** True while another engine (mpv) already holds a stream — used for the one-session guard. */
    private val streamInUse: () -> Boolean = { false },
) {
    /** Mirrors Settings → Video player → Hardware decoding, like every other engine. Read at [build]
     *  time; a change rebuilds on the next preview (see the decode-path check in [play]). */
    @Volatile private var hwDecodingEnabled = true

    /** Audio preference: On = audible, Off = muted. */
    @Volatile private var previewAudioEnabled = true

    /** An announcement is being read aloud: the preview is lowered, never paused. */
    var ducked = false
        set(on) { if (field != on) { field = on; player?.volume = level() } }

    private fun level() = if (!previewAudioEnabled) 0f else if (ducked) PlaybackSession.DUCK_PERCENT / 100f else 1f

    init {
        settings?.livePreviewAudio
            ?.onEach { 
                previewAudioEnabled = it
                player?.volume = level()
            }
            ?.launchIn(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate))

        settings?.hwDecoding
            ?.onEach { hwDecodingEnabled = it }
            ?.launchIn(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate))
    }

    enum class State { IDLE, LOADING, PLAYING, ERROR }

    private var player: ExoPlayer? = null
    private var surface: Surface? = null
    private var hasStarted = false

    // No-frame watchdog. A hero stream that connects but never renders (dead decoder, audio-only
    // remux, a server that accepts the socket and dribbles) used to leave the engine in LOADING
    // forever, which the Home screen draws as a spinner on top of the poster with nothing behind it.
    // Every other engine bounds this; here it just falls back to the poster. Main-looper Handler, so
    // it shares ExoPlayer's application thread and can hold nothing alive past [release].
    private val watchdog = Handler(Looper.getMainLooper())
    private val noFrameTimeout = Runnable {
        if (currentUrl == null) return@Runnable
        SafeLog.w(TAG, "Hero preview produced no frame in ${NO_FRAME_TIMEOUT_MS}ms — falling back to the poster")
        stop()
        _state.value = State.ERROR
    }

    private val _state = MutableStateFlow(State.IDLE)
    val state: StateFlow<State> = _state.asStateFlow()

    var currentUrl: String? = null
        private set

    private val audioAttributes = androidx.media3.common.AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (currentUrl == null && playbackState != Player.STATE_IDLE) return
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    if (!hasStarted) _state.value = State.LOADING
                }
                Player.STATE_READY -> {
                    hasStarted = true
                    if (BuildConfig.DEBUG) SafeLog.d("HomePreview", "player ready: url=${HttpClient.redactUrl(currentUrl ?: "")}")
                }
                else -> Unit
            }
        }

        override fun onRenderedFirstFrame() {
            watchdog.removeCallbacks(noFrameTimeout)
            if (currentUrl != null) {
                _state.value = State.PLAYING
                if (BuildConfig.DEBUG) SafeLog.d("HomePreview", "player playing: url=${HttpClient.redactUrl(currentUrl ?: "")}")
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            tv.own.owntv.core.diagnostics.SafeLog.w(TAG, "Hero preview error: ${error.errorCodeName}", error)
            if (BuildConfig.DEBUG) tv.own.owntv.core.diagnostics.SafeLog.e("HomePreview", "player error: ${error.errorCodeName}", error)
            currentUrl?.let { url -> if (httpStatusOf(error) == 458) LiveStreamQuirks.rememberSessionLimit(url) }
            watchdog.removeCallbacks(noFrameTimeout)
            hasStarted = false
            currentUrl = null
            player?.run {
                stop()
                clearMediaItems()
            }
            _state.value = State.ERROR
        }
    }

    private fun httpStatusOf(error: Throwable?): Int? = PlayerErrors.httpStatusOf(error)

    fun setSurface(s: Surface?) {
        surface = s
        if (s != null) player?.setVideoSurface(s) else player?.clearVideoSurface()
    }

    private var builtForUa: String = HttpClient.DEFAULT_USER_AGENT
    private var builtForHeaders: Map<String, String> = emptyMap()
    private var builtForSoftware = false

    fun play(url: String, seekToMs: Long = 0L, userAgent: String? = null, httpHeaders: String? = null) {
        if (streamInUse() && LiveStreamQuirks.isSingleSession(url)) {
            stop()
            return
        }
        val headers = tv.own.owntv.core.network.StreamHeaders.decode(httpHeaders)
        val effectiveUa = tv.own.owntv.core.network.StreamHeaders.userAgentOf(headers)
            ?: userAgent?.takeIf { it.isNotBlank() }
            ?: HttpClient.DEFAULT_USER_AGENT
        val requestHeaders = headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
        currentUrl = url
        val startPositionMs = seekToMs.coerceAtLeast(0L)
        hasStarted = false
        _state.value = State.LOADING
        runCatching {
            val wantSoftware = !hwDecodingEnabled
            if (effectiveUa != builtForUa || requestHeaders != builtForHeaders || wantSoftware != builtForSoftware) {
                player?.release(); player = null
            }
            val p = player ?: build(effectiveUa, requestHeaders).also {
                player = it
                builtForUa = effectiveUa
                builtForHeaders = requestHeaders
                builtForSoftware = wantSoftware
            }
            surface?.let { p.setVideoSurface(it) }
            p.volume = level()
            p.repeatMode = Player.REPEAT_MODE_ONE
            p.setMediaItem(MediaItem.fromUri(url), startPositionMs)
            p.prepare()
            p.playWhenReady = true
            watchdog.removeCallbacks(noFrameTimeout)
            watchdog.postDelayed(noFrameTimeout, NO_FRAME_TIMEOUT_MS)
        }.onFailure {
            tv.own.owntv.core.diagnostics.SafeLog.w(TAG, "Hero preview play failed for ${HttpClient.redactUrl(url)}", it)
            hasStarted = false
            currentUrl = null
            player?.run {
                stop()
                clearMediaItems()
            }
            _state.value = State.ERROR
        }
    }

    fun stop() {
        watchdog.removeCallbacks(noFrameTimeout)
        currentUrl = null
        hasStarted = false
        _state.value = State.IDLE
        player?.run {
            stop()
            clearMediaItems()
            volume = 0f // Mute immediately on stop
        }
    }

    fun release() {
        watchdog.removeCallbacks(noFrameTimeout)
        player?.run {
            removeListener(listener)
            release()
        }
        player = null
        surface = null
        hasStarted = false
        currentUrl = null
        _state.value = State.IDLE
    }

    private fun build(
        ua: String = HttpClient.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
    ): ExoPlayer {
        val dataSource = OkHttpDataSource.Factory(streamingHttp.client)
            .setUserAgent(ua)
            .setDefaultRequestProperties(headers)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2_000, 8_000, 1_000, 2_000)
            .build()
        return ExoPlayer.Builder(context)
            .setRenderersFactory(ownTVRenderers(context, forceStereo = true, softwareFirst = !hwDecodingEnabled))
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, false) // Shell / PlaybackSession handles focus
            .build()
            .apply {
                volume = level()
                addListener(listener)
            }
    }

    companion object {
        private const val TAG = "HeroPreviewEngine"
        private const val NO_FRAME_TIMEOUT_MS = 12_000L
    }
}
