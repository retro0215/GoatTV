package tv.own.owntv.core.backup

import android.content.Context
import androidx.room.withTransaction
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.ContentOrderDao
import tv.own.owntv.core.database.dao.CustomCategoryDao
import tv.own.owntv.core.database.dao.FavoriteDao
import tv.own.owntv.core.database.dao.HistoryDao
import tv.own.owntv.core.database.dao.KeyedRow
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SeriesSortOrderDao
import tv.own.owntv.core.database.dao.UserDataExportRow
import tv.own.owntv.core.database.dao.UserDataRelinkSql
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.model.MediaType
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * Phase 10O: history and resume points across a re-sync. The newest legitimate customer action wins; nothing captured
 * before the sync is written back over what the customer did during it. Harness: [UserDataRelinkHarness].
 */
class WatchStateRelinkTest : UserDataRelinkHarness() {


    @Test fun `an unchanged item keeps its rows and ids, and the relink writes nothing`() = runBlocking {
        val m = content("movies", "m1", "Film")
        save(m, 4_000, at = 100); watch(m, at = 100)
        val before = progressRows() to historyRows()
        resetWrites()
        resolver.relinkAfterSync(resolver.exportForSource(src), purge = true)
        assertEquals(before, progressRows() to historyRows())
        assertEquals("no writes for unchanged records", 0L, writes())
        assertTrue(pending().isEmpty())
    }

    @Test fun `saves update the row in place, so its id never changes`() = runBlocking {
        val m = content("movies", "m1", "Film")
        save(m, 1_000, at = 100)
        val id = progressRows().single().id
        repeat(5) { i -> save(m, 2_000L + i, at = 200L + i) }
        watch(m, at = 1); val hid = historyRows().single().id
        watch(m, at = 2); watch(m, at = 3)
        assertEquals(id, progressRows().single().id)
        assertEquals(2_004L, progressRows().single().pos)
        assertEquals(hid, historyRows().single().id)
        assertEquals(3L, historyRows().single().at)
    }

    @Test fun `a resume point saved during the sync wins over the snapshot`() = runBlocking {
        val m = content("movies", "m1", "Film")
        save(m, 1_000, at = 100)
        val snap = resolver.exportForSource(src)
        save(m, 5_000, at = 200) // the customer kept watching while the sync ran
        resolver.relinkAfterSync(snap)
        assertEquals(5_000L, progressRows().single().pos)
        assertEquals(200L, progressRows().single().at)
    }

    @Test fun `a rewind and a restart during the sync are kept, never the higher snapshot position`() = runBlocking {
        val a = content("movies", "a", "A"); val b = content("movies", "b", "B")
        save(a, 9_000, at = 100); save(b, 9_000, at = 100)
        val snap = resolver.exportForSource(src)
        save(a, 1_000, at = 200) // rewind
        save(b, 0, at = 200)     // restart
        resolver.relinkAfterSync(snap)
        assertEquals(listOf(1_000L, 0L), progressRows().map { it.pos })
    }

    @Test fun `mark watched and mark unwatched during the sync are kept`() = runBlocking {
        val a = content("movies", "a", "A"); val b = content("movies", "b", "B")
        save(a, 3_000, at = 100); save(b, 3_000, at = 100)
        val snap = resolver.exportForSource(src)
        save(a, 1, at = 200, dur = 1)                 // mark watched: the 1/1 sentinel
        progress.clear(parent, MediaType.MOVIE, b)    // mark unwatched: the row is deleted
        resolver.relinkAfterSync(snap)
        assertEquals(listOf(P(progressRows().single().id, a, 1, 1, 200)), progressRows())
    }

    @Test fun `a removal or a cleared history during the sync is not brought back`() = runBlocking {
        val a = content("movies", "a", "A"); val l = content("channels", "c", "Chan")
        watch(a, at = 100); watch(l, at = 100, type = MediaType.LIVE); save(a, 3_000, at = 100)
        val snap = resolver.exportForSource(src)
        history.remove(parent, MediaType.MOVIE, a)
        history.clearType(parent, MediaType.LIVE)
        progress.clearProfile(parent)
        resolver.relinkAfterSync(snap)
        assertTrue(historyRows().isEmpty())
        assertTrue(progressRows().isEmpty())
        assertTrue("nothing waits to come back later", pending().isEmpty())
    }

