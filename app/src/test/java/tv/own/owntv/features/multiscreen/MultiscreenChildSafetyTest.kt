package tv.own.owntv.features.multiscreen

import androidx.lifecycle.viewModelScope
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.paging.PagingSource
import androidx.paging.PagingState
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.customize.CustomizeKeys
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
 * BUG-001 end to end through the real [MultiscreenViewModel] and [MultiscreenStore]: a Kids profile
 * (profile 2) can neither browse nor play adult channels in Multiscreen — not through All, a folder,
 * search, Favorites or History, not by adding from Live or Sports, and not by keeping tiles chosen on
 * the parent profile (profile 1). Hidden groups and channels stay hidden; the parent keeps everything.
 * Shared code, no brand flag: this suite runs in every brand's unit-test task.
 */
class MultiscreenChildSafetyTest {

    private val news = CategoryEntity(id = 1, sourceId = 1, mediaType = MediaType.LIVE, name = "USA | News", remoteId = "n")
    private val adult = CategoryEntity(id = 2, sourceId = 1, mediaType = MediaType.LIVE, name = "XXX | Adults 18+", remoteId = "x")
    private val sports = CategoryEntity(id = 3, sourceId = 1, mediaType = MediaType.LIVE, name = "Sports", remoteId = "s")

    private fun ch(id: Long, categoryId: Long?) = ChannelEntity(
        id = id, sourceId = 1, categoryId = categoryId, name = "Ch$id", streamUrl = "http://x/$id.ts", remoteId = "$id",
    )

    private val news1 = ch(1, news.id)
    private val news2 = ch(2, news.id)
    private val news3 = ch(3, news.id)
    private val adult1 = ch(11, adult.id)
    private val adult2 = ch(12, adult.id)
    private val sport1 = ch(21, sports.id)
    private val foreign = ch(31, 999L) // a favorite from a playlist that is not active

    private val everything = listOf(news1, news2, news3, adult1, adult2, sport1)

    private class FakeSource(private val rows: List<ChannelEntity>) : PagingSource<Int, ChannelEntity>() {
        override fun getRefreshKey(state: PagingState<Int, ChannelEntity>): Int? = null
        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ChannelEntity> =
            LoadResult.Page(rows, prevKey = null, nextKey = null)
    }

    private val channelDao = mockk<tv.own.owntv.core.database.dao.ChannelDao> {
        every { pagingAllOriginal(any()) } answers { FakeSource(everything) }
        every { pagingByCategory(any()) } answers { FakeSource(everything.filter { it.categoryId == firstArg<Long>() }) }
        every { searchAll(any(), any()) } answers { FakeSource(everything) } // "Ch" matches every channel
        every { pagingFavoritesForSources(any(), any()) } answers { FakeSource(listOf(adult1, news1, foreign)) }
        every { pagingHistory(any(), any()) } answers { FakeSource(listOf(adult2, news2)) }
    }

