package tv.own.owntv.features.sports

import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.features.sports.live.SportsPreviewMode

/**
 * BUG-025: what the sticky Sports pane plays for [mode]. Each start is checked at that moment with [mayPlay] (the
 * active profile's own rules and playlists), not with a value read earlier; a refused channel stops the pane.
 */
internal suspend fun driveSportsPreview(
    mode: SportsPreviewMode,
    focusedChannel: ChannelEntity?,
    armed: Boolean,
    mayPlay: (ChannelEntity) -> Boolean,
    settle: suspend () -> Unit,
    play: (ChannelEntity) -> Unit,
    stop: () -> Unit,
) {
    fun playOrStop(channel: ChannelEntity) = if (mayPlay(channel)) play(channel) else stop()
    when (mode) {
        SportsPreviewMode.ChannelVideo -> {
            if (!armed) return
            val channel = focusedChannel ?: return
            if (!mayPlay(channel)) return stop()
            settle()
            playOrStop(channel)
        }
        is SportsPreviewMode.EventGameCenter -> stop()
        is SportsPreviewMode.EventVideo -> playOrStop(mode.channel)
    }
}