    @Test fun `a profile deleted during the sync leaks nothing into another profile`() = runBlocking {
        val m = content("movies", "x1", "Title")
        save(m, 3_000, at = 100, profile = other); watch(m, at = 100, profile = other)
        val snap = resolver.exportForSource(src)
        val newId = reissue("movies", m)
        exec("DELETE FROM profiles WHERE id = $other") // cascades its rows
        resolver.relinkAfterSync(snap)
        assertTrue(progressRows(parent).isEmpty())
        assertTrue(historyRows(parent).isEmpty())
        assertEquals(0L, scalar("SELECT COUNT(*) FROM playback_progress WHERE itemId = $newId"))
        assertTrue(pending().isEmpty())
    }

    @Test fun `profiles stay isolated, each profile's row follows its own values`() = runBlocking {
        val m = content("movies", "m1", "Film")
        save(m, 1_000, at = 100, profile = parent); save(m, 7_000, at = 50, profile = other)
        val snap = resolver.exportForSource(src)
        val n = reissue("movies", m)
        save(m, 2_000, at = 300, profile = parent) // the parent kept watching on the old id
        resolver.relinkAfterSync(snap)
        assertEquals(listOf(n to 2_000L), progressRows(parent).map { it.itemId to it.pos })
        assertEquals(listOf(n to 7_000L), progressRows(other).map { it.itemId to it.pos })
    }

    @Test fun `a catalog id change moves the row with its id and current values`() = runBlocking {
        val m = content("movies", "m1", "Film")
        val e = episode(content("series", "s1", "Show"), "e1", 1, 2)
        save(m, 3_000, at = 100); watch(m, at = 100); save(e, 600, at = 100, type = MediaType.EPISODE)
        val ids = progressRows().map { it.id }.toSet() to historyRows().single().id
        val snap = resolver.exportForSource(src)
        val n = reissue("movies", m)
        save(m, 4_000, at = 200) // a save during the sync lands on the old id
        resetWrites()
        resolver.relinkAfterSync(snap)
        val movie = progressRows().single { it.itemId == n }
        assertEquals(4_000L, movie.pos)
        assertEquals(ids, progressRows().map { it.id }.toSet() to historyRows().single().id)
        assertEquals(n, historyRows().single().itemId)
        assertEquals("only the two moved rows were written", 2L, writes())
    }

    @Test fun `when both ids have a row the most recent action wins, never the higher position, ties keep the new id's row`() = runBlocking {
        val a = content("movies", "a", "A"); val b = content("movies", "b", "B"); val t = content("movies", "t", "T")
        save(a, 9_000, at = 100); save(b, 100, at = 300); save(t, 500, at = 200)
        val snap = resolver.exportForSource(src)
        val na = reissue("movies", a); val nb = reissue("movies", b); val nt = reissue("movies", t)
        save(na, 200, at = 200)   // newer than a's old row: kept although its position is lower
        save(nb, 8_000, at = 100) // older than b's old row: b's old row wins
        save(nt, 900, at = 200)   // a tie: the row at the new id is kept
        resolver.relinkAfterSync(snap)
        assertEquals(listOf(na to 200L, nb to 100L, nt to 900L), progressRows().map { it.itemId to it.pos })
    }

    @Test fun `the same interleaving in either order ends with the customer's last value`() = runBlocking {
        val m = content("movies", "m1", "Film")
        save(m, 1_000, at = 100)
        val snap = resolver.exportForSource(src)
        val n = reissue("movies", m)
        // Relink first, then the save arrives on the new id.
        resolver.relinkAfterSync(snap)
        save(n, 6_000, at = 200)
        assertEquals(listOf(n to 6_000L), progressRows().map { it.itemId to it.pos })
    }

    @Test fun `a duplicate provider id does not move the row to the other copy`() = runBlocking {
        val first = content("movies", "dup", "Film")
        content("movies", "dup", "Film") // the provider lists it twice; the lookup would answer with this one
        save(first, 3_000, at = 100)
        resetWrites()
        resolver.relinkAfterSync(resolver.exportForSource(src))
        assertEquals(listOf(first), progressRows().map { it.itemId })
        assertEquals(0L, writes())
    }

    @Test fun `purge keeps the current values aside, and they return with the title, newest action first`() = runBlocking {
        val m = content("movies", "m1", "Film")
        save(m, 1_000, at = 100); watch(m, at = 100)
        val snap = resolver.exportForSource(src)
        save(m, 4_000, at = 200) // during the sync
        exec("DELETE FROM movies WHERE id = $m") // the provider dropped the title
        resolver.relinkAfterSync(snap, purge = true)
        assertTrue("purged with the content", progressRows().isEmpty() && historyRows().isEmpty())
        val kept = pending().filter { it.optBoolean("purged") }
        assertEquals(2, kept.size)
        assertEquals(4_000L, kept.single { it.getString("kind") == "prog" }.getLong("pos"))
        val back = content("movies", "m1", "Film")
        resolver.resolvePending()
        assertEquals(listOf(P(progressRows().single().id, back, 4_000, 10_000, 200)), progressRows())
        assertEquals(back, historyRows().single().itemId)
        assertTrue(pending().isEmpty())
    }