    private val activeProfile = MutableStateFlow(1L)
    private val customizations = mapOf(1L to MutableStateFlow(SectionCustomizations()), 2L to MutableStateFlow(SectionCustomizations()))
    private val store = MultiscreenStore()
    private lateinit var main: ExecutorCoroutineDispatcher
    private lateinit var vm: MultiscreenViewModel
    private val collectors = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before fun setUp() {
        main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        val settings = mockk<tv.own.owntv.features.settings.data.SettingsRepository>(relaxed = true)
        every { settings.activeProfileId } returns activeProfile
        every { settings.defaultSourceId } returns flowOf(-1L)
        val source = SourceEntity(id = 1, name = "Provider", type = SourceType.XTREAM, url = "x")
        val sourceDao = mockk<tv.own.owntv.core.database.dao.SourceDao>(relaxed = true)
        every { sourceDao.observeForProfile(any()) } returns flowOf(listOf(source))
        val categoryDao = mockk<tv.own.owntv.core.database.dao.CategoryDao>(relaxed = true)
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flowOf(listOf(news, adult, sports))
        val profileDao = mockk<tv.own.owntv.core.database.dao.ProfileDao>(relaxed = true)
        every { profileDao.observeById(1L) } returns flowOf(ProfileEntity(id = 1, name = "Parent", avatarColor = 0, isKids = false))
        every { profileDao.observeById(2L) } returns flowOf(ProfileEntity(id = 2, name = "Kids", avatarColor = 0, isKids = true))
        val customize = mockk<tv.own.owntv.core.customize.CustomizationStore>(relaxed = true)
        every { customize.observe(any(), MediaType.LIVE) } answers {
            when (val pid = firstArg<Long>()) {
                4L -> kotlinx.coroutines.flow.flow { throw java.io.IOException("customizations unreadable") }
                else -> customizations[pid] ?: flowOf(SectionCustomizations())
            }
        }
        every { profileDao.observeById(4L) } returns flowOf(ProfileEntity(id = 4, name = "Broken", avatarColor = 0, isKids = false))
        vm = MultiscreenViewModel(
            store = store, channelDao = channelDao, sourceDao = sourceDao, categoryDao = categoryDao,
            settings = settings, favoriteDao = mockk(relaxed = true), profileDao = profileDao, customize = customize,
        )
    }

    @After fun tearDown() {
        // Stop everything this test started before Main is reset: the ViewModel's own coroutines run on
        // [main] and would otherwise touch Dispatchers.Main after reset, failing whichever test runs next.
        runBlocking {
            collectors.coroutineContext[Job]!!.cancelAndJoin()
            vm.viewModelScope.coroutineContext[Job]!!.cancelAndJoin()
        }
        Dispatchers.resetMain()
        main.close()
    }

    // ---- helpers ----

    private suspend fun eventually(what: String, check: () -> Boolean) {
        runCatching { withTimeout(5_000) { while (!check()) delay(10) } }
            .onFailure { throw AssertionError("timed out waiting for: $what") }
    }

    private fun ids(list: List<ChannelEntity>) = list.map { it.id }.toSet()

    /** The picker list on screen for [key] / [query], as LazyPagingItems would show it. */
    private suspend fun pickerShows(key: LiveKey, query: String = ""): Set<Long> {
        vm.setPickerCategory(key)
        vm.setPickerSearch(query)
        val presenter = object : PagingDataPresenter<ChannelEntity>(mainContext = Dispatchers.Default) {
            override suspend fun presentPagingDataEvent(event: PagingDataEvent<ChannelEntity>) {}
        }
        val job: Job = collectors.launch { vm.pickerChannels.collectLatest { presenter.collectFrom(it) } }
        // Search is debounced 300 ms; give the newest pager time to replace the previous selection's.
        delay(700)
        eventually("picker loaded for $key '$query'") { presenter.snapshot().items.isNotEmpty() }
        val shown = presenter.snapshot().items.map { it.id }.toSet()
        job.cancelAndJoin()
        return shown
    }

    /**
     * Waits until the rules in force are [profileId]'s own. `mayShow(news1)` and the active profile id are not enough:
     * the id changes first, while the previous profile's rules still answer, so the wait could end there and the test
     * then ran in the fail-closed gap that follows (rules null, everything NOT_ALLOWED). The adult channel tells the
     * two rule sets apart, and all three are read in one step on the ViewModel's own thread, where they change.
     */
    private suspend fun rulesLoadedFor(profileId: Long) {
        val kids = profileId == 2L
        eventually("rules for profile $profileId") {
            var loaded = false
            onMain { loaded = vm.activeProfileId.value == profileId && vm.mayShow(news1) && vm.mayShow(adult1) == !kids }
            loaded
        }
    }

    private suspend fun switchTo(profileId: Long) {
        activeProfile.value = profileId
        rulesLoadedFor(profileId)
    }

    private fun onMain(block: () -> Unit) = runBlocking(main) { block() }

