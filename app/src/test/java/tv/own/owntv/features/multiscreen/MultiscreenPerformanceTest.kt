package tv.own.owntv.features.multiscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.features.multiscreen.PerformanceMode.Action

/** P2-E: Performance Mode's decisions: drops, channel identity, measured heights, swaps and their undoing. */
class MultiscreenPerformanceTest {
    private fun ch(id: Long, name: String, epg: String? = "espn.us", source: Long = 1) =
        ChannelEntity(id = id, sourceId = source, name = name, streamUrl = "http://example.invalid/$id.ts", epgChannelId = epg)

    // ---- sustained drops ----

    /** 60 fps for [seconds] at [dropShare], sampled every 2.5 s like the health poll. */
    private fun feed(w: TileDropWindow, from: Long, seconds: Int, dropShare: Double, base: Pair<Long, Long> = 0L to 0L): Pair<Long, Long> {
        var (r, d) = base
        var t = from
        repeat(seconds * 2 / 5) {
            t += 2_500
            val frames = 150L
            val dropped = (frames * dropShare).toLong()
            r += frames - dropped; d += dropped
            w.add(t, r, d)
        }
        return r to d
    }

    @Test fun `a tile drawing a third of its frames counts as dropping only after a whole window`() {
        val w = TileDropWindow()
        w.add(0, 0, 0)
        val c = feed(w, 0, 25, 0.67)
        assertFalse("not before 30 s", w.dropping)
        feed(w, 25_000, 10, 0.67, c)
        assertTrue(w.dropping)
    }

    @Test fun `a smooth tile and a brief hiccup never count`() {
        val w = TileDropWindow()
        w.add(0, 0, 0)
        val c = feed(w, 0, 60, 0.02)
        assertFalse(w.dropping)
        val c2 = feed(w, 60_000, 5, 0.9, c) // 5 s of trouble inside a 30 s window: ~15 %
        feed(w, 65_000, 25, 0.0, c2)
        assertFalse(w.dropping)
    }

    @Test fun `dropping stops only once the tile is really smooth again`() {
        val w = TileDropWindow()
        w.add(0, 0, 0)
        var c = feed(w, 0, 35, 0.6)
        assertTrue(w.dropping)
        c = feed(w, 35_000, 35, 0.2, c) // better, not smooth: still dropping (hysteresis)
        assertTrue(w.dropping)
        feed(w, 70_000, 35, 0.02, c)
        assertFalse(w.dropping)
    }

    @Test fun `a new decoder or too few frames start the window again`() {
        val w = TileDropWindow()
        w.add(0, 0, 0)
        feed(w, 0, 35, 0.6)
        assertTrue(w.dropping)
        w.add(90_000, 10, 0) // counters went back: a new decoder
        assertFalse(w.dropping)
        val slow = TileDropWindow()
        slow.add(0, 0, 0)
        slow.add(35_000, 50, 200) // 250 frames in 35 s: too little to judge
        assertFalse(slow.dropping)
    }

    // ---- the same channel ----

    @Test fun `quality words and punctuation do not change the channel`() {
        assertEquals("us espn", PerformanceSiblings.baseName("US: ESPN FHD"))
        assertEquals("us espn", PerformanceSiblings.baseName("US : ESPN"))
        assertEquals("us espn", PerformanceSiblings.baseName("US| ESPN 4K"))
        assertEquals("us espn 2", PerformanceSiblings.baseName("US: ESPN 2 HD"))
        assertEquals("us fox news channel", PerformanceSiblings.baseName("US: FOX News Channel 1080p HEVC"))
    }

    @Test fun `a sibling needs the same playlist, guide id and name`() {
        val fhd = ch(1, "US: ESPN FHD")
        assertTrue(PerformanceSiblings.sameChannel(fhd, ch(2, "US: ESPN")))
        assertTrue(PerformanceSiblings.sameChannel(fhd, ch(3, "US : ESPN 4K", epg = " ESPN.US ")))
        assertFalse("itself", PerformanceSiblings.sameChannel(fhd, fhd))
        assertFalse("another playlist", PerformanceSiblings.sameChannel(fhd, ch(4, "US: ESPN", source = 2)))
        assertFalse("another guide id", PerformanceSiblings.sameChannel(fhd, ch(5, "US: ESPN", epg = "espn2.us")))
        assertFalse("ESPN 2 is another channel", PerformanceSiblings.sameChannel(fhd, ch(6, "US: ESPN 2")))
        assertFalse("same guide id, other feed", PerformanceSiblings.sameChannel(ch(7, "US: FOX 5 New York"), ch(8, "US: FOX 11 Los Angeles", epg = "espn.us").copy(epgChannelId = "espn.us")))
        assertFalse("no guide id: names alone never count", PerformanceSiblings.sameChannel(ch(9, "US: ESPN FHD", epg = null), ch(10, "US: ESPN", epg = null)))
        assertFalse("blank guide id", PerformanceSiblings.sameChannel(ch(11, "US: ESPN FHD", epg = " "), ch(12, "US: ESPN", epg = " ")))
    }

