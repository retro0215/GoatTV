package tv.own.owntv.features.home

/**
 * BUG-017: one gate for every AUTOMATIC Home preview — the hero's and the rows' YouTube trailers as well as the
 * ExoPlayer engine, which was the only one that checked it. It is closed while a player is on screen (the shell's
 * `previewEnabled`), and for the hero row also while the hero is not focused. A trailer the customer opens
 * deliberately (the Trailer screen) is not an automatic preview and is not gated here.
 */
internal object HomeAutoPreview {
    /** Whether the YouTube surface may be composed (and so load and play) at all. */
    fun youtubeAllowed(autoPreview: Boolean): Boolean = autoPreview

    /** A trailer resolved after the dwell delay only takes effect if previews are still allowed when it lands. */
    fun <T> afterDwell(resolved: T?, previewEnabledNow: Boolean): T? = if (previewEnabledNow) resolved else null

    /**
     * Trailer Stage 1 (P6): an automatic preview may only be composed, prepared or started while Home is at least
     * STARTED. A trailer resolved while the app was in the background used to be attached anyway, and a YouTube
     * player attached then never received the lifecycle's ON_STOP, so nothing paused it.
     */
    fun foreground(started: Boolean): Boolean = started

    /**
     * D2 (Trailer Stage 1): whether the focused Home card's ExoPlayer preview may run. It used to also require the
     * Keep Watching row to have items, so a profile with no history never played a row's direct-link trailer. The
     * Keep Watching row is only focusable when it has items, so dropping that condition changes nothing for it.
     */
    fun previewActive(cardFocused: Boolean, previewEnabled: Boolean): Boolean = cardFocused && previewEnabled

    /**
     * D1 (Trailer Stage 1): the row's loading spinner follows the engine that plays the trailer. It used to read the
     * ExoPlayer engine's state for a YouTube trailer too, so a YouTube trailer never showed it.
     */
    fun rowLoading(youtubeTrailer: Boolean, youtubeLoading: Boolean, engineLoading: Boolean): Boolean =
        if (youtubeTrailer) youtubeLoading else engineLoading
}

/** PERF-003: the Trending hero's countdown bar, drawn rather than laid out. */
internal object HeroProgressBar {
    /** Left edge and width of the filled part for [fraction] of [totalWidth]; it fills from the start
     *  edge, which is the right-hand side in a right-to-left layout (as the fillMaxWidth bar did). */
    fun span(fraction: Float, totalWidth: Float, rtl: Boolean): Pair<Float, Float> {
        val width = totalWidth * fraction.coerceIn(0f, 1f)
        return (if (rtl) totalWidth - width else 0f) to width
    }
}
