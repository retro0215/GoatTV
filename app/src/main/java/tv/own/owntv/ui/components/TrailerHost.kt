package tv.own.owntv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * BUG-016: a fullscreen YouTube trailer opened from Home, Movies or Series was drawn inside that screen, so the shell's
 * mini player (drawn after the screens) stayed on top of it, and the mini or audio player kept playing under the
 * trailer's own sound.
 *
 * The screens still decide when a trailer is open and what happens when it closes (their focus restoration is
 * unchanged); they only hand the request to the shell through [Trailer], and the shell draws it above the video layer
 * and pauses its own player for the trailer's lifetime ([TrailerPlayerHold]).
 */
class TrailerHost {
    class Request internal constructor(val token: Long, val videoKey: String, val onExit: () -> Unit)

    /** The trailer to show now, or null. */
    var current: Request? by mutableStateOf(null)
        private set

    private var nextToken = 0L

    fun show(videoKey: String, onExit: () -> Unit): Long {
        val token = ++nextToken
        current = Request(token, videoKey, onExit)
        return token
    }

    /** Ends request [token]; a newer request is left alone. */
    fun clear(token: Long) {
        if (current?.token == token) current = null
    }
}

/** The shell's host; null outside the shell (the trailer is then drawn in place, as before). */
val LocalTrailerHost = staticCompositionLocalOf<TrailerHost?> { null }

/** A screen's trailer: shown by the shell while this is in the composition. */
@Composable
fun Trailer(videoKey: String, onExit: () -> Unit) {
    val host = LocalTrailerHost.current
    if (host == null) {
        TrailerPlayerScreen(videoKey = videoKey, onExit = onExit)
        return
    }
    val exit by rememberUpdatedState(onExit)
    DisposableEffect(host, videoKey) {
        val token = host.show(videoKey) { exit() }
        onDispose { host.clear(token) }
    }
}

/**
 * BUG-016: what the shell's own player does while a trailer is open (pure, so its rules are testable).
 *  - A trailer opens while the mini player or the audio bar is PLAYING: pause it (the same pause the app uses when
 *    another app takes the audio), remembering that the trailer did it.
 *  - The trailer closes: resume only what the trailer paused, only if it is still that same player, still in the mini
 *    or audio view, and still paused. A pause the customer chose, a player closed or opened full screen meanwhile, or a
 *    different engine is left as it is.
 *  - Nothing playing, or the player full screen (no trailer can open over it), is never touched.
 */
class TrailerPlayerHold {
    enum class Action { NONE, PAUSE, RESUME }

    private var pausedEngine: Any? = null

    fun onChange(trailerOpen: Boolean, playerBehind: Boolean, engine: Any?, isPlaying: Boolean): Action {
        if (trailerOpen) {
            if (pausedEngine == null && playerBehind && engine != null && isPlaying) {
                pausedEngine = engine
                return Action.PAUSE
            }
            return Action.NONE
        }
        val paused = pausedEngine ?: return Action.NONE
        pausedEngine = null
        return if (paused === engine && playerBehind && !isPlaying) Action.RESUME else Action.NONE
    }
}
