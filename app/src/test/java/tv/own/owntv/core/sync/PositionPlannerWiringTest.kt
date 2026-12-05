package tv.own.owntv.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 10O: the syncers hand their re-sync phases to the position planner. The planner and its writes are covered on
 * real SQLite in [CatalogPositionsSqliteTest]; this pins the wiring (an Xtream sync cannot run here without a provider).
 */
class PositionPlannerWiringTest {

    private fun source(name: String): String = listOf("src/main/java/tv/own/owntv/core/sync/$name", "app/src/main/java/tv/own/owntv/core/sync/$name")
        .map(::File).first { it.exists() }.readText()

    @Test fun `every Xtream re-sync phase plans positions and applies them after a complete pass or a fallback`() {
        val x = source("XtreamSyncer.kt")
        assertTrue(x.contains("val planner = if (freshSource) null else support.positionPlanner(label, p.adapter)"))
        assertTrue(x.contains("support.upsertStable(rows, hashDeferred!!, p.adapter, planner)"))
        assertTrue("after a complete bulk pass", x.contains("if (planner != null && done) support.applyPositions(planner, s.id, p.adapter)"))
        assertEquals("and once after a fallback, in its own bulk span", 2, Regex("""support\.applyPositions\(planner, s\.id, p\.adapter\)""").findAll(x).count())
    }

    @Test fun `M3U re-syncs plan Live and Movies positions and apply them once the playlist is read`() {
        val m = source("M3uSyncer.kt")
        assertTrue(m.contains("support.upsertStable(channels, CompletableDeferred(channelHashLookup()), channelAdapter, channelPlanner)"))
        assertTrue(m.contains("support.upsertStable(movies, CompletableDeferred(movieHashLookup()), movieAdapter, moviePlanner)"))
        assertTrue(m.contains("channelPlanner?.let { support.applyPositions(it, s.id, channelAdapter) }"))
        assertTrue(m.contains("moviePlanner?.let { support.applyPositions(it, s.id, movieAdapter) }"))
        assertTrue("never on a first import (it would write every row twice)", m.contains("val channelPlanner = if (freshSource) null"))
    }

    @Test fun `all three catalogue adapters can take a planner`() {
        val s = source("SyncSupport.kt")
        assertEquals(3, Regex("""withSortOrder = \{ row, order -> row\.copy\(sortOrder = order\) \}""").findAll(s).count())
        assertEquals(3, Regex("""storedForRemoteIds = \{ src, ids -> \w+Dao\.storedForRemoteIds\(src, ids\) \}""").findAll(s).count())
    }
}
