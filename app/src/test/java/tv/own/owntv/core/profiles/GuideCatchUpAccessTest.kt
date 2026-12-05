package tv.own.owntv.core.profiles

import io.mockk.coEvery
import io.mockk.every
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.features.epg.EpgMatchSummary
import tv.own.owntv.features.epg.EpgViewModel

/**
 * Phase 10O: the Guide's "Watch from start" in an external player. It asked only the Kids adult rule, while the in-app
 * player asks the full live rule. Nothing can be stopped once another app has the link, so it is checked before the
 * link is asked for and again right before the launch. Each refusal also runs allowed, where the player must open.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GuideCatchUpAccessTest : ProfileTransitionFixture() {

    private val programme = EpgProgrammeEntity(id = 1, sourceId = 1, epgChannelId = "a", startMs = 0, stopMs = 1, title = "Earlier")
    private val link = "http://late.invalid/c"
    private var asked = 0

    @Before fun portal() {
        sourceType = SourceType.STALKER
        coEvery { portal.resolveCatchup(any(), any(), any(), any()) } coAnswers { asked++; link }
    }

    private fun hide(profile: Long, rules: SectionCustomizations) { customizations.value += (profile to MediaType.LIVE) to rules; settle() }

    /** Asks for [channel]'s archive and returns what opened. */
    private fun opened(channel: ChannelEntity, vm: EpgViewModel = epgVm()): List<String> {
        started.clear(); asked = 0
        val job = startedBy(vm) { vm.playCatchupExternal(channel, programme) }
        settleUntil("the start to finish") { job.isCompleted }
        assertEquals("the link is asked for only when it may be opened", started.size, asked)
        return started.toList()
    }

    private val open = listOf("external $link")
    private val refused = emptyList<String>()

    @Test fun `a channel the profile hid is refused`() {
        assertEquals(open, opened(bbc))
        hide(PARENT, SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.channel(bbc) to "BBC")))
        assertEquals(refused, opened(bbc))
        switchTo(KIDS)
        assertEquals("another profile's hidden channels do not count", open, opened(bbc))
    }

    @Test fun `a channel in a category the profile hid is refused`() {
        assertEquals(open, opened(bbc))
        hide(PARENT, SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(news))))
        assertEquals(refused, opened(bbc))
    }

    @Test fun `a channel from a playlist the profile does not have is refused`() {
        assertEquals(refused, opened(foreignCh))
        coEvery { sourceDao.sourceIdsForProfile(PARENT) } returns listOf(1L, 7L)
        assertEquals(open, opened(foreignCh))
    }

    @Test fun `Kids - adult categories and ones that cannot be classified are refused, others open`() {
        assertEquals("the parent's own", open, opened(adultCh))
        switchTo(KIDS)
        assertEquals(open, opened(bbc))
        assertEquals(refused, opened(adultCh))
        val unknown = bbc.copy(categoryId = 99)
        coEvery { channelDao.getById(bbc.id) } returns unknown
        assertEquals("unclassified", refused, opened(unknown))
    }

    @Test fun `the channel is judged as it is stored now, not as the Guide remembers it`() {
        switchTo(KIDS)
        coEvery { channelDao.getById(bbc.id) } returns bbc.copy(categoryId = adultLive.id)
        assertEquals("moved to an adult category since", refused, opened(bbc))
        coEvery { channelDao.getById(bbc.id) } returns null
        assertEquals("removed since", refused, opened(bbc))
        coEvery { channelDao.getById(bbc.id) } returns bbc
        assertEquals(open, opened(bbc))
    }

    @Test fun `a deleted profile, no profile and unreadable rules open nothing`() {
        switchTo(KIDS)
        assertEquals(open, opened(bbc))
        profiles -= KIDS
        assertEquals("deleted", refused, opened(bbc))
        switchTo(-1L)
        assertEquals("none", refused, opened(bbc))
        switchTo(PARENT)
        coEvery { sourceDao.sourceIdsForProfile(any()) } throws java.io.IOException("unreadable")
        assertEquals("unreadable", refused, opened(bbc))
        coEvery { sourceDao.sourceIdsForProfile(any()) } returns listOf(1L)
        val vm = epgVm() // its own list has been read; only the check made for this start fails
        assertEquals(open, opened(bbc, vm))
        every { customize.observe(PARENT, MediaType.LIVE) } returns flow { throw java.io.IOException("unreadable") }
        assertEquals("unreadable", refused, opened(bbc, vm))
    }

    /** Holds the portal's link, makes [change], and returns what opened. */
    private fun openedAfter(channel: ChannelEntity, result: String? = link, change: () -> Unit): List<String> {
        started.clear()
        val slow = gate()
        var waiting = false
        coEvery { portal.resolveCatchup(any(), any(), any(), any()) } coAnswers {
            waiting = true
            withContext(NonCancellable) { slow.await() }
            result ?: throw java.io.IOException("no archive")
        }
        guide = epgVm()
        val job = startedBy(guide) { guide.playCatchupExternal(channel, programme) }
        settleUntil("the portal") { waiting }
        assertEquals(refused, started)
        change()
        slow.complete(Unit)
        settleUntil("the start to finish") { job.isCompleted }
        return started.toList()
    }

    private lateinit var guide: EpgViewModel

    @Test fun `rules that changed while the link was looked up count`() {
        assertEquals(open, openedAfter(bbc) {})
        assertEquals("hidden meanwhile", refused, openedAfter(bbc) {
            hide(PARENT, SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.channel(bbc) to "BBC")))
        })
        hide(PARENT, SectionCustomizations())
        assertEquals("playlist removed from the profile meanwhile", refused, openedAfter(bbc) {
            coEvery { sourceDao.sourceIdsForProfile(PARENT) } returns emptyList()
        })
        coEvery { sourceDao.sourceIdsForProfile(PARENT) } returns listOf(1L)
        switchTo(KIDS)
        assertEquals(open, openedAfter(bbc) {})
        assertEquals("the profile's row went first", refused, openedAfter(bbc) { profiles -= KIDS })
    }

    @Test fun `switching, rapid switching, and away and back open nothing`() {
        assertEquals(open, openedAfter(adultCh) {})
        assertEquals(refused, openedAfter(bbc) { switchTo(KIDS) })
        switchTo(PARENT)
        assertEquals(refused, openedAfter(bbc) { switchTo(KIDS); switchTo(PARENT) })
        assertEquals(refused, openedAfter(bbc) { switchTo(KIDS); switchTo(KIDS_2); switchTo(PARENT) })
    }

    @Test fun `a failed lookup is reported only to the profile that asked`() {
        assertEquals(refused, openedAfter(bbc, result = null) {})
        assertEquals(EpgMatchSummary.CatchupUnavailable, guide.matchSummary.value)
        assertEquals(refused, openedAfter(bbc, result = null) { switchTo(KIDS) })
        assertNull(guide.matchSummary.value)
    }

    @Test fun `the last read before the launch is followed by the profile check`() {
        for (switched in listOf(false, true)) {
            started.clear(); asked = 0
            val slow = gate()
            var waiting = false
            // The very last read is the playlist check that follows the link and the playlist's own row.
            coEvery { sourceDao.sourceIdsForProfile(any()) } coAnswers {
                if (asked > 0 && !waiting) { waiting = true; withContext(NonCancellable) { slow.await() } }
                listOf(1L)
            }
            val vm = epgVm()
            val job = startedBy(vm) { vm.playCatchupExternal(bbc, programme) }
            settleUntil("the last check") { waiting || job.isCompleted }
            assertEquals("checked again after the link", true, waiting)
            if (switched) { switchTo(KIDS); switchTo(PARENT) }
            slow.complete(Unit)
            settleUntil("the start to finish") { job.isCompleted }
            assertEquals("switched=$switched", if (switched) refused else open, started)
        }
    }
}
