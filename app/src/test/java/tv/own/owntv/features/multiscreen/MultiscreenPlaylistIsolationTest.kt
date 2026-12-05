package tv.own.owntv.features.multiscreen

import androidx.lifecycle.viewModelScope
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.paging.PagingSource
import androidx.paging.PagingState
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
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
import tv.own.owntv.features.live.LiveKey
import java.util.concurrent.Executors

/**
 * BUG-029 (Phase 10A): the Multiscreen picker's Favorites lists only the active playlist selection's
 * favorites (all of the profile's playlists with All Playlists), tiles are only added or replaced from that
 * selection, and a tile never stays under a profile that does not own its playlist. No favorite is deleted.
 * Profile 1 owns playlists 1 and 2; profile 3 owns playlist 3. Synthetic data only.
 */
class MultiscreenPlaylistIsolationTest {

    private val cat1 = CategoryEntity(id = 1, sourceId = 1, mediaType = MediaType.LIVE, name = "News", remoteId = "n1")
    private val cat2 = CategoryEntity(id = 2, sourceId = 2, mediaType = MediaType.LIVE, name = "News", remoteId = "n2")
    private val cat3 = CategoryEntity(id = 3, sourceId = 3, mediaType = MediaType.LIVE, name = "News", remoteId = "n3")

    private fun ch(id: Long, source: Long) = ChannelEntity(
        id = id, sourceId = source, categoryId = source, name = "Ch$id", streamUrl = "http://example.invalid/$id.ts", remoteId = "$id",
    )

    private val fav1 = ch(1, 1)   // a favorite in playlist 1
    private val fav2 = ch(2, 2)   // a favorite in playlist 2
    private val other1 = ch(5, 1)
    private val other2 = ch(6, 2)
    private val foreign = ch(9, 3) // playlist 3 belongs to profile 3
    private val profile1Favorites = listOf(fav1, fav2)

    private class FakeSource(private val rows: List<ChannelEntity>) : PagingSource<Int, ChannelEntity>() {
        override fun getRefreshKey(state: PagingState<Int, ChannelEntity>): Int? = null
        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ChannelEntity> =
            LoadResult.Page(rows, prevKey = null, nextKey = null)
    }

    private val everything = listOf(fav1, fav2, other1, other2, foreign)

    private val channelDao = mockk<tv.own.owntv.core.database.dao.ChannelDao> {
        // The real SQL filters by playlist; the fakes do the same.
        every { pagingFavoritesForSources(any(), any()) } answers {
            val sources = secondArg<List<Long>>()
            FakeSource(if (firstArg<Long>() == 1L) profile1Favorites.filter { it.sourceId in sources } else emptyList())
        }
        // The query the picker used before: every playlist's favorites.
        every { pagingFavorites(any()) } answers { FakeSource(if (firstArg<Long>() == 1L) profile1Favorites else emptyList()) }
        every { pagingAllOriginal(any()) } answers { val s = firstArg<List<Long>>(); FakeSource(everything.filter { it.sourceId in s }) }
        every { pagingHistory(any(), any()) } answers { FakeSource(listOf(fav2, fav1)) } // history from both playlists
        every { pagingByCategory(any()) } answers { FakeSource(everything.filter { it.categoryId == firstArg<Long>() }) }
        every { searchAll(any(), any()) } answers { FakeSource(everything) } // ignores the playlist filter on purpose
    }

    private val activeProfile = MutableStateFlow(1L)
    private val defaultSource = MutableStateFlow(1L)
    private val store = MultiscreenStore()
    private val favoriteDao = mockk<tv.own.owntv.core.database.dao.FavoriteDao>(relaxed = true)
    private lateinit var main: ExecutorCoroutineDispatcher
    private lateinit var vm: MultiscreenViewModel
    private val collectors = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before fun setUp() {
        main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        val settings = mockk<tv.own.owntv.features.settings.data.SettingsRepository>(relaxed = true)
        every { settings.activeProfileId } returns activeProfile
        every { settings.defaultSourceId } returns defaultSource
        val s1 = SourceEntity(id = 1, name = "Playlist A", type = SourceType.XTREAM, url = "x")
        val s2 = SourceEntity(id = 2, name = "Playlist B", type = SourceType.XTREAM, url = "y")
        val s3 = SourceEntity(id = 3, name = "Playlist C", type = SourceType.XTREAM, url = "z")
        val sourceDao = mockk<tv.own.owntv.core.database.dao.SourceDao>(relaxed = true)
        every { sourceDao.observeForProfile(1L) } returns flowOf(listOf(s1, s2))
        every { sourceDao.observeForProfile(3L) } returns flowOf(listOf(s3))
        val categoryDao = mockk<tv.own.owntv.core.database.dao.CategoryDao>(relaxed = true)
        every { categoryDao.observe(any(), MediaType.LIVE) } answers {
            val s = firstArg<List<Long>>(); flowOf(listOf(cat1, cat2, cat3).filter { it.sourceId in s })
        }
        val profileDao = mockk<tv.own.owntv.core.database.dao.ProfileDao>(relaxed = true)
        every { profileDao.observeById(1L) } returns flowOf(ProfileEntity(id = 1, name = "Adult", avatarColor = 0))
        every { profileDao.observeById(3L) } returns flowOf(ProfileEntity(id = 3, name = "Other", avatarColor = 0))
        val customize = mockk<tv.own.owntv.core.customize.CustomizationStore>(relaxed = true)
        every { customize.observe(any(), MediaType.LIVE) } returns flowOf(SectionCustomizations())
        vm = MultiscreenViewModel(
            store = store, channelDao = channelDao, sourceDao = sourceDao, categoryDao = categoryDao,
            settings = settings, favoriteDao = favoriteDao, profileDao = profileDao, customize = customize,
        )
    }

