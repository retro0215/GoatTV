package tv.own.owntv.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

/**
 * The app's single point of contact with the rest of the system's audio: **audio focus** and a
 * **MediaSession** (F27). Before this, OwnTV neither requested focus nor published a session, so two
 * apps could play over each other and the TV's transport keys / Assistant "pause" never reached the
 * player.
 *
 * It is engine-agnostic on purpose. OwnTV plays through mpv *and* two ExoPlayer engines, and which one
 * owns the speaker changes with the content; all three already implement [PlaybackEngine], so this class
 * only ever talks to that interface. `OwnTVShell` is the one place that knows which engine is live, so it
 * [attach]es it and passes `null` when the player closes.
 *
 * ### Focus policy: duck, don't pause
 * A TV is not a phone. A navigation prompt, a doorbell camera notification or an Assistant reply must not
 * stop a live channel — a paused live stream falls behind the edge and comes back either late or as a
 * fresh reconnect, and a paused film loses the moment being watched. So:
 *
 * | Focus change | What we do |
 * |---|---|
 * | `LOSS_TRANSIENT_CAN_DUCK` | nothing — `setWillPauseWhenDucked(false)` means the platform attenuates our stream itself, with no HUD-visible volume change |
 * | `LOSS_TRANSIENT` | duck to [DUCK_PERCENT] ourselves and restore on the next gain |
 * | `LOSS` (permanent) | **pause**, and abandon focus. This one is another app taking the speaker for good; continuing is the "two apps playing at once" bug |
 * | `GAIN` | restore the pre-duck volume; playback that we paused stays paused (the user chose the other app) |
 */
