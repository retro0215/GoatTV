package tv.own.owntv.features.multiscreen

/**
 * WP-C (OwnTV 5.2.3 audit, MULTISCREEN-FAILED-AUDIO-FOCUS-001; upstream 3e274efb `silenceFailed`): which tile is
 * audible. Audio follows the focused tile (AUDIO-013), but a focused tile that failed has nothing to play, and the
 * sound used to stay with it: silence while other tiles played. Now a failed focused tile hands the sound to the first
 * tile in screen order that is started, not failed, not parked (stopped behind fullscreen) and not muted by the
 * customer. When the focused tile recovers (or is retried) the sound goes back to it. Pure, for tests.
 */
internal object MultiscreenAudio {
    fun audibleTile(
        focusedId: Long?,
        order: List<Long>,
        failed: Set<Long>,
        parked: Set<Long>,
        muted: Set<Long>,
        started: Set<Long>,
    ): Long? {
        if (focusedId == null) return null
        if (focusedId !in failed) return focusedId
        return order.firstOrNull { it != focusedId && it in started && it !in failed && it !in parked && it !in muted }
            ?: focusedId
    }
}
