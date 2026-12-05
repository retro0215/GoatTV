package tv.own.owntv.core.content

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.features.home.HomeContentRulesReader
import java.io.File

/**
 * BUG-048 (Phase 10B follow-up): every live and catch-up start applies the shared [LiveChannelAccess] rule — hidden
 * channels, hidden categories, Kids restrictions — plus playlist ownership, read fresh at the tune, failing closed.
 * Before, only the Kids adult rule was asked. Synthetic data only.
 */
class LivePlaybackAccessTest {

    private val news = CategoryEntity(id = 1, sourceId = 1, mediaType = MediaType.LIVE, name = "News")
    private val adult = CategoryEntity(id = 2, sourceId = 1, mediaType = MediaType.LIVE, name = "XXX Adults")
    private val sport = CategoryEntity(id = 3, sourceId = 2, mediaType = MediaType.LIVE, name = "Sport")

    private fun ch(id: Long, sourceId: Long = 1, categoryId: Long? = 1, name: String = "Ch $id") =
        ChannelEntity(id = id, sourceId = sourceId, categoryId = categoryId, name = name, streamUrl = "http://example.invalid/live/$id.ts", remoteId = "r$id")

    private val newsCh = ch(10)
    private val adultCh = ch(11, categoryId = 2)
    private val unknownCatCh = ch(12, categoryId = 999)
    private val secondPlaylistCh = ch(13, sourceId = 2, categoryId = 3)
    private val foreignCh = ch(14, sourceId = 9, categoryId = 1)
    private val noCatCh = ch(15, categoryId = null)

    private var profileId: Long? = 1L
    private var kids = false
    private var cust = SectionCustomizations()
    private var failRules = false
    private val rows = mutableMapOf<Long, ChannelEntity>().apply {
        listOf(newsCh, adultCh, unknownCatCh, secondPlaylistCh, foreignCh, noCatCh).forEach { put(it.id, it) }
    }

    private val profileDao = mockk<ProfileDao> {
        coEvery { getById(any()) } answers { ProfileEntity(id = firstArg(), name = "P", avatarColor = 0, isKids = kids) }
    }
    private val sourceDao = mockk<SourceDao> { coEvery { sourceIdsForProfile(any()) } returns listOf(1L, 2L) }
    private val categoryDao = mockk<CategoryDao> {
        every { observe(any(), MediaType.LIVE) } returns flowOf(listOf(news, adult, sport))
        every { observe(any(), MediaType.MOVIE) } returns flowOf(emptyList())
        every { observe(any(), MediaType.SERIES) } returns flowOf(emptyList())
    }
    private val customize = mockk<CustomizationStore> {
        every { observe(any(), MediaType.LIVE) } answers { if (failRules) flow { throw java.io.IOException("unreadable") } else flowOf(cust) }
        every { observe(any(), MediaType.MOVIE) } returns flowOf(SectionCustomizations())
        every { observe(any(), MediaType.SERIES) } returns flowOf(SectionCustomizations())
    }
    private val channelDao = mockk<ChannelDao> { coEvery { getById(any()) } answers { rows[firstArg()] } }

    private val access = LivePlaybackAccess({ profileId }, channelDao, sourceDao, HomeContentRulesReader(customize, profileDao, categoryDao, sourceDao))

    private fun plays(c: ChannelEntity) = runBlocking { access.authorize(c) } != null

    @Test fun `an unrestricted profile keeps every channel it owns, adult and other playlists included`() {
        assertTrue(plays(newsCh)); assertTrue(plays(adultCh)); assertTrue(plays(noCatCh))
        assertTrue("All Playlists: another owned playlist", plays(secondPlaylistCh))
        assertEquals(1L, runBlocking { access.authorize(newsCh) })
    }

    @Test fun `no resolvable profile or unreadable rules fail closed`() {
        profileId = null
        assertFalse(plays(newsCh))
        profileId = 1L; failRules = true
        assertFalse(plays(newsCh))
    }

    @Test fun `Kids refuse adult and unclassifiable categories - the old check only knew the first`() {
        kids = true
        assertTrue(plays(newsCh))
        assertFalse(plays(adultCh))
        assertFalse("unknown category: fail closed, as Live TV's list does", plays(unknownCatCh))
        assertTrue("no category stays allowed, as in Live TV", plays(noCatCh))
    }

    @Test fun `hidden channels and hidden categories are refused (original BUG-048)`() {
        cust = SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.channel(newsCh) to newsCh.name))
        assertFalse(plays(newsCh))
        assertTrue(plays(adultCh))
        cust = SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(news)))
        assertFalse(plays(newsCh))
    }

    @Test fun `a channel from a playlist the profile does not own is refused`() {
        assertFalse(plays(foreignCh))
    }

    @Test fun `a stale callback is judged on the row as stored now`() {
        // The CH+/CH- list (or a Home card) still holds the old row; a sync moved the channel into a hidden category.
        cust = SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(adult)))
        rows[newsCh.id] = newsCh.copy(categoryId = 2)
        assertFalse(plays(newsCh))
        rows.remove(newsCh.id) // deleted by a sync
        cust = SectionCustomizations()
        assertFalse(plays(newsCh))
    }

    // ---- wiring: every live start goes through it ----

    private val vm by lazy {
        (File("src/main/java/tv/own/owntv/features/live/LiveViewModel.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/features/live/LiveViewModel.kt")).readText()
    }

    @Test fun `wiring - live, by-id, catch-up and post-lookup starts all use the shared rule`() {
        assertTrue(vm.substringAfter("private suspend fun playChannel(channel: ChannelEntity) {").substringBefore("if (externalPlayerOn.value").contains("liveAccessFor(channel) ?: return"))
        assertTrue(vm.substringAfter("suspend fun ensurePlayingByIdAsync(").substringBefore("if (zapChannels.isEmpty())").contains("if (liveAccessFor(channel) == null) return false"))
        assertEquals(2, Regex("""liveAccessFor\(ch\) \?: return@launch""").findAll(vm).count()) // both catch-up starts
        assertTrue("external player", vm.substringAfter("fun playExternal(channel: ChannelEntity) {").substringBefore("externalPlayerLauncher.launch(").contains("liveAccessFor(channel) ?: return@launch"))
        assertTrue(vm.substringAfter("private fun startOnExoStalker(").substringBefore("previewEngine.releaseDecoderForUhd()").contains("if (liveAccessFor(channel) == null) return@launch"))
        assertTrue(vm.substringAfter("private suspend fun fallbackToMpv(").substringBefore("player.play(url").contains("if (isStalker && liveAccessFor(channel) == null) return"))
        assertFalse("no start is left on the Kids rule alone", vm.contains("AdultCategoryClassifier.allows(pid, channel.categoryId") || vm.contains("AdultCategoryClassifier.allows(pid, ch.categoryId"))
    }
}
