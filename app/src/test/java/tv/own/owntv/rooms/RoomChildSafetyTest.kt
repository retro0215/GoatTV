package tv.own.owntv.rooms

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.content.LiveChannelAccess
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.model.MediaType

/**
 * ROOMS-008: a room's channel was looked up across every playlist on the device, with no profile check,
 * and played. Now every candidate passes the active profile's Live TV rules, a Kids profile never gets an
 * adult channel, hidden channels stay hidden, and unknown rules resolve nothing. Ordinary profiles keep
 * resolving exactly as before.
 */
class RoomChildSafetyTest {

    private val news = CategoryEntity(id = 1, sourceId = 1, mediaType = MediaType.LIVE, name = "USA | News", remoteId = "n")
    private val adult = CategoryEntity(id = 2, sourceId = 1, mediaType = MediaType.LIVE, name = "XXX | Adults", remoteId = "x")

    private fun ch(id: Long, categoryId: Long?, name: String = "Ch$id", sourceId: Long = 1) = ChannelEntity(
        id = id, sourceId = sourceId, categoryId = categoryId, name = name, streamUrl = "http://x/$id.ts", remoteId = "r$id",
    )

    private val newsChannel = ch(1, news.id, "Party Live")
    private val adultChannel = ch(2, adult.id, "Party Live")
    private val foreignChannel = ch(3, 999L, "Other Playlist", sourceId = 5) // a playlist this profile does not use

    private fun access(kids: Boolean, cust: SectionCustomizations = SectionCustomizations()) =
        LiveChannelAccess.of(profileId = 7, isKids = kids, categories = listOf(news, adult), customizations = cust)

    private fun dao(byRemote: Map<String, List<ChannelEntity>> = emptyMap(), byName: Map<String, List<ChannelEntity>> = emptyMap()) =
        mockk<ChannelDao> {
            coEvery { findByRemoteId(any()) } answers { byRemote[firstArg()] ?: emptyList() }
            coEvery { findByEpgChannelId(any()) } returns emptyList()
            coEvery { findByStreamUrl(any()) } returns emptyList()
            coEvery { findByNameCaseInsensitive(any()) } answers { byName[firstArg()] ?: emptyList() }
        }

    private fun ref(remoteId: String? = null, name: String = "Party Live") =
        RoomChannelReference(channelName = name, streamUrl = null, epgChannelId = null, remoteId = remoteId, logoUrl = null)

    private fun resolve(dao: ChannelDao, rules: LiveChannelAccess?, reference: RoomChannelReference) = runBlocking {
        RoomChannelResolver(dao, channelAccess = { rules }).resolve(reference)
    }

    @Test fun `a Kids profile cannot get an adult channel for a room`() {
        val d = dao(byRemote = mapOf("r2" to listOf(adultChannel)))
        assertEquals(ChannelResolutionResult.Restricted, resolve(d, access(kids = true), ref(remoteId = "r2")))
    }

    @Test fun `a Kids profile gets the allowed match when an adult channel shares its name`() {
        val d = dao(byName = mapOf("Party Live" to listOf(adultChannel, newsChannel)))
        assertEquals(ChannelResolutionResult.Resolved(newsChannel), resolve(d, access(kids = true), ref()))
    }

    @Test fun `a Kids profile cannot get a channel from a playlist it does not use`() {
        val d = dao(byRemote = mapOf("r3" to listOf(foreignChannel)))
        assertEquals(ChannelResolutionResult.Restricted, resolve(d, access(kids = true), ref(remoteId = "r3")))
    }

    @Test fun `a hidden channel is not played in a room on any profile`() {
        val d = dao(byRemote = mapOf("r1" to listOf(newsChannel)))
        val cust = SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.channel(newsChannel) to "x"))
        for (kids in listOf(false, true)) {
            assertEquals("kids=$kids", ChannelResolutionResult.Restricted, resolve(d, access(kids, cust), ref(remoteId = "r1")))
        }
    }

    @Test fun `unknown rules resolve nothing and read no channels`() {
        val d = dao(byRemote = mapOf("r1" to listOf(newsChannel)))
        assertEquals(ChannelResolutionResult.Restricted, resolve(d, null, ref(remoteId = "r1")))
        coVerify(exactly = 0) { d.findByRemoteId(any()) }
        coVerify(exactly = 0) { d.findByNameCaseInsensitive(any()) }
    }

    @Test fun `an ordinary profile resolves rooms exactly as before`() {
        assertEquals(ChannelResolutionResult.Resolved(adultChannel), resolve(dao(byRemote = mapOf("r2" to listOf(adultChannel))), access(kids = false), ref(remoteId = "r2")))
        assertEquals(ChannelResolutionResult.Resolved(foreignChannel), resolve(dao(byRemote = mapOf("r3" to listOf(foreignChannel))), access(kids = false), ref(remoteId = "r3")))
        assertEquals(ChannelResolutionResult.Unavailable, resolve(dao(), access(kids = false), ref(remoteId = "missing", name = "Nothing")))
        // Two allowed matches and no way to choose: still ambiguous, as before.
        assertEquals(ChannelResolutionResult.Ambiguous, resolve(dao(byName = mapOf("Party Live" to listOf(adultChannel, newsChannel))), access(kids = false), ref()))
    }

    @Test fun `a room with no channel is still simply unavailable`() {
        assertEquals(ChannelResolutionResult.Unavailable, runBlocking { RoomChannelResolver(dao(), channelAccess = { null }).resolve(null) })
    }
}
