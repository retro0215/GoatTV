package tv.own.owntv.features.sports.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SportsBrowseRestorationTest {

    private val events: List<Any> = listOf("evt_a", "evt_b", "evt_c", "evt_d", "evt_e")
    private val channels: List<Any> = listOf(101L, 102L, 103L, 104L)

    @Test
    fun `row start - same first item by stable key, offset kept`() {
        val saved = SportsRowPosition(firstKey = "evt_c", firstIndex = 2, offset = 37)
        assertEquals(2 to 37, SportsBrowseRestoration.rowStart(saved, events))
        // Data refreshed while away: an item before it was removed, the row still starts at evt_c.
        assertEquals(1 to 37, SportsBrowseRestoration.rowStart(saved, events - "evt_a"))
    }

    @Test
    fun `row start - first item gone, old index clamped, offset dropped`() {
        val saved = SportsRowPosition(firstKey = "evt_x", firstIndex = 9, offset = 37)
        assertEquals(4 to 0, SportsBrowseRestoration.rowStart(saved, events))
        assertEquals(0 to 0, SportsBrowseRestoration.rowStart(null, events))
        assertEquals(0 to 0, SportsBrowseRestoration.rowStart(saved, emptyList()))
    }

    @Test
    fun `stable event restoration`() {
        val target = SportsFocusTarget("events:popular", "evt_d", index = 3)
        assertEquals(3, SportsBrowseRestoration.focusIndex(target, events))
        // Reordered by a refresh: still the same event, found by id rather than index.
        assertEquals(0, SportsBrowseRestoration.focusIndex(target, listOf("evt_d", "evt_a", "evt_b")))
    }

    @Test
    fun `stable channel restoration and horizontal position`() {
        val target = SportsFocusTarget("channels:NFL", 103L, index = 2)
        assertEquals(2, SportsBrowseRestoration.focusIndex(target, channels))
        assertEquals(3, SportsBrowseRestoration.focusIndex(target, listOf(100L) + channels))
        assertEquals(1 to 12, SportsBrowseRestoration.rowStart(SportsRowPosition(102L, 1, 12), channels))
    }

    @Test
    fun `item removed while away - nearest item in the same row, never a crash`() {
        val target = SportsFocusTarget("events:league:nfl", "evt_e", index = 4)
        assertEquals(2, SportsBrowseRestoration.focusIndex(target, listOf("evt_a", "evt_b", "evt_c")))
        assertEquals(1, SportsBrowseRestoration.focusIndex(SportsFocusTarget("r", "gone", 1), events))
        assertNull(SportsBrowseRestoration.focusIndex(target, emptyList()))
    }

    @Test
    fun `restorer - only the target row restores, only while pending, finishes once`() {
        val state = SportsBrowseState().apply { focus = SportsFocusTarget("channels:NFL", 103L, 2) }
        var done = 0
        val restorer = SportsBrowseRestorer(state, restoring = true) { done++ }
        assertTrue(restorer.pending)
        assertNull(restorer.targetFor("events:popular"))
        assertEquals(103L, restorer.targetFor("channels:NFL")?.itemKey)
        restorer.finish()
        restorer.finish()
        assertEquals(1, done)
        assertFalse(restorer.pending)
        assertNull(restorer.targetFor("channels:NFL")) // later recompositions never re-focus
    }

    @Test
    fun `entering from the menu does not restore`() {
        val state = SportsBrowseState().apply { focus = SportsFocusTarget("channels:NFL", 103L, 2) }
        val restorer = SportsBrowseRestorer(state, restoring = false) {}
        assertFalse(restorer.pending)
        assertNull(restorer.targetFor("channels:NFL"))
    }

    // AND-UX-2: a focused game re-sorts after a refresh (LIVE -> Final goes to the end, upcoming -> LIVE moves up).
    @Test
    fun `focused game going Final follows the same game to its new place`() {
        val last = SportsFocusTarget("events:league:ncaab", "evt_osu", index = 1)
        val before = listOf("evt_pv", "evt_osu", "evt_az") + (1..40).map { "evt_s$it" }
        val after = before - "evt_osu" + "evt_osu" // Final sorts last in a long row
        assertEquals(after.lastIndex, SportsBrowseRestoration.followIndex(last, rowFocused = true, keys = after))
    }

    @Test
    fun `focused game going LIVE moves earlier and focus follows`() {
        val last = SportsFocusTarget("events:league:nfl", "evt_d", index = 3)
        assertEquals(0, SportsBrowseRestoration.followIndex(last, true, listOf("evt_d", "evt_a", "evt_b", "evt_c", "evt_e")))
    }

    @Test
    fun `game kept its place - focus is not touched`() {
        val last = SportsFocusTarget("events:league:nfl", "evt_c", index = 2)
        assertNull(SportsBrowseRestoration.followIndex(last, true, events))
        // Only other cards changed (same index for the focused one): nothing to do either.
        assertNull(SportsBrowseRestoration.followIndex(last, true, listOf("evt_x", "evt_b", "evt_c", "evt_y")))
    }

    @Test
    fun `focused game left the row - nearest card at its old position, never the side menu`() {
        val last = SportsFocusTarget("events:league:nfl", "evt_gone", index = 3)
        assertEquals(3, SportsBrowseRestoration.followIndex(last, true, events))
        assertEquals(1, SportsBrowseRestoration.followIndex(last, true, listOf("evt_a", "evt_b"))) // clamped
        assertNull(SportsBrowseRestoration.followIndex(last, true, emptyList()))
    }

    @Test
    fun `rows without focus and rows never focused are left alone`() {
        val last = SportsFocusTarget("events:league:nfl", "evt_d", index = 3)
        val reordered = listOf("evt_d", "evt_a", "evt_b", "evt_c", "evt_e")
        assertNull(SportsBrowseRestoration.followIndex(last, rowFocused = false, keys = reordered))
        assertNull(SportsBrowseRestoration.followIndex(null, rowFocused = true, keys = reordered))
    }

    @Test
    fun `every event row is wired to follow its focused game`() {
        val src = listOf("src/main/java", "app/src/main/java")
            .map { java.io.File(it, "tv/own/owntv/features/sports/live/SportsEventUi.kt") }
            .first { it.exists() }.readText()
        val row = src.substringAfter("fun SportsEventRow(").substringBefore("fun SportsRowHeader(")
        assertTrue(row.contains("SportsRowFocusFollow(focusMemo, keys, listState, requesters)"))
        assertTrue(row.contains("focusMemo.rowFocused = it.hasFocus"))
        assertTrue(row.contains("focusMemo.last = SportsFocusTarget(rowKey, event.id, index)"))
        // Sorting is untouched: rows are still keyed and ordered by the slate, not by focus.
        assertTrue(row.contains("itemsIndexed(section.events, key = { _, e -> e.id })"))
    }

    @Test
    fun `focus is recorded by stable identity, clear resets everything`() {
        val state = SportsBrowseState()
        val restorer = SportsBrowseRestorer(state, restoring = false) {}
        restorer.onItemFocused("events:popular", "evt_b", 1)
        assertEquals(SportsFocusTarget("events:popular", "evt_b", 1), state.focus)
        state.scrollY = 900
        state.rows["events:popular"] = SportsRowPosition("evt_b", 1, 0)
        state.clear()
        assertNull(state.focus)
        assertEquals(0, state.scrollY)
        assertTrue(state.rows.isEmpty())
    }
}
