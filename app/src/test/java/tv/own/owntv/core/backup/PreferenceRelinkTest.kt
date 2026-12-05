package tv.own.owntv.core.backup

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.database.entity.CustomCategoryMemberEntity
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.model.MediaType

/**
 * Phase 10O, C2: favourites, custom channel ordering, custom categories and series sort across a re-sync. Each block was
 * written first and run against the handed-over code, to confirm its defect before the code changed (Decision 3).
 * Harness: [UserDataRelinkHarness]. Synthetic data.
 */
class PreferenceRelinkTest : UserDataRelinkHarness() {

    private val folder = "cat:sports"
    private val custom = "custom:1111"

    private fun favs(profile: Long = parent) = query("SELECT id, itemId FROM favorites WHERE profileId = :p ORDER BY itemId", mapOf("p" to profile)) { it.getLong(1) to it.getLong(2) }

    private fun positions(table: String, ctx: String, profile: Long = parent) =
        query("SELECT itemId, position FROM $table WHERE profileId = :p AND contextKey = :c ORDER BY position, itemId", mapOf("p" to profile, "c" to ctx)) { it.getLong(1) to it.getInt(2) }

    private fun rowIds(table: String) = query("SELECT id FROM $table ORDER BY id", emptyMap()) { it.getLong(1) }

    private fun sortOf(series: Long, profile: Long = parent) =
        query("SELECT seasonsDescending, episodesDescending FROM series_sort_order WHERE profileId = :p AND seriesId = :s", mapOf("p" to profile, "s" to series)) {
            (it.getInt(1) != 0) to (it.getInt(2) != 0)
        }.singleOrNull()

    private suspend fun fav(item: Long, type: MediaType = MediaType.LIVE, at: Long = 100) =
        favorites.add(FavoriteEntity(profileId = parent, mediaType = type, itemId = item, addedAt = at))

    private suspend fun arrange(ctx: String, vararg items: Long) =
        order.replaceContext(parent, MediaType.LIVE, ctx, items.mapIndexed { i, id -> ContentOrderEntity(profileId = parent, mediaType = MediaType.LIVE, contextKey = ctx, itemId = id, position = i) })

    private suspend fun fill(ctx: String, vararg items: Long) =
        members.replaceContext(parent, MediaType.LIVE, ctx, items.mapIndexed { i, id -> CustomCategoryMemberEntity(profileId = parent, mediaType = MediaType.LIVE, contextKey = ctx, itemId = id, position = i) })

    private fun channels(n: Int) = List(n) { content("channels", "c$it", "Channel $it") }

    // ---------------------------------------------------------------- favourites

    @Test fun `favourites - one removed during the sync stays removed`() = runBlocking {
        val (a, b) = channels(2)
        fav(a); fav(b)
        val snap = resolver.exportForSource(src)
        favorites.remove(parent, MediaType.LIVE, a)
        resolver.relinkAfterSync(snap)
        assertEquals(listOf(b), favs().map { it.second })
    }

    @Test fun `favourites - one added during the sync is kept once, and every favourite follows an id change`() = runBlocking {
        val (a, b) = channels(2)
        fav(a)
        val snap = resolver.exportForSource(src)
        val na = reissue("channels", a)
        fav(b, at = 200)
        resolver.relinkAfterSync(snap)
        assertEquals(setOf(na, b), favs().map { it.second }.toSet())
        assertEquals(2, favs().size)
    }

    @Test fun `favourites - unchanged ids are not written`() = runBlocking {
        val (a, b) = channels(2)
        fav(a); fav(b)
        val ids = rowIds("favorites")
        resetWrites()
        resolver.relinkAfterSync(resolver.exportForSource(src))
        assertEquals(ids, rowIds("favorites"))
        assertEquals(0L, writes())
    }

    // ---------------------------------------------------------------- custom channel ordering

    @Test fun `ordering - a Move during the sync keeps the new order`() = runBlocking {
        val (a, b, c) = channels(3)
        arrange(folder, a, b, c)
        val snap = resolver.exportForSource(src)
        arrange(folder, c, a, b) // the customer moved C to the top while the sync ran
        resolver.relinkAfterSync(snap)
        assertEquals(listOf(c to 0, a to 1, b to 2), positions("content_order", folder))
    }

    @Test fun `ordering - a reset during the sync stays reset`() = runBlocking {
        val (a, b) = channels(2)
        arrange(folder, b, a)
        val snap = resolver.exportForSource(src)
        order.clearContext(parent, MediaType.LIVE, folder)
        resolver.relinkAfterSync(snap)
        assertTrue(positions("content_order", folder).isEmpty())
    }

    @Test fun `ordering - follows an id change with its position, and unchanged ids are not written`() = runBlocking {
        val (a, b, c) = channels(3)
        arrange(folder, c, a, b)
        val snap = resolver.exportForSource(src)
        val na = reissue("channels", a)
        resolver.relinkAfterSync(snap)
        assertEquals(listOf(c to 0, na to 1, b to 2), positions("content_order", folder))
        resetWrites()
        resolver.relinkAfterSync(resolver.exportForSource(src))
        assertEquals(0L, writes())
    }