class PlaybackSession(private val context: Context) {

    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val audioManager by lazy { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    private var engine: PlaybackEngine? = null

    /** A player is open (STORAGE-003: storage maintenance never compacts the database under playback). */
    @Volatile var isPlayerOpen: Boolean = false
        private set

    /**
     * BUG-016: the shell sets this while a fullscreen trailer covers the mini player or the audio bar. The remote's
     * Play key (and any other system control) goes to the media session, not to the screen on top, so it could start
     * the player the trailer had paused. See [SessionTransport].
     */
    var coveredByTrailer: Boolean = false
    private var collectJob: Job? = null
    private var session: MediaSession? = null

    private var hasFocus = false
    /** The duck this session applied, if any — see [DuckState]. */
    private val duckState = DuckState(DUCK_PERCENT)
    /** Why a duck is in force: another app's transient focus, and/or Ask AI listening or speaking over the player. */
    private var focusDucked = false
    private var assistantDucked = false
    private val _homePreviewDucked = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** Home's own previews are not engines of this session: the hero player is lowered here, the YouTube trailer reads this. */
    val homePreviewDucked: kotlinx.coroutines.flow.StateFlow<Boolean> get() = _homePreviewDucked

    /**
     * Ask AI over the player (Phase 3): quieter while the microphone is open and while the reply is spoken, then the
     * level from before (unless the customer changed it meanwhile). Android never ducks an app's own player for that
     * app's own focus request, so this is done here, with the same duck as a transient focus loss. Nothing else about
     * the session changes: no pause, no focus change, no engine change.
     */
    fun setAssistantDuck(on: Boolean, preview: PlaybackEngine? = null) {
        // Before the check below: a player that ends during the announcement clears that flag, Home is still spoken over.
        _homePreviewDucked.value = on
        PlaybackEngineInstances.hero?.ducked = on
        if (assistantDucked == on) return
        assistantDucked = on
        if (on) {
            if (engine != null) duck() else preview?.let(::duckPreview)
        } else {
            restorePreview()
            if (!focusDucked) unduck()
        }
    }

    /** With no player open, the audible Live TV or Sports preview is what an announcement is spoken over. */
    private var duckedPreview: Pair<PlaybackEngine, DuckState>? = null

    private fun duckPreview(e: PlaybackEngine) {
        val current = e.volume.value
        val state = DuckState(DUCK_PERCENT)
        val target = state.duck(current) ?: return
        duckedPreview = e to state
        scope.launch { runCatching { e.adjustVolume(target - current) } }
    }

    private fun restorePreview() {
        val (e, state) = duckedPreview ?: return
        duckedPreview = null
        val pending = state.take() ?: return
        scope.launch { runCatching { pending.levelToRestore(e.volume.value)?.let { e.adjustVolume(it - e.volume.value) } } }
    }

    /**
     * Make [engine] the one this session represents, or `null` when nothing is playing any more (the
     * player closed). Safe to call repeatedly with the same engine.
     */
    fun attach(engine: PlaybackEngine?) {
        base = engine
        select(overlay ?: base)
    }

    /** The shell's choice ([attach]) and Multiscreen's audible tile ([attachOverlay]), which outranks it. */
    private var base: PlaybackEngine? = null
    private var overlay: PlaybackEngine? = null

    /**
     * AUDIO-013: Multiscreen's audible tile, or null when Multiscreen closes (the shell's engine, if any, is
     * represented again). Before, the focused tile requested audio focus through ExoPlayer itself, unlike every
     * other engine, and lost it again on every focus move.
     */
    fun attachOverlay(engine: PlaybackEngine?) {
        overlay = engine
        select(overlay ?: base)
    }

    private fun select(engine: PlaybackEngine?) {
        if (this.engine === engine) return
        restorePreview()
        collectJob?.cancel()
        // A different engine (or none) starts a fresh session as far as controllers are concerned, so the
        // next publish must send the metadata even if the title happens to match.
        lastMetaKey = null
        this.engine = engine
        isPlayerOpen = engine != null
        if (engine == null) {
            focusDucked = false
            assistantDucked = false
            unduck()
            abandonFocus()
            session?.apply { isActive = false; release() }
            session = null
            return
        }
        val s = session ?: createSession().also { session = it }
        s.isActive = true
        collectJob = combine(
            engine.isPlaying,
            engine.currentMeta,
            engine.position,
            engine.duration,
        ) { playing, meta, position, duration -> State(playing, meta, position, duration, engine.isLiveContent) }
            .onEach(::publish)
            .launchIn(scope)
    }

    /** The parts of [State] that actually reach `MediaMetadata`; see [publish]. */
    private data class MetaKey(val title: String, val subtitle: String, val durationMs: Long)

    private var lastMetaKey: MetaKey? = null

    private data class State(
        val playing: Boolean,
        val meta: MediaMeta,
        val positionMs: Long,
        val durationMs: Long,
        val live: Boolean,
    )

    private fun publish(state: State) {
        // Focus is held only while we are actually making sound. Keeping it through a pause left every
        // other app on the TV ducked (or locked out) for as long as the user left the player paused.
        if (state.playing) requestFocus() else abandonFocus()
        val s = session ?: return
        runCatching {
            // Metadata only when it actually changed (A-F10/F-F9). This is driven by a combine() that also
            // carries the position, so it fires on every position tick — but the title, subtitle and
            // duration only change when the ITEM does. Rebuilding and re-publishing MediaMetadata dozens
            // of times a second was pure waste, and every controller on the TV had to process each one.
            // The playback state below still updates every tick: a controller needs the moving position.
            val metaKey = MetaKey(
                title = state.meta.title.orEmpty(),
                subtitle = state.meta.subtitle.orEmpty(),
                // Live has no meaningful duration; -1 tells a controller "not seekable/unknown".
                durationMs = if (state.live) -1L else state.durationMs,
            )
            if (metaKey != lastMetaKey) {
                lastMetaKey = metaKey
                s.setMetadata(
                    MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, metaKey.title)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, metaKey.subtitle)
                        .putLong(MediaMetadata.METADATA_KEY_DURATION, metaKey.durationMs)
                        .build(),
                )
            }
            var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
            if (!state.live) {
                actions = actions or PlaybackState.ACTION_SEEK_TO or
                    PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND
            }
            s.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(actions)
                    .setState(
                        if (state.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                        state.positionMs,
                        if (state.playing) 1f else 0f,
                    )
                    .build(),
            )
        }
    }

    private fun createSession(): MediaSession = MediaSession(context, SESSION_TAG).apply {
        setCallback(SessionTransport(covered = { coveredByTrailer }, withEngine = ::withEngine))
    }

    /** Callbacks arrive on a binder thread; every engine here is main-thread-only. */
    private fun withEngine(block: (PlaybackEngine) -> Unit) {
        val e = engine ?: return
        scope.launch { runCatching { block(e) } }
    }

    // --- Audio focus ------------------------------------------------------------------------------

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> { focusDucked = false; if (!assistantDucked) unduck() }
            // Transient without ducking allowed by the *requester* — we still duck rather than pause
            // (see the class doc): losing a few seconds of a live stream costs more than a quiet moment.
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { focusDucked = true; duck() }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                focusDucked = false
                assistantDucked = false
                unduck()
                withEngine { if (it.isPlaying.value) it.togglePlayPause() }
            }
            // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK: the platform attenuates us, nothing to do.
        }
    }

    private var _focusRequest: Any? = null

    @get:androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.O)
    private val focusRequest: AudioFocusRequest
        get() {
            var req = _focusRequest as? AudioFocusRequest
            if (req == null) {
                req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build(),
                    )
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
                _focusRequest = req
            }
            return req
        }

    private fun requestFocus() {
        if (hasFocus) return
        val granted = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    focusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        }.getOrDefault(false)
        // A refusal is not a reason to refuse to play: some TV builds deny focus to background-capable
        // apps and playing silently-unmanaged is still better than not playing.
        hasFocus = granted
        // Focus is ours again. If we were ducked when focus was let go (the customer paused during a
        // transient loss), no AUDIOFOCUS_GAIN will ever arrive for that old duck — undo it now, or the item
        // plays on at 25 %. Only on a GRANT: while another app still holds focus the duck stays.
        if (granted) { focusDucked = false; if (!assistantDucked) unduck() }
    }

    private fun abandonFocus() {
        if (!hasFocus) return
        hasFocus = false
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                audioManager.abandonAudioFocusRequest(focusRequest)
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(focusListener)
            }
        }
    }

    // --- Ducking ----------------------------------------------------------------------------------

    private fun duck() {
        val e = engine ?: return
        val current = e.volume.value
        val target = duckState.duck(current) ?: return // already ducked
        withEngine { it.adjustVolume(target - current) }
    }

    private fun unduck() {
        val pending = duckState.take() ?: return
        withEngine { e ->
            // If the volume is no longer where the duck left it, the user changed it while we were
            // ducked. That is a newer decision than the level saved before ducking, so restoring the old
            // one would silently undo it.
            val restore = pending.levelToRestore(e.volume.value) ?: return@withEngine
            e.adjustVolume(restore - e.volume.value)
        }
    }

    internal companion object {
        const val SESSION_TAG = "OwnTV"
        /** How far down a manual duck goes — quiet enough to talk over, loud enough not to look broken. */
        const val DUCK_PERCENT = 25
    }
}

