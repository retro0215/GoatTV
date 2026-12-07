package tv.own.owntv.features.shell

/**
 * Phase 10O Stage 6B-4 (PLAYER-END-BLACK-001): where the shell goes when a film or a series finale plays to its end
 * and nothing follows it in the player (the owner's decision of 2026-12-05: back to the title's details page; series
 * auto-next is unchanged because the player only signals when nothing follows).
 *
 *  - Full screen: the title's own details page, the Movies or Series one, whichever title the player is still on.
 *  - The mini player and the audio bar close where they are: the customer is browsing something else, and pulling
 *    them to another page would take that away.
 *  - A downloaded title (started from Downloads) returns to Downloads, the way Back does; its details page may need
 *    the provider, and the customer is in their offline list.
 */
object PlayerCompletion {
    enum class Destination { MOVIE_DETAILS, SERIES_DETAILS, CLOSE }

    fun destination(fullscreen: Boolean, source: MainSection?, movieOnPlayer: Boolean, seriesOnPlayer: Boolean): Destination = when {
        !fullscreen -> Destination.CLOSE
        source == MainSection.DOWNLOADS -> Destination.CLOSE
        movieOnPlayer -> Destination.MOVIE_DETAILS
        seriesOnPlayer -> Destination.SERIES_DETAILS
        else -> Destination.CLOSE
    }
}

/**
 * Phase 10O Stage 6B (PLAYER-EXIT-SLOW-001): leaving full-screen playback takes a few seconds on a TV box while the
 * player is released and the section is drawn again, and the screen then puts focus back on the card that was played.
 * A second Back pressed in that time used to reach the shell's own Back handling and move focus to the side rail
 * (or open the exit dialog), which looked like lost focus. While the return is still settling, a Back is swallowed.
 */
object PlayerExitSettle {
    /** Longest a Back is held off after leaving the player, even if the screen never reports its focus restored. */
    const val WINDOW_MS = 3_000L

    fun swallowsBack(nowMs: Long, exitedAtMs: Long, restorePending: Boolean): Boolean =
        exitedAtMs > 0 && restorePending && nowMs - exitedAtMs in 0 until WINDOW_MS
}