    // ---------------------------------------------------------------- custom categories

    @Test fun `custom categories - a removed member and a deleted category stay gone`() = runBlocking {
        val (a, b, c) = channels(3)
        fill(custom, a, b); fill("custom:2222", c)
        val snap = resolver.exportForSource(src)
        members.deleteItem(parent, MediaType.LIVE, custom, a)
        members.clearContext(parent, MediaType.LIVE, "custom:2222") // the category was deleted
        resolver.relinkAfterSync(snap)
        assertEquals(listOf(b to 1), positions("custom_category_members", custom))
        assertTrue(positions("custom_category_members", "custom:2222").isEmpty())
    }

    @Test fun `custom categories - a rearrangement during the sync is kept, an addition keeps its place, no duplicates`() = runBlocking {
        val (a, b, c) = channels(3)
        fill(custom, a, b)
        val snap = resolver.exportForSource(src)
        fill(custom, b, a)           // rearranged
        members.appendItem(parent, MediaType.LIVE, custom, c) // added
        resolver.relinkAfterSync(snap)
        assertEquals(listOf(b to 0, a to 1, c to 2), positions("custom_category_members", custom))
    }

    @Test fun `custom categories - unchanged ids are not written`() = runBlocking {
        val (a, b) = channels(2)
        fill(custom, a, b)
        resetWrites()
        resolver.relinkAfterSync(resolver.exportForSource(src))
        assertEquals(0L, writes())
    }

    // ---------------------------------------------------------------- series sort

    @Test fun `series sort - a change during the sync is kept`() = runBlocking {
        val s = content("series", "s1", "Show")
        sort.setOrder(parent, s, seasonsDescending = false, episodesDescending = false)
        val snap = resolver.exportForSource(src)
        sort.setOrder(parent, s, seasonsDescending = true, episodesDescending = true)
        resolver.relinkAfterSync(snap)
        assertEquals(true to true, sortOf(s))
    }

    @Test fun `series sort - follows an id change, and unchanged ids are not written`() = runBlocking {
        val s = content("series", "s1", "Show")
        sort.setOrder(parent, s, seasonsDescending = true, episodesDescending = false)
        val snap = resolver.exportForSource(src)
        val ns = reissue("series", s)
        resolver.relinkAfterSync(snap)
        assertEquals(true to false, sortOf(ns))
        resetWrites()
        resolver.relinkAfterSync(resolver.exportForSource(src))
        assertEquals(0L, writes())
    }

    // ---------------------------------------------------------------- missing content, conflicts

    @Test fun `purge keeps each preference with its current value, and it returns with the title`() = runBlocking {
        val (a, b) = channels(2)
        val s = content("series", "s1", "Show")
        fav(a, at = 77); arrange(folder, a, b); fill(custom, b, a)
        sort.setOrder(parent, s, seasonsDescending = false, episodesDescending = false)
        val snap = resolver.exportForSource(src)
        arrange(folder, b, a)                                                   // moved during the sync: A is now second
        sort.setOrder(parent, s, seasonsDescending = true, episodesDescending = false)
        exec("DELETE FROM channels WHERE id = $a"); exec("DELETE FROM series WHERE id = $s") // the provider dropped them
        resolver.relinkAfterSync(snap, purge = true)
        assertTrue(favs().isEmpty())
        assertEquals(listOf(b to 0), positions("content_order", folder))
        val na = content("channels", "c0", "Channel 0"); val ns = content("series", "s1", "Show")
        resolver.resolvePending()
        assertEquals(listOf(na), favs().map { it.second })
        assertEquals(77L, scalar("SELECT addedAt FROM favorites WHERE itemId = $na"))
        assertEquals("its position at purge time, not the snapshot's", listOf(b to 0, na to 1), positions("content_order", folder))
        assertEquals(listOf(b to 0, na to 1), positions("custom_category_members", custom))
        assertEquals(true to false, sortOf(ns))
        assertTrue(pending().isEmpty())
    }

    @Test fun `a favourite re-added during the sync is kept with its new time when its title goes and returns`() = runBlocking {
        val (a) = channels(1)
        fav(a, at = 77)
        val snap = resolver.exportForSource(src)
        favorites.remove(parent, MediaType.LIVE, a); fav(a, at = 88) // removed and added again while the sync ran
        exec("DELETE FROM channels WHERE id = $a")
        resolver.relinkAfterSync(snap, purge = true)
        val na = content("channels", "c0", "Channel 0")
        resolver.resolvePending()
        assertEquals(88L, scalar("SELECT addedAt FROM favorites WHERE itemId = $na"))
    }

