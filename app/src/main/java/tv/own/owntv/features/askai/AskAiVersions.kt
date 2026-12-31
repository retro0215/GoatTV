package tv.own.owntv.features.askai

import tv.own.owntv.core.catalog.versions.AdvertisedPicture
import tv.own.owntv.features.versions.VersionChoice
import tv.own.owntv.features.versions.VersionOption

/**
 * Watch now on an Ask AI card whose title has several versions opens the app's own version picker (the one on the
 * details page); this only decides which row it highlights. The customer makes the final choice.
 */
internal object AskAiVersions {
    /**
     * The highlighted row: the Dolby Vision version when asked for, a 4K one when 4K was asked for, otherwise the
     * card's own copy (Ask AI picks the standard 1080p one, see [AskAiTitles.versionOrder]) or else a 1080p version.
     * Falls back to the picker's usual default. Never an unavailable row.
     */
    fun initialIndex(options: List<VersionOption>, cardItemId: Long, wish: VersionWish): Int {
        val choosable = options.withIndex().filter { it.value.unavailable == null }
        fun first(test: (VersionOption) -> Boolean) = choosable.firstOrNull { test(it.value) }?.index
        val dv = { o: VersionOption -> o.picture == AdvertisedPicture.DOLBY_VISION }
        val uhd = { o: VersionOption -> o.qualityRank >= 4 }
        return when (wish) {
            VersionWish.DOLBY_VISION -> first(dv) ?: first(uhd)
            VersionWish.UHD -> first { uhd(it) && !dv(it) } ?: first(uhd)
            VersionWish.STANDARD -> null
        } ?: first { it.itemId == cardItemId && !uhd(it) }
            ?: first { it.qualityRank == 3 }
            ?: first { !uhd(it) }
            ?: VersionChoice.initialIndex(options, null)
    }
}
