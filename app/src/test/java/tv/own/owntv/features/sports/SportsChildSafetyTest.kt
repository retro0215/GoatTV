package tv.own.owntv.features.sports

import io.mockk.coEvery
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import androidx.lifecycle.viewModelScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.content.LiveChannelAccess
import tv.own.owntv.core.content.LiveChannelAccessReader
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.features.sports.live.RejectReason
import tv.own.owntv.features.sports.live.SportsChannelLookup
import tv.own.owntv.features.sports.live.SportsChannelRef
import tv.own.owntv.features.sports.live.SportsChannelResolver
import java.util.concurrent.Executors

/**
 * BUG-025: Sports offered every live channel to every profile. The channel rows read all live categories,
 * and the event-channel resolver (behind Watch, Select Channel, preview, event video and the event
 * Multiscreen add) verified only the source and identity. Both now apply the active profile's Live TV
 * rules: no adult channel on a Kids profile, no hidden group or channel on any profile, nothing at all
 * while the rules are unknown. Ordinary profiles keep every channel they had.
 */
class SportsChildSafetyTest {

    private val xtream = SourceEntity(id = 1, name = "Provider", type = SourceType.XTREAM, url = "x")
    private val sportsCat = CategoryEntity(id = 1, sourceId = 1, mediaType = MediaType.LIVE, name = "USA | NFL", remoteId = "s")
    private val ppvAdult = CategoryEntity(id = 2, sourceId = 1, mediaType = MediaType.LIVE, name = "PPV | XXX Adults", remoteId = "x")
    private val nbaCat = CategoryEntity(id = 3, sourceId = 1, mediaType = MediaType.LIVE, name = "NBA", remoteId = "n")
    private val categories = listOf(sportsCat, ppvAdult, nbaCat)

    private fun ch(id: Long, categoryId: Long, name: String) = ChannelEntity(
        id = id, sourceId = 1, categoryId = categoryId, name = name, streamUrl = "http://x/$id.ts", remoteId = "$id",
        epgChannelId = "$name.us",
    )

    private val espn = ch(1, sportsCat.id, "ESPN")
    private val adultPpv = ch(2, ppvAdult.id, "XXX PPV 1")
    private val nbaTv = ch(3, nbaCat.id, "NBA TV")

    private fun ref(local: ChannelEntity) = SportsChannelRef("sch_${local.remoteId}", local.remoteId!!, local.epgChannelId, local.name, null, null, null, 95, "event_channel")

    private fun access(kids: Boolean, cust: SectionCustomizations = SectionCustomizations()) =
        LiveChannelAccess.of(profileId = 7, isKids = kids, categories = categories, customizations = cust)

    /** The production resolver over a fake local table; records every channel lookup. */
    private class Lookup(val rules: LiveChannelAccess?, channels: List<ChannelEntity>) : SportsChannelLookup {
        private val byRemote = channels.associateBy { it.remoteId }
        val lookups = mutableListOf<String>()
        override suspend fun activeSource() = SourceEntity(id = 1, name = "Provider", type = SourceType.XTREAM, url = "x")
        override suspend fun findByRemote(sourceId: Long, remoteId: String): ChannelEntity? { lookups += remoteId; return byRemote[remoteId] }
        override suspend fun channelAccess() = rules
        override suspend fun isActiveProfile(profileId: Long) = true
    }

    private fun resolve(rules: LiveChannelAccess?, vararg offered: ChannelEntity) = runBlocking {
        val lookup = Lookup(rules, listOf(espn, adultPpv, nbaTv))
        SportsChannelResolver(lookup).resolve(offered.map(::ref)) to lookup
    }

    // ---- Event channels: Watch, Select Channel, preview, event video, event Multiscreen ----

    @Test fun `a Kids profile is never offered an adult event channel`() {
        val (r, _) = resolve(access(kids = true), espn, adultPpv)
        assertEquals(listOf(espn.id), r.accepted.map { it.channel.id })
        assertEquals(listOf(RejectReason.RESTRICTED), r.rejected.map { it.reason })
    }

    @Test fun `hidden channels and hidden groups are refused on every profile`() {
        val cust = SectionCustomizations(
            hiddenCategories = setOf(CustomizeKeys.category(nbaCat)),
            hiddenItems = mapOf(CustomizeKeys.channel(espn) to "ESPN"),
        )
        for (kids in listOf(false, true)) {
            val (r, _) = resolve(access(kids, cust), espn, nbaTv)
            assertTrue("kids=$kids", r.accepted.isEmpty())
            assertEquals("kids=$kids", listOf(RejectReason.RESTRICTED, RejectReason.RESTRICTED), r.rejected.map { it.reason })
        }
    }

    @Test fun `an ordinary profile keeps every event channel, in backend order`() {
        val (r, _) = resolve(access(kids = false), adultPpv, espn, nbaTv)
        assertEquals(listOf(adultPpv.id, espn.id, nbaTv.id), r.accepted.map { it.channel.id })
        assertTrue(r.rejected.isEmpty())
    }