    @Test fun `a kept preference never replaces one set after the title returned`() = runBlocking {
        val (a) = channels(1)
        val s = content("series", "s1", "Show")
        arrange(folder, a)
        sort.setOrder(parent, s, seasonsDescending = true, episodesDescending = true)
        val snap = resolver.exportForSource(src)
        exec("DELETE FROM channels WHERE id = $a"); exec("DELETE FROM series WHERE id = $s")
        resolver.relinkAfterSync(snap, purge = true)
        val na = content("channels", "c0", "Channel 0"); val ns = content("series", "s1", "Show")
        order.insertAll(listOf(ContentOrderEntity(profileId = parent, mediaType = MediaType.LIVE, contextKey = folder, itemId = na, position = 9)))
        sort.setOrder(parent, ns, seasonsDescending = false, episodesDescending = false)
        resolver.resolvePending()
        assertEquals(listOf(na to 9), positions("content_order", folder))
        assertEquals(false to false, sortOf(ns))
    }

    @Test fun `a partial sync keeps preference rows in place and only their keys wait`() = runBlocking {
        val (a, b) = channels(2)
        fill(custom, a, b)
        val snap = resolver.exportForSource(src)
        exec("DELETE FROM channels WHERE id = $a")
        resolver.relinkAfterSync(snap, purge = false)
        assertEquals(listOf(a to 0, b to 1), positions("custom_category_members", custom))
        val na = content("channels", "c0", "Channel 0")
        resolver.resolvePending()
        assertEquals(listOf(na to 0, b to 1), positions("custom_category_members", custom))
    }

    @Test fun `a kept preference of a deleted profile never lands in another profile`() = runBlocking {
        val (a) = channels(1)
        favorites.add(FavoriteEntity(profileId = other, mediaType = MediaType.LIVE, itemId = a, addedAt = 1))
        val snap = resolver.exportForSource(src)
        exec("DELETE FROM channels WHERE id = $a")
        resolver.relinkAfterSync(snap, purge = true)
        exec("DELETE FROM profiles WHERE id = $other")
        content("channels", "c0", "Channel 0")
        resolver.resolvePending()
        assertTrue(favs(parent).isEmpty())
        assertTrue(pending().isEmpty())
    }

    @Test fun `when the new id already has a row, the customer's row there is kept`() = runBlocking {
        val (a, b) = channels(2)
        val s = content("series", "s1", "Show")
        arrange(folder, a, b); fill(custom, a, b)
        sort.setOrder(parent, s, seasonsDescending = true, episodesDescending = true)
        val snap = resolver.exportForSource(src)
        val na = reissue("channels", a); val ns = reissue("series", s)
        // During the sync the customer arranged the re-listed channel and chose a sort for the re-listed series.
        arrange(folder, na, b, a)
        members.appendItem(parent, MediaType.LIVE, custom, na)
        sort.setOrder(parent, ns, seasonsDescending = false, episodesDescending = true)
        resolver.relinkAfterSync(snap)
        assertEquals(listOf(na to 0, b to 1), positions("content_order", folder))
        assertEquals(listOf(b to 1, na to 2), positions("custom_category_members", custom))
        assertEquals(false to true, sortOf(ns))
        assertEquals(null, sortOf(s))
    }

    // ---------------------------------------------------------------- all four

    @Test fun `profiles stay isolated across all four`() = runBlocking {
        val (a) = channels(1)
        val s = content("series", "s1", "Show")
        favorites.add(FavoriteEntity(profileId = other, mediaType = MediaType.LIVE, itemId = a, addedAt = 1))
        sort.setOrder(other, s, seasonsDescending = true, episodesDescending = true)
        val snap = resolver.exportForSource(src)
        val na = reissue("channels", a); val ns = reissue("series", s)
        resolver.relinkAfterSync(snap)
        assertTrue(favs(parent).isEmpty())
        assertEquals(listOf(na), favs(other).map { it.second })
        assertEquals(null, sortOf(ns, parent))
        assertEquals(true to true, sortOf(ns, other))
    }

    @Test fun `a manual restore of these preferences writes the backup's values as before`() = runBlocking {
        val (a, b) = channels(2)
        val s = content("series", "s1", "Show")
        arrange(folder, a, b)
        sort.setOrder(parent, s, seasonsDescending = false, episodesDescending = false)
        fun rec(kind: String, rid: String, name: String) = JSONObject().put("t", "LIVE").put("src", src).put("rid", rid).put("name", name).put("p", parent).put("kind", kind)
        resolver.importAll(JSONArray()
            .put(rec("order", "c0", "Channel 0").put("ctx", folder).put("pos", 5))
            .put(rec("member", "c1", "Channel 1").put("ctx", custom).put("pos", 0))
            .put(rec("fav", "c1", "Channel 1").put("at", 42L))
            .put(JSONObject().put("t", "SERIES").put("src", src).put("rid", "s1").put("name", "Show").put("p", parent).put("kind", "sort").put("sdesc", true).put("edesc", true)))
        assertEquals(listOf(b to 1, a to 5), positions("content_order", folder))
        assertEquals(listOf(b to 0), positions("custom_category_members", custom))
        assertEquals(listOf(b), favs().map { it.second })
        assertEquals(true to true, sortOf(s))
    }
}
