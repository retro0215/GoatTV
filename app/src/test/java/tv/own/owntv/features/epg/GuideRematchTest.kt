package tv.own.owntv.features.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import java.io.File

/**
 * GUIDE-REMATCH-001: after a channel's manual guide match moves it to another guide channel whose programmes
 * are already stored, the cache revision does not change. The Guide grid used to keep drawing the old
 * guide's programmes for that channel (seen on Android 7, 22 Dec 2026) while Live TV showed the new match.
 */
class GuideRematchTest {

    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L

    private fun channel(epgId: String?) =
        ChannelEntity(id = 7, sourceId = 1, name = "Первый канал HD", streamUrl = "s", epgChannelId = epgId)

    private fun prog(id: Long, epgId: String, title: String) =
        EpgProgrammeEntity(id = id, sourceId = 1, epgChannelId = epgId, startMs = now, stopMs = now + hour, title = title)

    @Test fun `a prepared row remembers the guide id it was read for`() {
        val row = GuideNav.prepareRow(channel(" Perviy.RU "), listOf(prog(1, "perviy.ru", "Old")), now, revision = 3)
        assertEquals("perviy.ru", row.guideKey)
        assertEquals("perviy.ru", GuideNav.guideKey(channel("PERVIY.ru")))
        assertNull(GuideNav.guideKey(channel(null)))
    }

    @Test fun `a re-matched channel is re-prepared even when the cache revision is unchanged`() {
        val store = GuideRowStore()
        val before = channel("perviy.ru")
        store.put(GuideNav.prepareRow(before, listOf(prog(1, "perviy.ru", "Первый канал Next")), now, revision = 5))
        assertTrue(store.isCurrent(before, 5))

        val after = before.copy(epgChannelId = "manual.test") // same channel id, new manual match
        assertFalse("the old guide's row must not count as current", store.isCurrent(after, 5))
        assertNull("the old guide's programmes must not be drawn for the new match", store.currentFor(after))

        val fresh = GuideNav.prepareRow(after, listOf(prog(2, "manual.test", "Zeta Guide Only Next")), now, revision = 5)
        store.put(fresh)
        assertTrue(store.isCurrent(after, 5))
        assertSame(fresh, store.currentFor(after))
        assertEquals("Zeta Guide Only Next", store.currentFor(after)!!.programmes.single().title)
    }

    @Test fun `clearing a match back to no guide id also re-prepares`() {
        val store = GuideRowStore()
        val matched = channel("manual.test")
        store.put(GuideNav.prepareRow(matched, listOf(prog(1, "manual.test", "x")), now, revision = 1))
        assertFalse(store.isCurrent(matched.copy(epgChannelId = null), 1))
    }

    @Test fun `a newer cache revision still re-prepares a row with the same guide id`() {
        val store = GuideRowStore()
        val ch = channel("perviy.ru")
        store.put(GuideNav.prepareRow(ch, emptyList(), now, revision = 1))
        assertFalse(store.isCurrent(ch, 2))
    }

    @Test fun `the Guide screen uses the guide-aware checks and re-measures texts for a re-prepared row`() {
        val screen = File("src/main/java/tv/own/owntv/features/epg/EpgScreen.kt").readText()
        assertTrue("val reprepared = !rowStore.isCurrent(ch, cacheRevision)" in screen)
        assertTrue("if (!reprepared && textStore[ch.id]?.key == key) continue" in screen)
        assertTrue("rowStore.currentFor(channel)?.programmes ?: vm.cachedProgrammes(channel).orEmpty()" in screen)
        assertFalse("rowStore.isCurrent(ch.id, cacheRevision)" in screen)
    }
}