    @Test fun `a kept record never overwrites a newer or equally new row`() = runBlocking {
        val a = content("movies", "a", "A"); val b = content("movies", "b", "B")
        save(a, 1_000, at = 100); save(b, 1_000, at = 100); watch(a, at = 100); watch(b, at = 100)
        val snap = resolver.exportForSource(src)
        exec("DELETE FROM movies WHERE id IN ($a, $b)")
        resolver.relinkAfterSync(snap, purge = true)
        val na = content("movies", "a", "A"); val nb = content("movies", "b", "B")
        save(na, 50, at = 300); watch(na, at = 300) // watched again after it came back: newer
        save(nb, 70, at = 100); watch(nb, at = 100) // same time as the kept record: the existing row stays
        val ids = historyRows().map { it.id }
        resetWrites()
        resolver.resolvePending()
        assertEquals(listOf(na to 50L, nb to 70L), progressRows().map { it.itemId to it.pos })
        assertEquals(listOf(na to 300L, nb to 100L), historyRows().map { it.itemId to it.at })
        assertEquals(ids, historyRows().map { it.id })
        assertEquals("neither table was written", 0L, writes())
    }

    @Test fun `a partial sync keeps rows where they are and only their keys wait`() = runBlocking {
        val m = content("movies", "m1", "Film")
        save(m, 1_000, at = 100)
        val id = progressRows().single().id
        val snap = resolver.exportForSource(src)
        exec("DELETE FROM movies WHERE id = $m") // missing in a sync that did not finish
        resolver.relinkAfterSync(snap, purge = false)
        assertEquals(listOf(m), progressRows().map { it.itemId })
        save(m, 2_000, at = 150) // still changeable meanwhile (e.g. from Continue watching)
        val back = content("movies", "m1", "Film")
        resolver.resolvePending()
        assertEquals(listOf(P(id, back, 2_000, 10_000, 150)), progressRows())
    }

    @Test fun `clearing history in Settings drops the records kept for missing titles`() = runBlocking {
        val m = content("movies", "m1", "Film")
        save(m, 1_000, at = 100); watch(m, at = 100)
        val snap = resolver.exportForSource(src)
        exec("DELETE FROM movies WHERE id = $m")
        resolver.relinkAfterSync(snap, purge = true)
        assertEquals(2, pending().size)
        resolver.forgetAutomaticWatchState(parent, historyTypes = null, progressTypes = null)
        content("movies", "m1", "Film")
        resolver.resolvePending()
        assertTrue(progressRows().isEmpty() && historyRows().isEmpty())
    }

    @Test fun `a kept record of a profile deleted meanwhile never lands in another profile`() = runBlocking {
        val m = content("movies", "m1", "Film")
        save(m, 3_000, at = 100, profile = other); watch(m, at = 100, profile = other)
        val snap = resolver.exportForSource(src)
        exec("DELETE FROM movies WHERE id = $m")
        resolver.relinkAfterSync(snap, purge = true)
        assertEquals(2, pending().count { it.optBoolean("purged") })
        exec("DELETE FROM profiles WHERE id = $other")
        content("movies", "m1", "Film")
        resolver.resolvePending()
        assertTrue("nothing written to the remaining profile", progressRows(parent).isEmpty() && historyRows(parent).isEmpty())
        assertTrue("the records are dropped, not kept for ever", pending().isEmpty())
    }

    @Test fun `a type-limited clear drops only that type's kept records`() = runBlocking {
        val m = content("movies", "m1", "Film"); val ch = content("channels", "c", "Chan")
        watch(m, at = 100); watch(ch, at = 100, type = MediaType.LIVE)
        val snap = resolver.exportForSource(src)
        exec("DELETE FROM movies WHERE id = $m"); exec("DELETE FROM channels WHERE id = $ch")
        resolver.relinkAfterSync(snap, purge = true)
        resolver.forgetAutomaticWatchState(parent, historyTypes = setOf(MediaType.LIVE), progressTypes = emptySet())
        val left = pending()
        assertEquals(listOf("MOVIE"), left.map { it.getString("t") })
    }

    @Test fun `running the relink twice is harmless (an interrupted relink is simply run again)`() = runBlocking {
        val m = content("movies", "m1", "Film")
        save(m, 3_000, at = 100)
        val snap = resolver.exportForSource(src)
        val n = reissue("movies", m)
        resolver.relinkAfterSync(snap)
        val after = progressRows()
        resetWrites()
        resolver.relinkAfterSync(snap)
        assertEquals(after, progressRows())
        assertEquals(n, after.single().itemId)
        assertEquals(0L, writes())
    }

