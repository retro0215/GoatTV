package tv.own.owntv.features.shell

/**
 * BUG-009: which sections draw the live preview engine (the muted ExoPlayer stream behind the channel list).
 * Everywhere else, with nothing playing full screen or in the mini player, a preview still running only holds a
 * decoder and the provider connection — on a one-session account, the customer's one stream.
 */
internal object LivePreviewSections {
    private val DRAWS_PREVIEW = setOf(MainSection.LIVE_TV, MainSection.SPORTS, MainSection.MULTISCREEN, MainSection.EPG)

    fun mustStopPreview(section: MainSection, playerActive: Boolean): Boolean =
        !playerActive && section !in DRAWS_PREVIEW
}
