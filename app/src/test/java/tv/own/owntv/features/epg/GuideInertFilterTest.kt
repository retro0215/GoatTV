package tv.own.owntv.features.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.profiles.ProfileTransitionFixture

private typealias ChannelEntityAlias = tv.own.owntv.core.database.entity.ChannelEntity

/**
 * Phase 10O (B4): on the first open nothing of the guide is loaded, so the screen keeps the channels that have a guide
 * key without asking the ViewModel once per channel on the main thread. The rows must be exactly the ones the full
 * filter keeps, on a real Guide ViewModel; once anything is loaded the full filter runs again.
 */
class GuideInertFilterTest : ProfileTransitionFixture() {

    private val keys = listOf(null, "", " ", "  \t", "g", "G", " g ", "other", "日本")
    private val channels by lazy { keys.mapIndexed { i, k -> bbc.copy(id = 100L + i, epgChannelId = k) } }

    @Test fun `with nothing loaded the shortcut keeps exactly the rows the full filter keeps`() {
        val vm = epgVm()
        assertTrue(vm.guideFilterInert())
        val full = GuideNav.visibleChannels(channels, showAll = false) { vm.hasGuideInWindow(it) }
        val shortcut = GuideNav.visibleChannels(channels, showAll = false, noGuideLoadedYet = true) { error("not asked") }
        assertEquals(full, shortcut)
        assertEquals(listOf("g", "G", " g ", "other", "日本"), shortcut.map { it.epgChannelId })
        assertEquals("show all is unaffected", channels, GuideNav.visibleChannels(channels, showAll = true, noGuideLoadedYet = true) { error("not asked") })
    }

    @Test fun `the shortcut is off whenever any part of the guide is held`() {
        val vm = epgVm()
        fun field(name: String) = EpgViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        fun map(name: String) = field(name).get(vm) as MutableMap<String, List<EpgProgrammeEntity>>
        // Mid window move: the window marker is cleared while rows read earlier are still held.
        map("rowCache")["g"] = emptyList()
        assertFalse(vm.guideFilterInert())
        map("rowCache").clear(); assertTrue(vm.guideFilterInert())
        map("shiftedRowCache")["g|30"] = emptyList()
        assertFalse(vm.guideFilterInert())
        map("shiftedRowCache").clear(); assertTrue(vm.guideFilterInert())
        // A window loaded with no programmes at all: every key-less and every key row is known to be empty.
        field("cachedWindow").set(vm, 0L to 1L)
        assertFalse(vm.guideFilterInert())
        assertEquals(emptyList<ChannelEntityAlias>(), GuideNav.visibleChannels(channels, showAll = false) { vm.hasGuideInWindow(it) })
    }

    @Test fun `once the guide has loaded the shortcut is off and the full filter decides`() {
        val vm = epgVm()
        io.mockk.coEvery { epgDao.countForSources(any()) } returns 5
        io.mockk.coEvery { epgDao.programmesInWindowPage(any(), any(), any(), any(), any()) } returns listOf(
            EpgProgrammeEntity(id = 1, sourceId = 1, epgChannelId = "g", startMs = 0, stopMs = Long.MAX_VALUE, title = "Now"),
        )
        answer(PARENT)
        vm.load()
        settleUntil("the load to end") { !vm.state.value.refreshing && !vm.state.value.loading && !vm.guideFilterInert() }
        assertFalse(vm.guideFilterInert())
        val full = GuideNav.visibleChannels(channels, showAll = false) { vm.hasGuideInWindow(it) }
        assertEquals("only the key with programmes in the loaded window", listOf("g", "G", " g "), full.map { it.epgChannelId })
    }
}