    @Test fun `a manual backup restore writes the backup's values exactly as before (R1, R2 deferred)`() = runBlocking {
        val m = content("movies", "m1", "Film")
        save(m, 9_000, at = 500); watch(m, at = 500) // newer device data
        val backup = JSONArray()
            .put(JSONObject().put("t", "MOVIE").put("src", src).put("rid", "m1").put("name", "Film").put("p", parent).put("kind", "prog").put("at", 100L).put("pos", 1_000L).put("dur", 10_000L))
            .put(JSONObject().put("t", "MOVIE").put("src", src).put("rid", "m1").put("name", "Film").put("p", parent).put("kind", "his").put("at", 100L))
        resolver.importAll(backup)
        assertEquals("today's documented behaviour: the backup overwrites", 1_000L, progressRows().single().pos)
        assertEquals(100L, progressRows().single().at)
        assertEquals(100L, historyRows().single().at)
    }

    @Test fun `origin - a record with oid is automatic, without it a restore, and an older version's record heals by time`() = runBlocking {
        val m = content("movies", "m1", "Film")
        save(m, 5_000, at = 300)
        fun rec(extra: JSONObject.() -> Unit) = JSONObject().put("t", "MOVIE").put("src", src).put("rid", "m1").put("name", "Film")
            .put("p", parent).put("kind", "prog").put("at", 100L).put("pos", 1L).put("dur", 1L).apply(extra)
        // Automatic (this version): never writes its values.
        resolver.importAll(JSONArray().put(rec { put("oid", m).put("v", 2) }))
        assertEquals(5_000L, progressRows().single().pos)
        // An older version's record whose row is gone: written only where nothing newer exists.
        val n = content("movies", "n1", "Other")
        resolver.importAll(JSONArray().put(rec { put("oid", 999_999L); put("rid", "n1"); put("name", "Other") }))
        assertEquals(1L, progressRows().single { it.itemId == n }.pos)
        resolver.importAll(JSONArray().put(rec { put("oid", 999_998L); put("at", 50L); put("pos", 2L) }))
        assertEquals("older than the row: not written", 5_000L, progressRows().single { it.itemId == m }.pos)
    }

    @Test fun `an unresolved restore record stays pending, and an automatic record for a missing profile is dropped`() = runBlocking {
        resolver.importAll(JSONArray()
            .put(JSONObject().put("t", "MOVIE").put("src", src).put("rid", "later").put("name", "Later").put("p", parent).put("kind", "his").put("at", 100L))
            .put(JSONObject().put("t", "MOVIE").put("src", src).put("rid", "z").put("name", "Z").put("p", 99L).put("kind", "his").put("at", 1L).put("oid", 5L).put("v", 2)))
        content("movies", "z", "Z")
        resolver.resolvePending()
        assertEquals(listOf("later"), pending().map { it.getString("rid") })
        assertTrue(historyRows(parent).isEmpty())
    }

    @Test fun `episodes are never purged, their rows stay and follow the episode when it loads again`() = runBlocking {
        val show = content("series", "s1", "Show")
        val e = episode(show, "e1", 1, 1)
        save(e, 700, at = 100, type = MediaType.EPISODE)
        val id = progressRows().single().id
        val snap = resolver.exportForSource(src)
        exec("DELETE FROM episodes WHERE id = $e") // episodes are re-fetched lazily on show open
        resolver.relinkAfterSync(snap, purge = true)
        assertEquals(listOf(e), progressRows().map { it.itemId })
        val ne = episode(show, "e1", 1, 1)
        resolver.resolvePending()
        assertEquals(listOf(P(id, ne, 700, 10_000, 100)), progressRows())
    }

    @Test fun `resolving pending records removes only what it resolved, not a record added meanwhile`() = runBlocking {
        val a = JSONObject().put("t", "MOVIE").put("src", src).put("rid", "a").put("name", "A").put("p", parent).put("kind", "his").put("at", 1L)
        val b = JSONObject().put("t", "MOVIE").put("src", src).put("rid", "b").put("name", "B").put("p", parent).put("kind", "his").put("at", 1L)
        resolver.importAll(JSONArray().put(a))
        content("movies", "a", "A")
        // While the resolution runs, another writer (a sync, a restore) adds a record.
        duringLookup = { store.edit { it[entries] = JSONArray(it[entries]).put(b).toString() } }
        resolver.resolvePending()
        assertEquals(listOf("b"), pending().map { it.getString("rid") })
        assertEquals(1, historyRows().size)
    }
}
