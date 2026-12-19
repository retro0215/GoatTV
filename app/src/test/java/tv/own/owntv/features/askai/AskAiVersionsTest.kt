package tv.own.owntv.features.askai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.catalog.versions.AdvertisedPicture
import tv.own.owntv.features.versions.VersionOption

/** Watch now on a title with several versions: the app's version picker, with the asked-for version highlighted. */
class AskAiVersionsTest {

    private fun option(id: Long, rank: Int, picture: AdvertisedPicture? = null, unavailable: VersionOption.Unavailable? = null) = VersionOption(
        itemId = id, key = "1:$id", qualityRank = rank, picture = picture, language = null, playlistName = null, categoryName = null,
        positionMs = 0, durationMs = 0, completed = false, progressUpdatedAt = 0, isFavorite = false, isAnchor = false,
        confirmed = true, pictureMayFallBack = false, unavailable = unavailable,
    )

    // Groundhog Day on the onn: the standard copy, "4K:" and "4KDV:" (Dolby Vision), in the picker's order.
    private val groundhog = listOf(option(125220, 4), option(130737, 4, AdvertisedPicture.DOLBY_VISION), option(4078, 0))

    @Test fun `the standard copy is highlighted unless 4K or Dolby Vision was asked for`() {
        assertEquals(2, AskAiVersions.initialIndex(groundhog, cardItemId = 4078, wish = VersionWish.STANDARD))
        assertEquals(0, AskAiVersions.initialIndex(groundhog, cardItemId = 125220, wish = VersionWish.UHD))
        assertEquals(1, AskAiVersions.initialIndex(groundhog, cardItemId = 125220, wish = VersionWish.DOLBY_VISION))
    }

    @Test fun `1080p is preferred when the card's own copy is 4K or not in the list`() {
        val opts = listOf(option(1, 4), option(2, 3), option(3, 2))
        assertEquals(1, AskAiVersions.initialIndex(opts, cardItemId = 1, wish = VersionWish.STANDARD))
        assertEquals(1, AskAiVersions.initialIndex(opts, cardItemId = 99, wish = VersionWish.STANDARD))
    }

    @Test fun `a wish the library cannot meet falls back, never to an unavailable row`() {
        val opts = listOf(option(1, 3), option(2, 4, unavailable = VersionOption.Unavailable.NOT_LOADED), option(3, 0))
        assertEquals(0, AskAiVersions.initialIndex(opts, cardItemId = 1, wish = VersionWish.DOLBY_VISION))
        assertEquals(0, AskAiVersions.initialIndex(opts, cardItemId = 1, wish = VersionWish.UHD))
        // Only 4K versions: one of them, as the picker would.
        assertEquals(0, AskAiVersions.initialIndex(listOf(option(1, 4), option(2, 5)), cardItemId = 7, wish = VersionWish.STANDARD))
    }

    @Test fun `dolby vision questions ask for the 4K copy and the DV version`() {
        val dv = AskAiTitlePrefs.from("Groundhog Day in Dolby Vision")
        assertTrue(dv.wantDolbyVision && dv.want4k)
        assertEquals(VersionWish.DOLBY_VISION, dv.wish)
        assertEquals(VersionWish.DOLBY_VISION, AskAiTitlePrefs.from("avatar DV").wish)
        assertEquals(VersionWish.UHD, AskAiTitlePrefs.from("avatar 4k").wish)
        assertEquals(VersionWish.STANDARD, AskAiTitlePrefs.from("avatar").wish)
        assertFalse(AskAiTitlePrefs.from("DVD extras").wantDolbyVision)
    }

    @Test fun `ask ai reuses the app's version picker and lookups, not a system of its own`() {
        val screen = java.io.File("src/main/java/tv/own/owntv/features/askai/AskAiScreen.kt").readText()
        assertTrue(screen.contains("tv.own.owntv.features.versions.VersionPicker("))
        val shell = java.io.File("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt").readText()
        assertTrue(shell.contains("movieVm.versionsFor(id)") && shell.contains("seriesVm.versionsFor(id)") && shell.contains("movieVm.chooseVersion(ui, option)"))
    }
}