    // ---- choosing a swap ----

    private val fhd = ch(1, "US: ESPN FHD")
    private val sd = ch(2, "US: ESPN")
    private val uhd = ch(3, "US: ESPN 4K")
    private val news = ch(10, "US: CNN FHD", epg = "cnn.us")
    private val newsSd = ch(11, "US: CNN", epg = "cnn.us")
    private fun tile(i: Int, c: ChannelEntity, h: Int?, audible: Boolean = false, fullscreen: Boolean = false) =
        PerformancePlanner.Tile(i, c, h, audible, fullscreen)
    private val family = mapOf(fhd.id to listOf(sd, uhd), sd.id to listOf(fhd, uhd), news.id to listOf(newsSd))
    private fun sibs(c: ChannelEntity) = family[c.id].orEmpty()

    @Test fun `a measured lower version is chosen, never one measured higher`() {
        val heights = mapOf(fhd.id to 1080, sd.id to 720, uhd.id to 2160)
        val s = PerformancePlanner.pick(listOf(tile(0, news, 1080, audible = true), tile(1, fhd, 1080)), ::sibs, heights::get, emptySet())!!
        assertEquals(sd, s.to)
        assertEquals(720, s.toHeight)
        assertFalse(s.trial)
    }

    @Test fun `an unmeasured version is only a trial`() {
        val heights = mapOf(fhd.id to 1080)
        val s = PerformancePlanner.pick(listOf(tile(0, news, 1080, audible = true), tile(1, fhd, 1080)), ::sibs, heights::get, emptySet())!!
        assertTrue(s.trial)
        assertNull(s.toHeight)
    }

    @Test fun `the tile with the sound, a fullscreen tile, an unmeasured or small tile are never swapped`() {
        val heights = mapOf(fhd.id to 1080, sd.id to 720, news.id to 1080, newsSd.id to 540)
        assertNull(PerformancePlanner.pick(listOf(tile(0, fhd, 1080, audible = true)), ::sibs, heights::get, emptySet()))
        assertNull(PerformancePlanner.pick(listOf(tile(0, fhd, 1080, fullscreen = true)), ::sibs, heights::get, emptySet()))
        assertNull(PerformancePlanner.pick(listOf(tile(0, fhd, null)), ::sibs, heights::get, emptySet()))
        assertNull(PerformancePlanner.pick(listOf(tile(0, sd, 576)), ::sibs, heights::get, emptySet()))
    }

    @Test fun `a version already on screen or known not lower is skipped, and a channel without siblings is left alone`() {
        val heights = mapOf(fhd.id to 1080, sd.id to 720)
        val alt = ch(4, "US: ESPN (Alt)")
        val sibsAlt = { c: ChannelEntity -> if (c.id == fhd.id) listOf(sd, alt) else sibs(c) }
        val tiles = listOf(tile(0, sd, 720, audible = true), tile(1, fhd, 1080))
        // sd is already on screen; alt is unmeasured -> a trial of alt... unless it is known not lower.
        assertEquals(alt, PerformancePlanner.pick(tiles, sibsAlt, heights::get, emptySet())!!.to)
        assertNull(PerformancePlanner.pick(tiles, sibsAlt, heights::get, setOf(fhd.id to alt.id)))
        val lone = ch(20, "Local 7 FHD", epg = "local7")
        assertNull(PerformancePlanner.pick(listOf(tile(0, lone, 1080)), ::sibs, heights::get, emptySet()))
    }