    // ---- Kids: browse ----

    @Test fun `Kids picker shows no adult folder and no adult channel in All, a folder, search, Favorites or History`() = runBlocking {
        switchTo(2L)
        collectors.launch { vm.pickerCategories.collect {} } // the rail is shown while the picker is open
        eventually("folders listed") { vm.pickerCategories.value.size == 3 + 2 } // Favorites, History, All + 2 folders
        val folders = vm.pickerCategories.value.mapNotNull { (it.key as? LiveKey.Folder)?.id }
        assertEquals(listOf(news.id, sports.id), folders)

        assertEquals(setOf(1L, 2L, 3L, 21L), pickerShows(LiveKey.All))
        assertEquals(setOf(1L, 2L, 3L, 21L), pickerShows(LiveKey.All, "Ch"))
        assertEquals(setOf(1L), pickerShows(LiveKey.Favorites))          // adult and unclassifiable favorites refused
        assertEquals(setOf(2L), pickerShows(LiveKey.History))            // adult past watch refused
        assertEquals(setOf(1L, 2L, 3L), pickerShows(LiveKey.Folder(news.id)))
    }

    @Test fun `Kids picker on the adult folder id itself lists nothing`() = runBlocking {
        switchTo(2L)
        vm.setPickerCategory(LiveKey.Folder(adult.id))
        val presenter = object : PagingDataPresenter<ChannelEntity>(mainContext = Dispatchers.Default) {
            override suspend fun presentPagingDataEvent(event: PagingDataEvent<ChannelEntity>) {}
        }
        val job = collectors.launch { vm.pickerChannels.collectLatest { presenter.collectFrom(it) } }
        delay(700)
        assertTrue(presenter.snapshot().items.isEmpty())
        job.cancelAndJoin()
    }

    // ---- Kids: play ----