    @After fun tearDown() {
        runBlocking {
            collectors.coroutineContext[Job]!!.cancelAndJoin()
            vm.viewModelScope.coroutineContext[Job]!!.cancelAndJoin()
        }
        Dispatchers.resetMain()
        main.close()
    }

    private suspend fun eventually(what: String, check: () -> Boolean) {
        runCatching { withTimeout(5_000) { while (!check()) delay(10) } }
            .onFailure { throw AssertionError("timed out waiting for: $what") }
    }

    private suspend fun pickerShows(key: LiveKey, query: String = ""): Set<Long> {
        vm.setPickerCategory(key)
        vm.setPickerSearch(query)
        val presenter = object : PagingDataPresenter<ChannelEntity>(mainContext = Dispatchers.Default) {
            override suspend fun presentPagingDataEvent(event: PagingDataEvent<ChannelEntity>) {}
        }
        val job: Job = collectors.launch { vm.pickerChannels.collectLatest { presenter.collectFrom(it) } }
        delay(700)
        eventually("picker loaded for $key '$query'") { presenter.snapshot().items.isNotEmpty() }
        val shown = presenter.snapshot().items.map { it.id }.toSet()
        job.cancelAndJoin()
        return shown
    }

    private suspend fun selected(playlist: Long) {
        defaultSource.value = playlist
        eventually("playlist $playlist active") { vm.mayShow(if (playlist == 2L) other2 else other1) }
    }

    private fun onMain(block: () -> Unit) = runBlocking(main) { block() }

    @Test fun `Favorites lists only the active playlist's favorites`() = runBlocking {
        selected(1L)
        assertEquals(setOf(fav1.id), pickerShows(LiveKey.Favorites))
        selected(2L)
        assertEquals(setOf(fav2.id), pickerShows(LiveKey.Favorites))
    }

    @Test fun `All Playlists lists the favorites of every playlist the profile owns, and no other`() = runBlocking {
        defaultSource.value = -1L
        eventually("all playlists") { vm.mayShow(other1) && vm.mayShow(other2) }
        assertEquals(setOf(fav1.id, fav2.id), pickerShows(LiveKey.Favorites))
        assertFalse(vm.mayShow(foreign))
    }

    @Test fun `History, search and folders are also limited to the active playlist`() = runBlocking {
        selected(1L)
        assertEquals(setOf(fav1.id), pickerShows(LiveKey.History))
        assertEquals(setOf(fav1.id, other1.id), pickerShows(LiveKey.All, "Ch"))
        assertEquals(setOf(fav1.id, other1.id), pickerShows(LiveKey.All))
    }

    @Test fun `a tile cannot be added or replaced from another playlist, whatever path it came by`() = runBlocking {
        selected(1L)
        onMain {
            assertEquals(MultiscreenAddResult.NOT_ALLOWED, vm.addChannel(fav2))   // stale favorite of playlist 2
            assertEquals(MultiscreenAddResult.NOT_ALLOWED, vm.addChannel(foreign)) // another profile's playlist
            assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(fav1))
            assertEquals(false, vm.replaceChannel(0, other2))
            assertEquals(true, vm.replaceChannel(0, other1))
        }
        assertEquals(listOf(other1.id), store.channels.value.map { it.id })
    }

    @Test fun `switching playlists keeps the profile's tiles and every favorite`() = runBlocking {
        defaultSource.value = -1L
        eventually("all playlists") { vm.mayShow(other2) }
        onMain { vm.addChannel(fav1); vm.addChannel(fav2) }
        eventually("two tiles") { vm.channels.value.size == 2 }
        selected(1L)
        delay(200)
        assertEquals("the profile's own tiles stay in all four layouts", listOf(fav1.id, fav2.id), vm.channels.value.map { it.id })
        assertEquals(setOf(fav1.id), pickerShows(LiveKey.Favorites))
        defaultSource.value = -1L
        eventually("all playlists again") { vm.mayShow(other2) }
        assertEquals("the other playlist's favorite was kept", setOf(fav1.id, fav2.id), pickerShows(LiveKey.Favorites))
        coVerify(exactly = 0) { favoriteDao.remove(any(), any(), any()) }
    }

    @Test fun `another profile's tiles never show under this profile`() = runBlocking {
        selected(1L)
        onMain { assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(fav1)) }
        eventually("tile") { vm.channels.value.isNotEmpty() }
        activeProfile.value = 3L
        defaultSource.value = 3L
        eventually("profile 3 rules") { vm.mayShow(foreign) }
        eventually("profile 1's tile gone") { vm.channels.value.isEmpty() && store.channels.value.isEmpty() }
        assertEquals(emptySet<Long>(), runCatching { pickerShowsOrEmpty(LiveKey.Favorites) }.getOrDefault(emptySet()))
        assertTrue(vm.mayShow(foreign))
    }

    private suspend fun pickerShowsOrEmpty(key: LiveKey): Set<Long> {
        vm.setPickerCategory(key)
        val presenter = object : PagingDataPresenter<ChannelEntity>(mainContext = Dispatchers.Default) {
            override suspend fun presentPagingDataEvent(event: PagingDataEvent<ChannelEntity>) {}
        }
        val job: Job = collectors.launch { vm.pickerChannels.collectLatest { presenter.collectFrom(it) } }
        delay(700)
        val shown = presenter.snapshot().items.map { it.id }.toSet()
        job.cancelAndJoin()
        return shown
    }
}
