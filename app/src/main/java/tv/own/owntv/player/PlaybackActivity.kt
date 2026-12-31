package tv.own.owntv.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import java.util.concurrent.atomic.AtomicInteger

/**
 * 4.6.7 Sports background initialization: is any video playing in this app right now? Background work that could
 * compete with a stream (Sports fixture loading) waits while it is.
 *
 * Two sources:
 *  - the app-wide engines ([PlaybackEngineInstances]: the player / mini player, Live TV and Sports channel previews,
 *    Home hero previews): playing or buffering media. Read without creating an engine;
 *  - [Hold]s, for video with its own player: Multiscreen, Rooms, the fullscreen trailer and Home's trailer preview.
 *
 * Cheap enough to poll once a second from any thread (a few volatile / StateFlow reads).
 */
object PlaybackActivity {
    private val holds = AtomicInteger(0)

    /** One source of video that is not an app-wide engine. [set] is idempotent; drop it with set(false). */
    class Hold internal constructor() {
        private var on = false

        @Synchronized
        fun set(active: Boolean) {
            if (active == on) return
            on = active
            if (active) holds.incrementAndGet() else holds.decrementAndGet()
        }
    }

    fun hold(): Hold = Hold()

    /** Video is playing (or loading to play) now. */
    fun activeNow(): Boolean {
        if (holds.get() > 0) return true
        PlaybackEngineInstances.player?.let { p ->
            if (p.hasMedia.value && (p.isPlaying.value || p.buffering.value)) return true
        }
        PlaybackEngineInstances.live?.let { p ->
            if (p.hasMedia.value && (p.isPlaying.value || p.buffering.value)) return true
        }
        PlaybackEngineInstances.hero?.let { p ->
            val s = p.state.value
            if (s == HeroPreviewEngine.State.PLAYING || s == HeroPreviewEngine.State.LOADING) return true
        }
        return false
    }

    /** Tests only. */
    internal fun reset() {
        holds.set(0)
    }
}

/** Marks video as playing while this is composed (Multiscreen, trailers). */
@Composable
fun PlaybackActivityHold() {
    DisposableEffect(Unit) {
        val hold = PlaybackActivity.hold()
        hold.set(true)
        onDispose { hold.set(false) }
    }
}