    @Test fun `unknown rules offer nothing and make no channel lookups`() {
        val (r, lookup) = resolve(null, espn, nbaTv)
        assertTrue(r.accepted.isEmpty())
        assertEquals(listOf(RejectReason.RESTRICTED, RejectReason.RESTRICTED), r.rejected.map { it.reason })
        assertTrue("no lookups when the profile's rules are unknown", lookup.lookups.isEmpty())
    }

    @Test fun `the access check adds no lookups for an allowed profile`() {
        val (_, lookup) = resolve(access(kids = true), espn, adultPpv, nbaTv)
        assertEquals(listOf("1", "2", "3"), lookup.lookups) // one lookup per offered channel, as before
    }

    // ---- Channel rows and play-time checks (SportsViewModel) ----

    private lateinit var main: ExecutorCoroutineDispatcher
    private val rules = MutableStateFlow<LiveChannelAccess?>(null)
    private lateinit var vm: SportsViewModel

    @Before fun setUp() {
        main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        val settings = mockk<tv.own.owntv.features.settings.data.SettingsRepository>(relaxed = true)
        every { settings.activeProfileId } returns flowOf(7L)
        every { settings.defaultSourceId } returns flowOf(-1L)
        val sourceRepository = mockk<tv.own.owntv.core.repository.SourceRepository>(relaxed = true)
        every { sourceRepository.observeSources(7L) } returns flowOf(listOf(xtream))
        val categoryDao = mockk<tv.own.owntv.core.database.dao.CategoryDao>(relaxed = true)
        every { categoryDao.observe(any(), MediaType.LIVE) } returns flowOf(categories)
        val channelDao = mockk<tv.own.owntv.core.database.dao.ChannelDao>(relaxed = true)
        coEvery { channelDao.getChannelsByCategory(sportsCat.id, any()) } returns listOf(espn)
        coEvery { channelDao.getChannelsByCategory(ppvAdult.id, any()) } returns listOf(adultPpv)
        coEvery { channelDao.getChannelsByCategory(nbaCat.id, any()) } returns listOf(nbaTv)
        val reader = mockk<LiveChannelAccessReader> { every { state } returns rules }
        vm = SportsViewModel(categoryDao, channelDao, sourceRepository, settings, reader)
    }

    @After fun tearDown() {
        runBlocking { vm.viewModelScope.coroutineContext[Job]!!.cancelAndJoin() }
        Dispatchers.resetMain()
        main.close()
    }

    private suspend fun eventually(what: String, check: () -> Boolean) {
        runCatching { withTimeout(5_000) { while (!check()) delay(10) } }
            .onFailure { throw AssertionError("timed out waiting for: $what (rows=${vm.sportsSections.value})") }
    }

    private fun rowChannels() = vm.sportsSections.value.flatMap { it.channels }.map { it.id }.toSet()

    private fun withRows(block: suspend () -> Unit) = runBlocking {
        val job = launch(Dispatchers.Default) { vm.sportsSections.collect {} } // the Sports screen on display
        try { block() } finally { job.cancelAndJoin() }
    }

    @Test fun `Kids rows leave out the adult PPV group, and adult channels cannot be played`() = withRows {
        rules.value = access(kids = true)
        eventually("Kids rows") { rowChannels() == setOf(espn.id, nbaTv.id) }
        assertFalse(vm.mayPlay(adultPpv))
        assertTrue(vm.mayPlay(espn))
    }

    @Test fun `rows are empty and nothing plays while the rules are unknown`() = withRows {
        rules.value = access(kids = false)
        eventually("rows") { rowChannels().isNotEmpty() }
        rules.value = null // e.g. a profile switch in progress
        eventually("rows cleared") { vm.sportsSections.value.isEmpty() }
        assertFalse(vm.mayPlay(espn))
    }

    @Test fun `switching to Kids drops adult rows and play rights at once`() = withRows {
        rules.value = access(kids = false)
        eventually("parent rows") { rowChannels() == setOf(espn.id, adultPpv.id, nbaTv.id) }
        assertTrue(vm.mayPlay(adultPpv))
        rules.value = access(kids = true)
        eventually("Kids rows") { rowChannels() == setOf(espn.id, nbaTv.id) }
        assertFalse(vm.mayPlay(adultPpv))
    }

    @Test fun `hidden channels and groups leave the rows on an ordinary profile`() = withRows {
        rules.value = access(
            kids = false,
            cust = SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(nbaCat)), hiddenItems = mapOf(CustomizeKeys.channel(adultPpv) to "x")),
        )
        eventually("rows") { rowChannels() == setOf(espn.id) }
        assertFalse(vm.mayPlay(nbaTv))
        assertFalse(vm.mayPlay(adultPpv))
    }

    @Test fun `an ordinary profile keeps every Sports row`() = withRows {
        rules.value = access(kids = false)
        eventually("rows") { rowChannels() == setOf(espn.id, adultPpv.id, nbaTv.id) }
        assertEquals(setOf(SportsSection.PPV_SPECIAL), vm.sportsSections.value.filter { s -> s.channels.any { it.id == adultPpv.id } }.map { it.section }.toSet())
    }
}