    @Test fun `Kids cannot add or replace with an adult channel - from the picker, Live or Sports`() = runBlocking {
        switchTo(2L)
        onMain {
            assertEquals(MultiscreenAddResult.NOT_ALLOWED, vm.addChannel(adult1))
            assertEquals(MultiscreenAddResult.NOT_ALLOWED, vm.addChannel(foreign))
            assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(news1))
            assertEquals(false, vm.replaceChannel(0, adult2))
        }
        assertEquals(listOf(news1.id), store.channels.value.map { it.id })
        eventually("tiles") { ids(vm.channels.value) == setOf(news1.id) }
    }

    @Test fun `a channel that reaches the store another way is never played and is removed`() = runBlocking {
        switchTo(2L)
        onMain { store.addChannel(news1); store.addChannel(adult1) } // any path that bypasses the ViewModel check
        eventually("adult tile pruned") { store.channels.value.map { it.id } == listOf(news1.id) }
        assertEquals(setOf(news1.id), ids(vm.channels.value))
    }

    @Test fun `restoring a tile order cannot bring back a refused channel`() = runBlocking {
        switchTo(2L)
        // setChannels also needs the active profile id itself to have caught up (it ignores a reorder until then).
        eventually("Kids rules in force") { !vm.mayShow(adult1) && vm.activeProfileId.value == 2L }
        onMain { vm.setChannels(listOf(news1, adult1, news2)) }
        assertEquals(listOf(news1.id, news2.id), store.channels.value.map { it.id })
    }

    // ---- Profile switching ----

    @Test fun `a reorder while the profile's rules are unknown or stale changes nothing`() = runBlocking {
        rulesLoadedFor(1L)
        onMain { vm.addChannel(news1) }
        eventually("tile") { store.channels.value.isNotEmpty() }
        activeProfile.value = 3L // rules for this profile never arrive
        eventually("profile 3 active") { vm.activeProfileId.value == 3L }
        onMain { vm.setChannels(listOf(adult1, news2)) }
        assertTrue(store.channels.value.none { it.id == adult1.id })
    }

    @Test fun `tiles chosen on the parent profile do not keep playing on the Kids profile`() = runBlocking {
        rulesLoadedFor(1L)
        onMain {
            assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(news1))
            assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(adult1))
            assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(sport1))
        }
        eventually("parent tiles") { ids(vm.channels.value) == setOf(news1.id, adult1.id, sport1.id) }

        activeProfile.value = 2L
        eventually("Kids tiles") { ids(vm.channels.value) == setOf(news1.id, sport1.id) }
        eventually("store pruned") { store.channels.value.none { it.id == adult1.id } }
    }

    @Test fun `while a profile's rules are loading nothing is shown or accepted`() = runBlocking {
        rulesLoadedFor(1L)
        onMain { vm.addChannel(news1) }
        eventually("tile") { vm.channels.value.isNotEmpty() }
        // A profile whose row has not arrived yet: its rules cannot be known.
        activeProfile.value = 3L
        eventually("no tiles") { vm.channels.value.isEmpty() }
        onMain { assertEquals(MultiscreenAddResult.NOT_ALLOWED, vm.addChannel(news2)) }
    }

    @Test fun `rules that cannot be read fail closed instead of keeping the previous profile's`() = runBlocking {
        rulesLoadedFor(1L)
        onMain { vm.addChannel(adult1) }
        eventually("tile") { vm.channels.value.isNotEmpty() }
        activeProfile.value = 4L
        eventually("no tiles") { vm.channels.value.isEmpty() }
        onMain { assertEquals(MultiscreenAddResult.NOT_ALLOWED, vm.addChannel(news1)) }
        // And the next profile switch still works.
        switchTo(1L)
        onMain { assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(news1)) }
    }

    // ---- Hidden groups and channels (every profile) ----

    @Test fun `hiding a group or channel removes it from the picker and from the tiles`() = runBlocking {
        rulesLoadedFor(1L)
        onMain { vm.addChannel(sport1); vm.addChannel(news1) }
        eventually("tiles") { vm.channels.value.size == 2 }

        customizations.getValue(1L).value = SectionCustomizations(
            hiddenCategories = setOf(CustomizeKeys.category(sports)),
            hiddenItems = mapOf(CustomizeKeys.channel(news2) to "Ch2"),
        )
        eventually("hidden group's tile removed") { ids(vm.channels.value) == setOf(news1.id) }
        assertEquals(setOf(1L, 3L, 11L, 12L), pickerShows(LiveKey.All))
        assertEquals(setOf(1L, 3L, 11L, 12L), pickerShows(LiveKey.All, "Ch"))
        onMain { assertEquals(MultiscreenAddResult.NOT_ALLOWED, vm.addChannel(news2)) }
    }

    // ---- Ordinary profiles keep working ----

    @Test fun `the parent profile still browses and plays everything, in every layout`() = runBlocking {
        rulesLoadedFor(1L)
        assertEquals(everything.map { it.id }.toSet(), pickerShows(LiveKey.All))
        assertEquals(setOf(11L, 1L, 31L), pickerShows(LiveKey.Favorites))
        assertEquals(setOf(12L, 2L), pickerShows(LiveKey.History))
        assertEquals(setOf(11L, 12L), pickerShows(LiveKey.Folder(adult.id)))

        val four = listOf(news1, adult1, sport1, news2)
        four.forEachIndexed { i, c ->
            onMain { assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(c)) }
            eventually("${i + 1} tiles") { vm.channels.value.map { it.id } == four.take(i + 1).map { it.id } }
            assertTrue(MultiscreenLayout.MAX_TILES >= i + 1)
        }
        onMain { assertEquals(MultiscreenAddResult.FULL, vm.addChannel(news3)) }
        onMain { assertEquals(true, vm.replaceChannel(1, adult2)) }
        eventually("replaced") { vm.channels.value.map { it.id } == listOf(news1.id, adult2.id, sport1.id, news2.id) }
    }
}
