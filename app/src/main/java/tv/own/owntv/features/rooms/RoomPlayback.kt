package tv.own.owntv.features.rooms

import android.view.Surface

/**
 * ROOMS-001: who owns the room's player, and when it may exist.
 *
 * Before, the room's ExoPlayer was released only when the room screen left composition. Pressing Home (or the
 * screensaver) stops the activity but does not dispose the screen, so the stream kept playing — sound, decoder and
 * the provider connection — behind the launcher. A second `play()` also built a new player without releasing the
 * first.
 *
 * Rules here:
 *  - At most one player, ever: [play] releases the previous one first.
 *  - Background ([onBackground], from ON_STOP) releases the player (sound, decoder, provider connection and audio
 *    focus with it) but keeps the room's last [Request]; foreground ([onForeground], ON_START) builds one fresh
 *    player for it. Repeated Home/return cycles never stack players.
 *  - [stop] forgets the request (channel restricted, profile changed, nothing to play); [release] ends everything
 *    when the screen leaves.
 * The room itself (membership, chat) is not touched here: a room has no shared playback position — every
 * participant plays the live channel on their own device — so pausing this TV changes nothing for anyone else.
 */
class RoomPlayback(
    private val newPlayer: () -> Player,
    foreground: Boolean = true,
) {
    /** One room player instance (Media3 in the app, a fake in tests). */
    interface Player {
        fun start(request: Request)
        fun setSurface(surface: Surface?)
        fun release()
    }

    data class Request(val url: String, val headers: Map<String, String>, val userAgent: String?, val drmConfig: String?)

    private var player: Player? = null
    /** 4.6.7: background work (Sports' first fill) waits while a room's video plays. */
    private val activity = tv.own.owntv.player.PlaybackActivity.hold()
    private var request: Request? = null
    private var surface: Surface? = null
    private var foreground = foreground

    val isPlaying: Boolean get() = player != null

    fun play(r: Request) {
        releasePlayer()
        request = r
        if (foreground) startPlayer()
    }

    fun stop() {
        releasePlayer()
        request = null
    }

    fun onBackground() {
        foreground = false
        releasePlayer()
    }

    fun onForeground() {
        foreground = true
        if (player == null && request != null) startPlayer()
    }

    fun setSurface(s: Surface?) {
        surface = s
        player?.setSurface(s)
    }

    fun release() {
        releasePlayer()
        request = null
        surface = null
    }

    private fun startPlayer() {
        val r = request ?: return
        val p = newPlayer()
        player = p
        activity.set(true)
        surface?.let(p::setSurface)
        p.start(r)
    }

    private fun releasePlayer() {
        val p = player ?: return
        player = null
        activity.set(false)
        runCatching { p.release() }
    }
}