    @Test fun `a version named 4K is never tried, though a measured lower one with any name still is`() {
        // Seen on the onn: ESPN 2 already at 720p, its only untried version "ESPN 2 4K" (2160p HEVC) was tried.
        val tiles = listOf(tile(0, sd, 720, audible = true), tile(1, fhd, 1080))
        assertNull(PerformancePlanner.pick(tiles, ::sibs, mapOf(fhd.id to 1080, sd.id to 720)::get, emptySet()))
        for (n in listOf("US: ESPN 4K", "US: ESPN UHD", "US: ESPN 2160p", "US: ESPN [8K]")) assertTrue(n, PerformanceSiblings.markedVeryHigh(n))
        for (n in listOf("US: ESPN FHD", "US: ESPN", "US: 4KIDS TV", "Channel 4")) assertFalse(n, PerformanceSiblings.markedVeryHigh(n))
        // A measurement outranks the name: a "4K" entry the box measured at 720 is a normal lower choice.
        val s = PerformancePlanner.pick(listOf(tile(0, news, 1080, audible = true), tile(1, fhd, 1080)), { listOf(uhd) },
            mapOf(fhd.id to 1080, uhd.id to 720)::get, emptySet())!!
        assertEquals(uhd, s.to)
        assertFalse(s.trial)
    }

    @Test fun `the tallest tile goes first`() {
        val heights = mapOf(fhd.id to 1080, sd.id to 720, news.id to 2160, newsSd.id to 720)
        val s = PerformancePlanner.pick(listOf(tile(0, fhd, 1080), tile(1, news, 2160)), ::sibs, heights::get, emptySet())!!
        assertEquals(news, s.from)
    }

    // ---- the mode over time ----

    private class Grid(var tiles: MutableList<ChannelEntity>) {
        val heights = HashMap<Long, Int>()
        var audible = 0
        fun view() = tiles.mapIndexed { i, c -> PerformancePlanner.Tile(i, c, heights[c.id], i == audible, false) }
        fun run(a: Action?) {
            when (a) {
                is Action.Apply -> tiles[a.swap.index] = a.swap.to
                is Action.Restore -> tiles[a.index] = a.original
                null -> Unit
            }
        }
    }

    private fun tick(m: PerformanceMode, g: Grid, at: Long, on: Boolean = true, dropping: Boolean = true, grid: Boolean = true) =
        m.tick(at, on, grid, dropping, g.view(), ::sibs, { g.heights[it] })

    @Test fun `off by default does nothing, and nothing happens without drops or outside the grid`() {
        val g = Grid(mutableListOf(news, fhd)).apply { heights[fhd.id] = 1080; heights[sd.id] = 720 }
        val m = PerformanceMode()
        assertNull(tick(m, g, 0, on = false))
        assertNull(tick(m, g, 0, dropping = false))
        assertNull(tick(m, g, 0, grid = false))
        assertTrue(tick(m, g, 0) is Action.Apply)
    }

    @Test fun `a measured swap is kept, the next waits for the cool-down, and turning the mode off restores everything`() {
        val g = Grid(mutableListOf(news, fhd, ch(30, "US: TNT FHD", epg = "tnt"))).apply {
            heights[fhd.id] = 1080; heights[sd.id] = 720; heights[30] = 1080
        }
        val m = PerformanceMode()
        val a = tick(m, g, 0) as Action.Apply
        g.run(a); m.applied(a.swap, 0)
        assertEquals(sd, g.tiles[1])
        assertNull("cool-down", tick(m, g, 10_000))
        assertEquals(mapOf(sd.id to fhd), m.swapped)
        val off = tick(m, g, 50_000, on = false) as Action.Restore
        assertEquals(PerformanceMode.Why.MODE_OFF, off.why)
        g.run(off)
        assertEquals(fhd, g.tiles[1])
        assertNull(tick(m, g, 55_000, on = false))
    }

    @Test fun `a trial that plays no lower is put back and never tried again`() {
        val g = Grid(mutableListOf(news, fhd)).apply { heights[fhd.id] = 1080 }
        val m = PerformanceMode()
        val a = tick(m, g, 0) as Action.Apply
        assertTrue(a.swap.trial)
        g.run(a); m.applied(a.swap, 0)
        assertNull("waiting for its picture", tick(m, g, 5_000))
        g.heights[a.swap.to.id] = 1080 // the "lower" version really plays at 1080
        val back = tick(m, g, 10_000) as Action.Restore
        assertEquals(PerformanceMode.Why.NOT_LOWER, back.why)
        assertEquals(fhd, back.original)
        g.run(back)
        assertTrue((fhd.id to a.swap.to.id) in m.notLower)
        assertTrue(m.swapped.isEmpty())
        // The only other version is named 4K, so nothing is left to try, even after the cool-down.
        assertNull(tick(m, g, 60_000))
    }

