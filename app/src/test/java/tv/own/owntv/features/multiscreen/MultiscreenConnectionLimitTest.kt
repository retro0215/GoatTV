package tv.own.owntv.features.multiscreen

import androidx.lifecycle.viewModelScope
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import java.util.concurrent.Executors

/**
 * BUG-019: a playlist whose account allows 1 or 2 streams is never asked for more by Multiscreen (adding or replacing
 * says "connection limit" instead of knocking another tile off); an unknown limit (0) changes nothing. BUG-028: every
 * shown tile's playlist is known together with the tile, from the same profile rules. Profile 1 owns playlists 1
 * (limit 1), 2 (limit 2) and 3 (limit unknown). Synthetic data only.
 */
class MultiscreenConnectionLimitTest {

    private val cats = (1L..3L).map { CategoryEntity(id = it, sourceId = it, mediaType = MediaType.LIVE, name = "News $it", remoteId = "n$it") }
    private fun ch(id: Long, source: Long) =
        ChannelEntity(id = id, sourceId = source, categoryId = source, name = "Ch$id", streamUrl = "http://example.invalid/$id.ts", remoteId = "$id")

    private val sources = listOf(
        SourceEntity(id = 1, name = "One stream", type = SourceType.XTREAM, url = "x", maxConnections = 1),
        SourceEntity(id = 2, name = "Two streams", type = SourceType.XTREAM, url = "y", maxConnections = 2, userAgent = "PlaylistAgent/2"),
        SourceEntity(id = 3, name = "Unknown", type = SourceType.M3U, url = "z", maxConnections = 0),
    )
    private val store = MultiscreenStore()
    private val defaultSource = MutableStateFlow(-1L) // All Playlists
    private lateinit var main: ExecutorCoroutineDispatcher
    private lateinit var vm: MultiscreenViewModel

    @Before fun setUp() {
        main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        val settings = mockk<tv.own.owntv.features.settings.data.SettingsRepository>(relaxed = true)
        every { settings.activeProfileId } returns MutableStateFlow(1L)
        every { settings.defaultSourceId } returns defaultSource
        val sourceDao = mockk<tv.own.owntv.core.database.dao.SourceDao>(relaxed = true)
        every { sourceDao.observeForProfile(1L) } returns flowOf(sources)
        val categoryDao = mockk<tv.own.owntv.core.database.dao.CategoryDao>(relaxed = true)
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flowOf(cats)
        val profileDao = mockk<tv.own.owntv.core.database.dao.ProfileDao>(relaxed = true)
        every { profileDao.observeById(1L) } returns flowOf(ProfileEntity(id = 1, name = "Adult", avatarColor = 0))
        val customize = mockk<tv.own.owntv.core.customize.CustomizationStore>(relaxed = true)
        every { customize.observe(any(), MediaType.LIVE) } returns flowOf(SectionCustomizations())
        vm = MultiscreenViewModel(
            store = store, channelDao = mockk(relaxed = true), sourceDao = sourceDao, categoryDao = categoryDao,
            settings = settings, favoriteDao = mockk(relaxed = true), profileDao = profileDao, customize = customize,
        )
        runBlocking { withTimeout(5_000) { while (!vm.mayShow(ch(1, 1)) || !vm.mayShow(ch(30, 3))) delay(10) } }
    }

    @After fun tearDown() {
        runBlocking { vm.viewModelScope.coroutineContext[Job]!!.cancelAndJoin() }
        Dispatchers.resetMain()
        main.close()
    }

    private fun onMain(block: () -> Unit) = runBlocking(main) { block() }

    @Test fun `a one-stream account gets one tile - the second says connection limit, other playlists still add`() = onMain {
        assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(ch(1, 1)))
        assertEquals("the original added it and both failed", MultiscreenAddResult.CONNECTION_LIMIT, vm.addChannel(ch(2, 1)))
        assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(ch(20, 2)))
        assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(ch(21, 2)))
        assertEquals(MultiscreenAddResult.CONNECTION_LIMIT, vm.addChannel(ch(22, 2)))
        assertEquals("unknown limit: only the 4-tile cap", MultiscreenAddResult.ADDED, vm.addChannel(ch(30, 3)))
        assertEquals(MultiscreenAddResult.FULL, vm.addChannel(ch(31, 3)))
        assertEquals("adding a tile already shown opens nothing new", MultiscreenAddResult.ADDED, vm.addChannel(ch(1, 1)))
        assertEquals(listOf(1L, 20L, 21L, 30L), store.channels.value.map { it.id })
    }

    @Test fun `replace - a channel of the same playlist swaps in its slot, one of a full playlist is refused`() = onMain {
        vm.addChannel(ch(1, 1)); vm.addChannel(ch(20, 2)); vm.addChannel(ch(21, 2))
        assertEquals(MultiscreenAddResult.ADDED, vm.replaceResult(0, ch(2, 1)))
        assertTrue(vm.replaceChannel(0, ch(2, 1)))
        assertEquals(MultiscreenAddResult.CONNECTION_LIMIT, vm.replaceResult(0, ch(22, 2)))
        assertFalse(vm.replaceChannel(0, ch(22, 2)))
        assertEquals(listOf(2L, 20L, 21L), store.channels.value.map { it.id })
    }

    @Test fun `BUG-028 - every shown tile's playlist is known with it, User-Agent included`() = runBlocking {
        onMain { vm.addChannel(ch(20, 2)); vm.addChannel(ch(30, 3)) }
        withTimeout(5_000) { while (vm.channels.value.size < 2) delay(10) }
        val known = vm.sources.value
        assertTrue(vm.channels.value.all { it.sourceId in known.keys })
        assertEquals("PlaylistAgent/2", known.getValue(2).userAgent)
    }
}
