package tv.own.owntv.features.sports

import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.content.LiveChannelAccess
import tv.own.owntv.core.content.LiveChannelAccessReader
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.features.multiscreen.MultiscreenAddResult
import tv.own.owntv.features.multiscreen.MultiscreenStore
import tv.own.owntv.features.multiscreen.MultiscreenViewModel
import tv.own.owntv.features.sports.live.RoomSportsChannelLookup
import tv.own.owntv.features.sports.live.SportsChannelRef
import tv.own.owntv.features.sports.live.SportsChannelResolver

/**
 * BUG-025 (Phase 10M): while a profile switch is under way, Sports allows nothing until the NEW profile's own rules and
 * playlists are loaded. Before, the shared rules ([LiveChannelAccessReader.state]) stayed the previous profile's until
 * the new one's playlist query returned, and Sports used them without checking whose they were.
 *
 * BEHAVIOURAL: the real reader, [SportsViewModel] (channel rows, play checks), [SportsChannelResolver] and its
 * production lookup. Each profile's playlist query answers only when the test says so, and time is virtual: [settle]
 * runs all the work that is ready, so nothing here waits or depends on timing. Shared code: runs for every brand.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SportsProfileTransitionTest {

    private companion object {
        const val PARENT = 1L
        const val KIDS = 2L
        const val KIDS_B = 3L
        const val PARENT_B = 4L // another unrestricted profile, with a different playlist
    }

    private val nfl = CategoryEntity(id = 1, sourceId = 1, mediaType = MediaType.LIVE, name = "USA | NFL", remoteId = "s")
    private val adultPpv = CategoryEntity(id = 2, sourceId = 1, mediaType = MediaType.LIVE, name = "PPV | XXX Adults", remoteId = "x")
    private fun ch(id: Long, category: CategoryEntity, name: String) = ChannelEntity(
        id = id, sourceId = 1, categoryId = category.id, name = name, streamUrl = "http://x.invalid/$id.ts", remoteId = "$id", epgChannelId = "$name.us",
    )
    private val espn = ch(1, nfl, "ESPN")
    private val fox = ch(2, nfl, "FOX")
    private val adult = ch(11, adultPpv, "XXX PPV")
    private val everything = listOf(espn, fox, adult)

    private val playlist = SourceEntity(id = 1, name = "Provider", type = SourceType.XTREAM, url = "x")
    private val otherPlaylist = playlist.copy(id = 9, name = "Other")

    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val background = CoroutineScope(SupervisorJob() + dispatcher)
    private fun settle() = scope.runCurrent()

    private val activeProfile = MutableStateFlow(PARENT)
    private val playlistQueries = listOf(PARENT, KIDS, KIDS_B, PARENT_B).associateWith { MutableSharedFlow<Result<List<SourceEntity>>>(replay = 1) }
    private fun answer(profile: Long, vararg sources: SourceEntity = arrayOf(playlist)) { playlistQueries.getValue(profile).tryEmit(Result.success(sources.toList())) }
    private fun fail(profile: Long, e: Throwable) { playlistQueries.getValue(profile).tryEmit(Result.failure(e)) }
    private fun playlistsOf(profile: Long): Flow<List<SourceEntity>> = playlistQueries.getValue(profile).map { it.getOrThrow() }

    private val customizations = mutableMapOf<Long, Flow<SectionCustomizations>>(
        KIDS_B to flowOf(SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.channel(espn) to "ESPN"))),
    )
    private val openGates = mutableListOf<CompletableDeferred<Unit>>()
    private var otherPlaylistCategories: CompletableDeferred<Unit>? = null
    private var lookupGate: CompletableDeferred<Unit>? = null

    private lateinit var reader: LiveChannelAccessReader
    private lateinit var vm: SportsViewModel
    private lateinit var newSportsVm: (LiveChannelAccessReader) -> SportsViewModel
    private lateinit var resolver: SportsChannelResolver
    private lateinit var multiscreen: MultiscreenViewModel
    private val multiscreenStore = MultiscreenStore()

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        val settings = mockk<tv.own.owntv.features.settings.data.SettingsRepository>(relaxed = true)
        every { settings.activeProfileId } returns activeProfile
        every { settings.defaultSourceId } returns flowOf(-1L)
        val sourceDao = mockk<tv.own.owntv.core.database.dao.SourceDao>(relaxed = true)
        every { sourceDao.observeForProfile(any()) } answers { playlistsOf(firstArg()) }
        val sourceRepository = mockk<tv.own.owntv.core.repository.SourceRepository>(relaxed = true)
        every { sourceRepository.observeSources(any()) } answers { playlistsOf(firstArg()) }
        val categoryDao = mockk<tv.own.owntv.core.database.dao.CategoryDao>(relaxed = true)
        every { categoryDao.observe(any(), MediaType.LIVE) } answers {
            val ids = firstArg<List<Long>>()
            val found = flowOf(listOf(nfl, adultPpv).filter { it.sourceId in ids })
            val slow = otherPlaylistCategories
            if (slow != null && otherPlaylist.id in ids) flow { slow.await(); emitAll(found) } else found
        }
        val profileDao = mockk<tv.own.owntv.core.database.dao.ProfileDao>(relaxed = true)
        every { profileDao.observeById(any()) } answers {
            val id = firstArg<Long>()
            flowOf(ProfileEntity(id = id, name = "P$id", avatarColor = 0, isKids = id == KIDS || id == KIDS_B))
        }
        val customize = mockk<tv.own.owntv.core.customize.CustomizationStore>(relaxed = true)
        every { customize.observe(any(), MediaType.LIVE) } answers { customizations[firstArg()] ?: flowOf(SectionCustomizations()) }
        val channelDao = mockk<tv.own.owntv.core.database.dao.ChannelDao>(relaxed = true)
        coEvery { channelDao.getChannelsByCategory(nfl.id, any()) } returns listOf(espn, fox)
        coEvery { channelDao.getChannelsByCategory(adultPpv.id, any()) } returns listOf(adult)
        coEvery { channelDao.findByRemote(any(), any()) } coAnswers {
            val found = everything.firstOrNull { it.sourceId == firstArg<Long>() && it.remoteId == secondArg<String>() }
            // A database read that has already started cannot be cancelled.
            lookupGate?.let { withContext(NonCancellable) { it.await() } }
            found
        }
        reader = LiveChannelAccessReader(settings, sourceDao, categoryDao, profileDao, customize, background)
        newSportsVm = { r ->
            // The rows are built off the main thread (PERF-006); here in virtual time too.
            SportsViewModel(categoryDao, channelDao, sourceRepository, settings, r).also { it.rowsDispatcher = dispatcher }
        }
        vm = newSportsVm(reader)
        resolver = SportsChannelResolver(RoomSportsChannelLookup(sourceRepository, settings, channelDao, reader))
        multiscreen = MultiscreenViewModel(
            store = multiscreenStore, channelDao = channelDao, sourceDao = sourceDao, categoryDao = categoryDao, settings = settings,
            favoriteDao = mockk(relaxed = true), profileDao = profileDao, customize = customize,
        )
        background.launch { vm.sportsSections.collect {} } // the Sports screen on display
        settle()
    }

    @After fun tearDown() {
        openGates.forEach { it.complete(Unit) }
        lookupGate?.complete(Unit)
        background.cancel()
        vm.viewModelScope.cancel()
        multiscreen.viewModelScope.cancel()
        settle()
        Dispatchers.resetMain()
    }

    private fun gate() = CompletableDeferred<Unit>().also { openGates += it }
    private fun assertRows(expected: Set<Long>, why: String = "rows") =
        assertEquals(why, expected, vm.sportsSections.value.flatMap { it.channels }.map { it.id }.toSet())
    private fun switchTo(profile: Long) { activeProfile.value = profile; settle() }
    private fun refs(vararg channels: ChannelEntity) = channels.map {
        SportsChannelRef("sch_${it.remoteId}", it.remoteId!!, it.epgChannelId, it.name, null, null, null, 95, "event_channel")
    }

    private fun parentReady() {
        answer(PARENT); settle()
        assertRows(setOf(1L, 2L, 11L))
        assertTrue(everything.all(vm::mayPlay))
    }

    private fun assertNothingAllowed(why: String) {
        assertRows(emptySet(), "$why: rows")
        for (c in everything) assertFalse("$why: mayPlay ${c.name}", vm.mayPlay(c))
        assertNull("$why: rules shown to the screen", vm.access.value)
        assertNull("$why: shared rules", reader.state.value)
    }

    private fun assertKidsOnly() {
        assertRows(setOf(1L, 2L))
        assertTrue(vm.mayPlay(espn) && vm.mayPlay(fox))
        assertFalse(vm.mayPlay(adult))
        assertEquals(KIDS, vm.access.value?.profileId)
    }

    // ---- Profile switches: rows and play checks ----

    @Test fun `parent to Kids - with the Kids playlists still loading nothing is allowed, then only Kids channels`() {
        parentReady()
        switchTo(KIDS)
        assertNothingAllowed("Kids loading")
        answer(KIDS); settle()
        assertKidsOnly()
    }

    @Test fun `Kids to parent - nothing until the parent's rules load, then everything as usual`() {
        answer(KIDS); switchTo(KIDS)
        assertKidsOnly()
        switchTo(PARENT)
        assertNothingAllowed("parent loading")
        answer(PARENT); settle()
        assertRows(setOf(1L, 2L, 11L))
        assertTrue(everything.all(vm::mayPlay))
    }

    @Test fun `Kids to another Kids profile - the first one's rules never apply to the second`() {
        answer(KIDS); switchTo(KIDS)
        switchTo(KIDS_B) // hides ESPN
        assertNothingAllowed("second Kids profile loading")
        answer(KIDS_B); settle()
        assertRows(setOf(2L))
        assertFalse(vm.mayPlay(espn) || vm.mayPlay(adult))
        assertTrue(vm.mayPlay(fox))
    }

    @Test fun `rapid switching - only the profile that is active now can ever allow anything`() {
        parentReady()
        for (profile in listOf(KIDS, KIDS_B, KIDS, KIDS_B, KIDS)) {
            switchTo(profile)
            assertNothingAllowed("profile $profile loading")
        }
        for (profile in listOf(PARENT, KIDS_B, PARENT, KIDS)) activeProfile.value = profile // too fast to be seen one by one
        settle()
        assertNothingAllowed("Kids loading after a burst")
        answer(KIDS_B); settle()
        assertNothingAllowed("another profile's playlists arrived")
        answer(KIDS); settle()
        assertKidsOnly()
        repeat(3) {
            switchTo(PARENT); assertTrue(everything.all(vm::mayPlay))
            switchTo(KIDS); assertKidsOnly()
        }
    }

    @Test fun `a slow previous-profile query that cannot be cancelled keeps nothing allowed`() {
        val slow = gate()
        customizations[PARENT] = flow { emit(SectionCustomizations()); withContext(NonCancellable) { slow.await() } }
        parentReady()
        answer(KIDS) // even with the Kids playlists ready
        switchTo(KIDS)
        assertNothingAllowed("the parent's query is still running")
        slow.complete(Unit); settle()
        assertKidsOnly()
    }

    @Test fun `a failed or cancelled playlist query allows nothing, and the next switch still works`() {
        for (error in listOf(java.io.IOException("database busy"), CancellationException("query cancelled"))) {
            answer(PARENT); switchTo(PARENT)
            fail(KIDS, error); switchTo(KIDS)
            assertNothingAllowed("$error")
            switchTo(PARENT)
            assertTrue("$error: next switch", everything.all(vm::mayPlay))
            assertRows(setOf(1L, 2L, 11L))
        }
    }

    @Test fun `a playlist query that fails after loading withdraws what it allowed`() {
        answer(KIDS); switchTo(KIDS)
        assertKidsOnly()
        fail(KIDS, java.io.IOException("database busy")); settle()
        assertNothingAllowed("failed after loading")
    }

    @Test fun `no profile, or a profile without playlists, allows nothing`() {
        parentReady()
        playlistQueries.getValue(KIDS).tryEmit(Result.success(emptyList()))
        switchTo(KIDS)
        assertRows(emptySet())
        assertTrue(everything.none(vm::mayPlay))
        switchTo(-1L)
        assertNothingAllowed("no profile")
    }

    @Test fun `another unrestricted profile cannot play a channel from a playlist it does not have`() {
        parentReady()
        answer(PARENT_B, otherPlaylist)
        switchTo(PARENT_B) // its rules hide nothing, but this playlist is not its own
        assertRows(emptySet())
        assertTrue(everything.none(vm::mayPlay))
    }

    @Test fun `Sports checks for itself whose rules it was given`() {
        // A reader that still holds the parent's rules (the real one no longer does): Sports must refuse them itself.
        val parentRules = LiveChannelAccess.of(PARENT, isKids = false, categories = listOf(nfl, adultPpv), customizations = SectionCustomizations())
        val shared = MutableStateFlow<LiveChannelAccess?>(parentRules)
        val sports = newSportsVm(mockk { every { state } returns shared })
        background.launch { sports.sportsSections.collect {} }
        fun rows() = sports.sportsSections.value.flatMap { it.channels }.map { it.id }.toSet()
        answer(PARENT); answer(KIDS); settle()
        assertTrue("they work for the parent", everything.all(sports::mayPlay))
        val parentRows = sports.sportsSections.value
        assertEquals(setOf(1L, 2L, 11L), rows())

        switchTo(KIDS) // the Kids playlists are ready; only the rules are the parent's
        assertTrue(everything.none(sports::mayPlay))
        assertNull(sports.access.value)
        assertEquals(emptySet<Long>(), rows())
        assertTrue("rows kept from the parent's visit", sports.showable(parentRows).isEmpty())

        shared.value = LiveChannelAccess.of(KIDS, isKids = true, categories = listOf(nfl, adultPpv), customizations = SectionCustomizations())
        settle()
        assertEquals(setOf(1L, 2L), rows())
        assertEquals("kept rows, checked for Kids", setOf(1L, 2L), sports.showable(parentRows).flatMap { it.channels }.map { it.id }.toSet())
        sports.viewModelScope.cancel()
    }

    @Test fun `a playlist taken away leaves the rows at once, even while the new rows load`() {
        // The rules stay as they are, so only the playlist check can remove the rows.
        val rules = LiveChannelAccess.of(PARENT, isKids = false, categories = listOf(nfl, adultPpv), customizations = SectionCustomizations())
        val sports = newSportsVm(mockk { every { state } returns MutableStateFlow<LiveChannelAccess?>(rules) })
        background.launch { sports.sportsSections.collect {} }
        fun rows() = sports.sportsSections.value.flatMap { it.channels }.map { it.id }.toSet()
        answer(PARENT); settle()
        assertEquals(setOf(1L, 2L, 11L), rows())

        otherPlaylistCategories = gate()
        answer(PARENT, otherPlaylist); settle() // replaced by another playlist, whose categories have not loaded
        assertEquals(emptySet<Long>(), rows())
        assertTrue(everything.none(sports::mayPlay))
        sports.viewModelScope.cancel()
    }

    // ---- Event channels: Watch, Select Channel, feeds, previews and Multiscreen all resolve here ----

    private fun resolveNow(vararg channels: ChannelEntity): List<Long> {
        val result = background.async { resolver.resolve(refs(*channels)).accepted.map { it.channel.id } }
        settle()
        assertTrue("resolved without waiting", result.isCompleted)
        return result.getCompleted()
    }

    @Test fun `event channels - several feeds, only the permitted ones, in the backend's order`() {
        parentReady()
        assertEquals(listOf(11L, 2L, 1L), resolveNow(adult, fox, espn))
        answer(KIDS); switchTo(KIDS)
        assertEquals(listOf(2L, 1L), resolveNow(adult, fox, espn))
        answer(KIDS_B); switchTo(KIDS_B)
        assertEquals(listOf(2L), resolveNow(adult, fox, espn))
    }

    @Test fun `event channels - while the rules are loading nothing is matched, not even after the wait`() {
        parentReady()
        switchTo(KIDS)
        val result = background.async { resolver.resolve(refs(adult, espn)) }
        settle()
        assertFalse("waits for the Kids rules", result.isCompleted)
        scope.testScheduler.advanceTimeBy(5_001); settle()
        assertTrue(result.getCompleted().accepted.isEmpty())
    }

    @Test fun `event channels - a match started for the parent gives Kids nothing when it finishes late`() {
        parentReady()
        lookupGate = gate()
        val late = background.async { resolver.resolve(refs(adult, espn)) }
        settle()
        assertFalse(late.isCompleted)
        answer(KIDS); switchTo(KIDS)
        lookupGate!!.complete(Unit); settle()
        assertEquals(emptyList<Long>(), late.getCompleted().accepted.map { it.channel.id })
        lookupGate = null
        assertEquals("a new match works for Kids", listOf(1L), resolveNow(adult, espn))
    }

    // ---- Sports to Multiscreen: the real Multiscreen view model decides again ----

    @Test fun `Multiscreen - a channel picked in Sports as the parent is refused during and after the switch to Kids`() {
        parentReady()
        assertEquals(MultiscreenAddResult.ADDED, multiscreen.addChannel(adult))
        settle()
        assertEquals(listOf(11L), multiscreen.channels.value.map { it.id })

        switchTo(KIDS)
        for (c in everything) assertEquals("loading: ${c.name}", MultiscreenAddResult.NOT_ALLOWED, multiscreen.addChannel(c))
        assertTrue("no tile is shown", multiscreen.channels.value.isEmpty())

        answer(KIDS); settle()
        assertEquals(MultiscreenAddResult.NOT_ALLOWED, multiscreen.addChannel(adult))
        assertEquals(MultiscreenAddResult.ADDED, multiscreen.addChannel(espn))
        settle()
        assertEquals(listOf(1L), multiscreen.channels.value.map { it.id })
        assertEquals(listOf(1L), multiscreenStore.channels.value.map { it.id })
    }
}