    @Test fun `a trial that never shows a picture is put back`() {
        val g = Grid(mutableListOf(news, fhd)).apply { heights[fhd.id] = 1080 }
        val m = PerformanceMode()
        val a = tick(m, g, 0) as Action.Apply
        g.run(a); m.applied(a.swap, 0)
        val back = tick(m, g, PerformanceMode.VERIFY_TIMEOUT_MS) as Action.Restore
        assertEquals(PerformanceMode.Why.NO_PICTURE, back.why)
    }

    @Test fun `a trial that plays lower is kept`() {
        val g = Grid(mutableListOf(news, fhd)).apply { heights[fhd.id] = 1080 }
        val m = PerformanceMode()
        val a = tick(m, g, 0) as Action.Apply
        g.run(a); m.applied(a.swap, 0)
        g.heights[a.swap.to.id] = 720
        assertNull(tick(m, g, 5_000))
        assertEquals(mapOf(a.swap.to.id to fhd), m.swapped)
    }

    @Test fun `a refused swap (rules or connection limit) is never tried again`() {
        val g = Grid(mutableListOf(news, fhd)).apply { heights[fhd.id] = 1080; heights[sd.id] = 720 }
        val m = PerformanceMode(cooldownMs = 0)
        val a = tick(m, g, 0) as Action.Apply
        m.refused(a.swap)
        val b = tick(m, g, 1) as? Action.Apply
        assertTrue(b == null || b.swap.to.id != a.swap.to.id)
    }

    @Test fun `the customer can take the original back, and that version is not offered for it again`() {
        val g = Grid(mutableListOf(news, fhd)).apply { heights[fhd.id] = 1080; heights[sd.id] = 720; heights[uhd.id] = 2160 }
        val m = PerformanceMode(cooldownMs = 0)
        val a = tick(m, g, 0) as Action.Apply
        g.run(a); m.applied(a.swap, 0)
        assertEquals(fhd, m.keepOriginal(sd.id))
        g.tiles[1] = fhd
        assertNull("no other lower version", tick(m, g, 1))
        assertNull(m.keepOriginal(sd.id))
    }

    @Test fun `a tile the customer replaced is forgotten, so turning the mode off does not undo their choice`() {
        val g = Grid(mutableListOf(news, fhd)).apply { heights[fhd.id] = 1080; heights[sd.id] = 720 }
        val m = PerformanceMode()
        val a = tick(m, g, 0) as Action.Apply
        g.run(a); m.applied(a.swap, 0)
        g.tiles[1] = ch(40, "Movie channel", epg = "movies")
        assertNull(tick(m, g, 50_000, on = false))
        assertTrue(m.swapped.isEmpty())
    }

    @Test fun `leaving Multiscreen keeps the original, taking the tile away forgets it`() {
        val store = MultiscreenStore()
        listOf(news, fhd).forEach { store.addChannel(it) }
        val g = Grid(mutableListOf(news, fhd)).apply { heights[fhd.id] = 1080; heights[sd.id] = 720 }
        val a = tick(store.performance, g, 0) as Action.Apply
        assertTrue(store.replaceChannel(1, a.swap.to)); store.performance.applied(a.swap, 0)
        store.performance.reopened(500_000) // the grid was left and opened again
        assertEquals(mapOf(a.swap.to.id to fhd), store.performance.swapped)
        store.removeChannel(a.swap.to.id)
        assertTrue("added again later it is the customer's own choice", store.performance.swapped.isEmpty())
    }

    @Test fun `a trial cut short by leaving is judged after coming back`() {
        val g = Grid(mutableListOf(news, fhd)).apply { heights[fhd.id] = 1080 }
        val m = PerformanceMode()
        val a = tick(m, g, 0) as Action.Apply
        g.run(a); m.applied(a.swap, 0)
        m.reopened(500_000)
        assertNull("time away does not count", tick(m, g, 501_000))
        assertTrue(tick(m, g, 500_000 + PerformanceMode.VERIFY_TIMEOUT_MS) is Action.Restore)
    }
}
