package tv.own.owntv.features.epg

/** WP-D: the TV Guide category a profile gets back. Pure, for tests. */
internal object GuideCategoryMemory {
    /** [stored] comes back only while the profile's category list (as loaded, already filtered for it) offers it. */
    fun restorable(stored: String?, available: List<String>): Boolean = !stored.isNullOrBlank() && stored in available
}
