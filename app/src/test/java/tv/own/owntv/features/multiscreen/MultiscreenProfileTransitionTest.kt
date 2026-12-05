package tv.own.owntv.features.multiscreen

import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import androidx.paging.PagingSource
import androidx.paging.PagingState
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import tv.own.owntv.player.SurroundMode

/**
 * BUG-001 (Phase 10M): while a profile switch is under way, Multiscreen allows nothing until the NEW profile's own
 * rules are loaded. Before, the previous profile's rules stayed in force until the new profile's playlist query
 * returned, so a Kids profile could add a channel only the parent may watch, and kept the parent's tiles playing.
 *
 * BEHAVIOURAL: the real [MultiscreenViewModel], [MultiscreenStore] and [MultiscreenState]. Each profile's playlist
 * query answers only when the test says so, and time is virtual: [settle] runs all the work that is ready, so nothing
 * here waits or depends on timing. Shared code, no brand flag: this suite runs for every brand.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
class MultiscreenProfileTransitionTest {

    private companion object {
        const val PARENT = 1L
        const val KIDS = 2L
        const val KIDS_B = 3L
    }

    private val news = CategoryEntity(id = 1, sourceId = 1, mediaType = MediaType.LIVE, name = "USA | News", remoteId = "n")
    private val adult = CategoryEntity(id = 2, sourceId = 1, mediaType = MediaType.LIVE, name = "XXX | Adults 18+", remoteId = "x")
    private fun ch(id: Long, category: CategoryEntity) =
        ChannelEntity(id = id, sourceId = 1, categoryId = category.id, name = "Ch$id", streamUrl = "http://x.invalid/$id.ts", remoteId = "$id")

    private val news1 = ch(1, news)
    private val news2 = ch(2, news)
    private val news3 = ch(3, news)
    private val adult1 = ch(11, adult)
    private val adult2 = ch(12, adult)
    private val everything = listOf(news1, news2, news3, adult1, adult2)
    private val playlist = SourceEntity(id = 1, name = "Provider", type = SourceType.XTREAM, url = "x")

    private class FakePage(private val rows: List<ChannelEntity>) : PagingSource<Int, ChannelEntity>() {
        override fun getRefreshKey(state: PagingState<Int, ChannelEntity>): Int? = null
        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ChannelEntity> = LoadResult.Page(rows, null, null)
    }

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val collectors = CoroutineScope(SupervisorJob() + dispatcher)
    private fun settle() = scope.runCurrent()

    private val activeProfile = MutableStateFlow(PARENT)

    /** Each profile's playlist query: silent until [answer] or [fail]. */
    private val playlistQueries = listOf(PARENT, KIDS, KIDS_B).associateWith { MutableSharedFlow<Result<List<SourceEntity>>>(replay = 1) }
    private fun answer(profile: Long, sources: List<SourceEntity> = listOf(playlist)) { playlistQueries.getValue(profile).tryEmit(Result.success(sources)) }
    private fun fail(profile: Long, e: Throwable) { playlistQueries.getValue(profile).tryEmit(Result.failure(e)) }

    /** The active-playlist setting (-1 = all playlists), read with each profile's playlists. */
    private val playlistSetting = MutableStateFlow(Result.success(-1L))

    /** Each profile's hidden channels and groups; a test may replace a profile's query. */
    private val customizations = mutableMapOf<Long, Flow<SectionCustomizations>>(
        KIDS_B to flowOf(SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.channel(news1) to "Ch1"))),
    )

    private val store = MultiscreenStore()
    private lateinit var vm: MultiscreenViewModel

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        val settings = mockk<tv.own.owntv.features.settings.data.SettingsRepository>(relaxed = true)
        every { settings.activeProfileId } returns activeProfile
        every { settings.defaultSourceId } returns playlistSetting.map { it.getOrThrow() }
        val sourceDao = mockk<tv.own.owntv.core.database.dao.SourceDao>(relaxed = true)
        every { sourceDao.observeForProfile(any()) } answers { playlistQueries.getValue(firstArg()).map { it.getOrThrow() } }
        val categoryDao = mockk<tv.own.owntv.core.database.dao.CategoryDao>(relaxed = true)
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flowOf(listOf(news, adult))
        val profileDao = mockk<tv.own.owntv.core.database.dao.ProfileDao>(relaxed = true)
        every { profileDao.observeById(any()) } answers {
            val id = firstArg<Long>()
            flowOf(ProfileEntity(id = id, name = "P$id", avatarColor = 0, isKids = id != PARENT))
        }
        val customize = mockk<tv.own.owntv.core.customize.CustomizationStore>(relaxed = true)
        every { customize.observe(any(), MediaType.LIVE) } answers { customizations[firstArg()] ?: flowOf(SectionCustomizations()) }
        val channelDao = mockk<tv.own.owntv.core.database.dao.ChannelDao> {
            every { pagingAllOriginal(any()) } answers { FakePage(everything) }
            every { pagingByCategory(any()) } answers { FakePage(everything.filter { it.categoryId == firstArg<Long>() }) }
            every { searchAll(any(), any()) } answers { FakePage(everything) }
            every { pagingFavoritesForSources(any(), any()) } answers { FakePage(listOf(adult1, news1)) }
            every { pagingHistory(any(), any()) } answers { FakePage(listOf(adult2, news2)) }
        }
        vm = MultiscreenViewModel(
            store = store, channelDao = channelDao, sourceDao = sourceDao, categoryDao = categoryDao,
            settings = settings, favoriteDao = mockk(relaxed = true), profileDao = profileDao, customize = customize,
        )
    }

    private val openGates = mutableListOf<CompletableDeferred<Unit>>()

    @After fun tearDown() {
        openGates.forEach { it.complete(Unit) }
        collectors.cancel()
        vm.viewModelScope.cancel()
        settle()
        Dispatchers.resetMain()
    }

    private fun tiles() = vm.channels.value.map { it.id }
    private fun stored() = store.channels.value.map { it.id }

    /** The parent with a news tile and an adult tile, both playing. */
    private fun parentWithTiles() {
        answer(PARENT); settle()
        assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(news1))
        assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(adult1))
        settle()
        assertEquals(listOf(news1.id, adult1.id), tiles())
    }

    private fun assertNothingAllowed(why: String) {
        assertEquals("$why: tiles", emptyList<Long>(), tiles())
        assertTrue("$why: tile playlists", vm.sources.value.isEmpty())
        val before = stored()
        for (c in everything) {
            assertFalse("$why: mayShow ${c.id}", vm.mayShow(c))
            assertEquals("$why: add ${c.id}", MultiscreenAddResult.NOT_ALLOWED, vm.addChannel(c))
            assertEquals("$why: replace with ${c.id}", MultiscreenAddResult.NOT_ALLOWED, vm.replaceResult(0, c))
            assertFalse("$why: replace with ${c.id}", vm.replaceChannel(0, c))
        }
        vm.setChannels(listOf(adult2, news3))
        assertEquals("$why: nothing was written", before, stored())
    }

    private fun assertKidsRules() {
        assertTrue(listOf(news1, news2, news3).all(vm::mayShow))
        assertTrue(listOf(adult1, adult2).none(vm::mayShow))
        assertTrue("no adult tile", tiles().none { it == adult1.id || it == adult2.id })
    }

    // ---- Parent to Kids ----

    @Test fun `parent to Kids - with the Kids playlists still loading nothing is allowed, then only Kids channels`() {
        parentWithTiles()
        activeProfile.value = KIDS
        settle()
        assertNothingAllowed("Kids playlists loading")

        answer(KIDS); settle()
        assertKidsRules()
        assertEquals("the permitted tile comes back, the adult one is gone", listOf(news1.id), tiles())
        assertEquals(listOf(news1.id), stored())
        assertEquals(MultiscreenAddResult.NOT_ALLOWED, vm.addChannel(adult2))
        assertFalse(vm.replaceChannel(0, adult2))
        assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(news2))
        assertTrue(vm.replaceChannel(1, news3))
        settle()
        assertEquals(listOf(news1.id, news3.id), tiles())
    }

    @Test fun `parent to Kids - the parent's players are released at once, and only a permitted tile plays again`() {
        val players = mutableMapOf<Long, MutableList<ExoPlayer>>()
        val state = MultiscreenState(
            newPlayer = { channel, _, _, _, _ ->
                mockk<ExoPlayer>(relaxed = true) { every { trackSelectionParameters } returns TrackSelectionParameters.DEFAULT }
                    .also { players.getOrPut(channel.id) { mutableListOf() } += it }
            },
            scope = scope,
            mediaItemFor = { _, _ -> mockk<MediaItem>(relaxed = true) },
            isShown = { id -> id in tiles() },
            now = { scope.testScheduler.currentTime },
        )
        // What MultiscreenScreen does with the tiles: release the players that left, build one per tile shown.
        collectors.launch {
            vm.channels.collect { shown ->
                state.releaseUnused(shown.map { it.id }.toSet())
                shown.forEach { c -> vm.sources.value[c.sourceId]?.let { state.getOrCreatePlayer(c, it, SurroundMode.AUTO, true) } }
            }
        }
        parentWithTiles()
        val first = players.mapValues { it.value.single() }
        assertEquals(setOf(news1.id, adult1.id), first.keys)

        activeProfile.value = KIDS
        settle()
        first.values.forEach { player -> verify(exactly = 1) { player.release() } }
        assertTrue("no player left", state.players.isEmpty())

        answer(KIDS); settle()
        assertEquals("the adult channel never got another player", 1, players.getValue(adult1.id).size)
        assertTrue(state.players.keys.none { it == adult1.id })
    }

    // ---- Other switches ----

    @Test fun `Kids to parent - nothing until the parent's rules load, then everything as usual`() {
        activeProfile.value = KIDS
        answer(KIDS); settle()
        assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(news1))
        settle()

        activeProfile.value = PARENT
        settle()
        assertNothingAllowed("parent's playlists loading")

        answer(PARENT); settle()
        assertEquals(listOf(news1.id), tiles())
        assertTrue(everything.all(vm::mayShow))
        assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(adult1))
        assertTrue(vm.replaceChannel(0, adult2))
        assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(news2))
        assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(news3))
        vm.setChannels(listOf(news3, adult1))
        settle()
        assertEquals(listOf(news3.id, adult1.id), tiles())
    }

    @Test fun `Kids to another Kids profile - the first one's rules never apply to the second`() {
        activeProfile.value = KIDS
        answer(KIDS); settle()
        vm.addChannel(news1); vm.addChannel(news2)
        settle()
        assertEquals(listOf(news1.id, news2.id), tiles())

        activeProfile.value = KIDS_B // hides news1
        settle()
        assertNothingAllowed("second Kids profile loading")

        answer(KIDS_B); settle()
        assertEquals(listOf(news2.id), tiles())
        assertFalse(vm.mayShow(news1))
        assertEquals(MultiscreenAddResult.NOT_ALLOWED, vm.addChannel(news1))
        assertEquals(MultiscreenAddResult.NOT_ALLOWED, vm.addChannel(adult1))
    }

    @Test fun `rapid switching - only the profile that is active now can ever allow anything`() {
        parentWithTiles()
        // Seen by the app one after another, with no playlists for the Kids profiles yet.
        for (profile in listOf(KIDS, KIDS_B, KIDS, KIDS_B, KIDS)) {
            activeProfile.value = profile
            settle()
            assertNothingAllowed("profile $profile loading")
        }
        // Too fast for the app to see each step; it ends on Kids.
        for (profile in listOf(PARENT, KIDS_B, PARENT, KIDS)) activeProfile.value = profile
        settle()
        assertNothingAllowed("Kids loading after a burst")

        // A profile that is no longer active finishes loading: still nothing.
        answer(KIDS_B); settle()
        assertNothingAllowed("another profile's playlists arrived")

        answer(KIDS); settle()
        assertKidsRules()
        assertEquals(listOf(news1.id), stored())

        // With every profile loaded, each switch settles on that profile's own rules.
        repeat(3) {
            activeProfile.value = PARENT; settle()
            assertTrue(everything.all(vm::mayShow))
            activeProfile.value = KIDS_B; settle()
            assertFalse(vm.mayShow(news1) || vm.mayShow(adult1))
            activeProfile.value = KIDS; settle()
            assertKidsRules()
        }
    }

    // ---- Stale results ----

    @Test fun `stale result - a slow parent query that cannot be cancelled neither keeps nor restores the parent's rules`() {
        val gate = CompletableDeferred<Unit>().also { openGates += it }
        customizations[PARENT] = flow {
            emit(SectionCustomizations())
            withContext(NonCancellable) { gate.await() } // still running after the switch
            emit(SectionCustomizations(hiddenItems = mapOf("unrelated" to "x")))
        }
        parentWithTiles()

        answer(KIDS) // even with the Kids playlists ready
        activeProfile.value = KIDS
        settle()
        assertNothingAllowed("the parent's query is still running")

        gate.complete(Unit); settle()
        assertKidsRules()
        assertEquals(listOf(news1.id), stored())
    }

    @Test fun `stale result - the parent's playlists arriving after the switch change nothing for Kids`() {
        activeProfile.value = PARENT
        settle() // the parent's query has not answered
        activeProfile.value = KIDS
        settle()
        answer(PARENT); settle()
        assertNothingAllowed("only the parent's playlists arrived")
        answer(KIDS); settle()
        assertKidsRules()
        answer(PARENT, listOf(playlist, playlist.copy(id = 9))); settle()
        assertKidsRules()
    }

    @Test fun `going back to a profile loads its rules again instead of reusing the earlier ones`() {
        parentWithTiles()
        activeProfile.value = KIDS
        settle()
        playlistQueries.getValue(PARENT).resetReplayCache() // this time the parent's query has not answered
        activeProfile.value = PARENT
        settle()
        assertNothingAllowed("parent's playlists loading again")
        answer(PARENT); settle()
        assertTrue(everything.all(vm::mayShow))
        assertEquals("the parent's tiles were never removed", listOf(news1.id, adult1.id), tiles())
    }

    // ---- The picker ----

    /** The picker as the screen shows it: its channels and its folders. */
    private inner class Picker {
        private val presenter = object : PagingDataPresenter<ChannelEntity>(mainContext = dispatcher) {
            override suspend fun presentPagingDataEvent(event: PagingDataEvent<ChannelEntity>) {}
        }
        init {
            collectors.launch { vm.pickerChannels.collectLatest { presenter.collectFrom(it) } }
            collectors.launch { vm.pickerCategories.collect {} }
        }
        fun shown() = presenter.snapshot().items.map { it.id }.toSet()
        fun folders() = vm.pickerCategories.value.mapNotNull { (it.key as? LiveKey.Folder)?.id }
        fun pick(key: LiveKey, query: String = "") {
            vm.setPickerCategory(key); vm.setPickerSearch(query)
            scope.advanceTimeBy(301); settle() // the search debounce, in virtual time
        }
    }

    @Test fun `picker - a slow parent query that cannot be cancelled does not keep the parent's channels or folders listed`() {
        val gate = CompletableDeferred<Unit>().also { openGates += it }
        customizations[PARENT] = flow {
            emit(SectionCustomizations())
            withContext(NonCancellable) { gate.await() }
        }
        answer(PARENT)
        val picker = Picker()
        picker.pick(LiveKey.All)
        assertEquals(everything.map { it.id }.toSet(), picker.shown())
        assertEquals(listOf(news.id, adult.id), picker.folders())

        answer(KIDS) // the Kids playlists are ready; only the parent's query is still running
        activeProfile.value = KIDS; settle()
        assertEquals(emptySet<Long>(), picker.shown())
        assertEquals(emptyList<Long>(), picker.folders())

        gate.complete(Unit); settle()
        assertEquals(setOf(1L, 2L, 3L), picker.shown())
        assertEquals(listOf(news.id), picker.folders())
    }

    @Test fun `picker - every list is empty during the switch and never offers the parent's channels`() {
        val picker = Picker()
        answer(PARENT)

        val lists = listOf(
            Triple(LiveKey.All, "", setOf(1L, 2L, 3L)),
            Triple(LiveKey.All, "Ch", setOf(1L, 2L, 3L)),
            Triple(LiveKey.Favorites, "", setOf(1L)),
            Triple(LiveKey.History, "", setOf(2L)),
            Triple(LiveKey.Folder(adult.id), "", emptySet()),
        )
        answer(KIDS)
        for ((key, query, kidsList) in lists) {
            activeProfile.value = PARENT
            picker.pick(key, query)
            assertTrue("parent $key '$query' lists adult channels", picker.shown().any { it > 10L })

            // A Kids profile whose playlists have not answered, then one whose playlists have.
            activeProfile.value = KIDS_B; settle()
            assertEquals("$key '$query' while loading", emptySet<Long>(), picker.shown())
            assertTrue("no folders while loading", vm.pickerCategories.value.isEmpty())

            activeProfile.value = KIDS; settle()
            assertEquals("$key '$query' for Kids", kidsList, picker.shown())
            assertEquals(listOf(news.id), picker.folders())
        }
    }

    // ---- Playlists that are missing, fail or are cancelled ----

    @Test fun `a failed playlist query allows nothing, and the next switch still works`() {
        parentWithTiles()
        fail(KIDS, java.io.IOException("database busy"))
        activeProfile.value = KIDS; settle()
        assertNothingAllowed("failed query")
        answer(KIDS_B)
        activeProfile.value = KIDS_B; settle()
        assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(news2))
        activeProfile.value = PARENT; settle()
        assertTrue(everything.all(vm::mayShow))
    }

    @Test fun `a cancelled playlist query allows nothing, and the next switch still works`() {
        parentWithTiles()
        fail(KIDS, CancellationException("query cancelled"))
        activeProfile.value = KIDS; settle()
        assertNothingAllowed("cancelled query")
        activeProfile.value = PARENT; settle()
        assertTrue(everything.all(vm::mayShow))
    }

    @Test fun `a playlist query that fails after loading withdraws the rules it had given`() {
        answer(KIDS)
        activeProfile.value = KIDS; settle()
        vm.addChannel(news1); settle()
        fail(KIDS, java.io.IOException("database busy")); settle()
        assertNothingAllowed("failed after loading")
    }

    @Test fun `an active-playlist choice that can no longer be read withdraws what was allowed`() {
        answer(KIDS)
        activeProfile.value = KIDS; settle()
        assertEquals(MultiscreenAddResult.ADDED, vm.addChannel(news1))
        playlistSetting.value = Result.failure(java.io.IOException("settings unreadable")); settle()
        // Only that choice failed; the profile's own rules are still readable.
        assertTrue(listOf(news1, news2, adult1).none(vm::mayShow))
        assertEquals(MultiscreenAddResult.NOT_ALLOWED, vm.addChannel(news2))
        assertEquals("a tile cannot be confirmed either", emptyList<Long>(), tiles())
    }

    @Test fun `a profile with no playlists, or no profile at all, allows nothing`() {
        parentWithTiles()
        answer(KIDS, emptyList())
        activeProfile.value = KIDS; settle()
        assertNothingAllowed("no playlists")
        activeProfile.value = -1L; settle()
        assertNothingAllowed("no profile")
    }
}