/**
 * The media session's commands (remote keys, Assistant, system controls), run on the engine through [withEngine].
 *
 * BUG-016: while a trailer [covered] the player, nothing may start it, skip it or move its position; the customer
 * cannot see it. Pause and Stop still work, because they can only silence it. This is checked when the command runs,
 * not when it arrives. Audio focus and ducking do not come through here.
 */
internal class SessionTransport(
    private val covered: () -> Boolean,
    private val withEngine: ((PlaybackEngine) -> Unit) -> Unit,
) : MediaSession.Callback() {
    override fun onPlay() = unlessCovered { if (!it.isPlaying.value) it.togglePlayPause() }
    override fun onPause() = withEngine { if (it.isPlaying.value) it.togglePlayPause() }
    // Nothing here may tear the player down — this session doesn't own the UI. "Stop" from a
    // system control therefore means "silence it", which is a pause the user can undo.
    override fun onStop() = withEngine { if (it.isPlaying.value) it.togglePlayPause() }
    override fun onSeekTo(pos: Long) = unlessCovered {
        if (!it.isLiveContent) it.seekBy(pos - it.position.value)
    }
    override fun onFastForward() = unlessCovered { if (!it.isLiveContent) it.seekBy(SEEK_STEP_MS) }
    override fun onRewind() = unlessCovered { if (!it.isLiveContent) it.seekBy(-SEEK_STEP_MS) }
    override fun onSkipToNext() = unlessCovered { it.next() }
    override fun onSkipToPrevious() = unlessCovered { it.previous() }

    private fun unlessCovered(block: (PlaybackEngine) -> Unit) = withEngine { if (!covered()) block(it) }

    internal companion object {
        const val SEEK_STEP_MS = 30_000L
    }
}

/**
 * The one duck a [PlaybackSession] may have in force (pure, so its rules are testable).
 *
 * A duck never goes to 0 from an audible level: on Live TV a level of 0 also deselects the audio track,
 * which turns a "quieter for a moment" into silence if the matching restore is ever missed.
 */
internal class DuckState(private val duckPercent: Int) {
    private var preDuck: Int? = null
    private var duckedTo: Int? = null

    val isDucked: Boolean get() = preDuck != null

    /** Start ducking from [current]; the level to duck to, or null when a duck is already in force. */
    fun duck(current: Int): Int? {
        if (preDuck != null) return null
        preDuck = current
        val target = (current * duckPercent / 100).let { if (current > 0) it.coerceAtLeast(1) else 0 }
        duckedTo = target
        return target
    }

    /** End the duck (whatever the outcome): what to restore, checked against the level at that moment. */
    fun take(): Pending? {
        val p = preDuck ?: return null
        val d = duckedTo
        preDuck = null; duckedTo = null
        return Pending(p, d)
    }

    data class Pending(val previous: Int, val duckedTo: Int?) {
        /** [previous], unless the customer changed the volume while ducked (their newer choice stands). */
        fun levelToRestore(current: Int): Int? = if (duckedTo != null && current != duckedTo) null else previous
    }
}
