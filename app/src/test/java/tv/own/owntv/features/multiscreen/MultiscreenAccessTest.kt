package tv.own.owntv.features.multiscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.model.MediaType

/**
 * BUG-001: the Multiscreen access rules are Live TV's rules. A Kids profile never sees or plays an adult
 * group, hidden groups and hidden channels stay hidden for every profile, and ordinary profiles keep
 * everything else they could reach before.
 */
class MultiscreenAccessTest {

    private val news = CategoryEntity(id = 1, sourceId = 1, mediaType = MediaType.LIVE, name = "USA | News")
    private val adult = CategoryEntity(id = 2, sourceId = 1, mediaType = MediaType.LIVE, name = "XXX | Adults 18+")
    private val cartoons = CategoryEntity(id = 3, sourceId = 1, mediaType = MediaType.LIVE, name = "Adult Swim & Cartoons", remoteId = "c3")
    private val sports = CategoryEntity(id = 4, sourceId = 1, mediaType = MediaType.LIVE, name = "Sports", remoteId = "s4")
    private val cats = listOf(news, adult, cartoons, sports)

    private fun ch(id: Long, categoryId: Long?) = ChannelEntity(
        id = id, sourceId = 1, categoryId = categoryId, name = "Ch$id", streamUrl = "http://x/$id.ts", remoteId = "$id",
    )

    private fun access(kids: Boolean, cust: SectionCustomizations = SectionCustomizations()) =
        MultiscreenAccess.of(profileId = 7, isKids = kids, categories = cats, customizations = cust)

    @Test fun `a Kids profile refuses channels in an adult category`() {
        val a = access(kids = true)
        assertFalse(a.allows(ch(10, adult.id)))
        assertFalse(a.showsCategory(adult))
    }

    @Test fun `a Kids profile keeps ordinary channels, channels with no category and the Adult Swim exception`() {
        val a = access(kids = true)
        assertTrue(a.allows(ch(11, news.id)))
        assertTrue(a.allows(ch(12, null)))
        assertTrue(a.allows(ch(13, cartoons.id)))
        assertTrue(a.showsCategory(news))
        assertTrue(a.showsCategory(cartoons))
    }

    @Test fun `a Kids profile refuses a channel whose category it cannot classify`() {
        // e.g. a favorite from a playlist that is not active: its category is not among the known ones.
        assertFalse(access(kids = true).allows(ch(14, 999L)))
    }

    @Test fun `an ordinary profile keeps adult and unknown-category channels it has not hidden`() {
        val a = access(kids = false)
        assertTrue(a.allows(ch(10, adult.id)))
        assertTrue(a.allows(ch(14, 999L)))
        assertTrue(a.showsCategory(adult))
    }

    @Test fun `hidden categories and hidden channels are refused on every profile`() {
        val hiddenChannel = ch(20, news.id)
        val cust = SectionCustomizations(
            hiddenCategories = setOf(CustomizeKeys.category(sports)),
            hiddenItems = mapOf(CustomizeKeys.channel(hiddenChannel) to "Ch20"),
        )
        for (kids in listOf(false, true)) {
            val a = access(kids, cust)
            assertFalse("kids=$kids hidden category", a.allows(ch(21, sports.id)))
            assertFalse("kids=$kids hidden category folder", a.showsCategory(sports))
            assertFalse("kids=$kids hidden channel", a.allows(hiddenChannel))
            assertTrue("kids=$kids visible channel", a.allows(ch(22, news.id)))
        }
    }

    @Test fun `the hidden category set is exactly what Live TV hides`() {
        val cust = SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(sports)))
        assertEquals(
            tv.own.owntv.core.content.AdultCategoryClassifier.hiddenCategoryIds(cats, cust.hiddenCategories, true),
            access(kids = true, cust = cust).hiddenCategoryIds,
        )
        assertEquals(setOf(adult.id, sports.id), access(kids = true, cust = cust).hiddenCategoryIds)
        assertEquals(setOf(sports.id), access(kids = false, cust = cust).hiddenCategoryIds)
    }
}
