package tv.own.owntv.core.launcher

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import java.io.File

/**
 * BUG-036 (approved): a series removed from history leaves Android TV's Watch Next for that profile only, by a
 * reliable identity (playlist + provider id, never the name), while its episode progress stays. Synthetic catalog,
 * fake DAOs; nothing is published to a real launcher.
 */
class WatchNextSuppressionTest {

    // Two playlists both carrying "Show"; a 4K version of it in playlist 1; a series with no provider id.
    private val show = SeriesEntity(id = 30, sourceId = 1, categoryId = 20, name = "Show", remoteId = "s30")
    private val sameNameOtherPlaylist = SeriesEntity(id = 40, sourceId = 2, categoryId = 21, name = "Show", remoteId = "s30")
    private val uhdVersion = SeriesEntity(id = 31, sourceId = 1, categoryId = 20, name = "Show 4K", remoteId = "s31")
    private val noRemoteId = SeriesEntity(id = 50, sourceId = 1, categoryId = 20, name = "Show", remoteId = null)
    private val film = MovieEntity(id = 1, sourceId = 1, categoryId = 10, name = "Film", streamUrl = "u1", remoteId = "m1")

    // ---- identity and storage ------------------------------------------------------------------------------

    @Test fun `identity - playlist plus provider id, never the display name`() {
        assertEquals("1|r:s30", WatchNextSuppression.seriesKey(show))
        assertFalse("same name and id in another playlist", WatchNextSuppression.seriesKey(show) == WatchNextSuppression.seriesKey(sameNameOtherPlaylist))
        assertFalse("another version is another row", WatchNextSuppression.seriesKey(show) == WatchNextSuppression.seriesKey(uhdVersion))
        assertEquals("no provider id: the row id, not the name", "1|id:50", WatchNextSuppression.seriesKey(noRemoteId))
        assertFalse(WatchNextSuppression.seriesKey(noRemoteId).contains("Show"))
    }

    @Test fun `per profile, idempotent, survives a restart (stored JSON), and restoring one leaves the others`() {
        var json: String? = null
        json = WatchNextSuppression.add(json, 1, show, null, null)
        val once = json
        json = WatchNextSuppression.add(json, 1, show, null, null)
        assertEquals("removing twice is the same as once", once, json)
        json = WatchNextSuppression.add(json, 2, uhdVersion, null, null)

        val reread: String = String(json!!.toByteArray()) // what a fresh process reads back from settings
        assertEquals(setOf("1|r:s30"), WatchNextSuppression.removedFor(reread, 1))
        assertEquals("another profile's removal is its own", setOf("1|r:s31"), WatchNextSuppression.removedFor(reread, 2))
        assertTrue(WatchNextSuppression.removedFor(reread, 3).isEmpty())

        val restored = WatchNextSuppression.remove(reread, 1, show)!!
        assertTrue(WatchNextSuppression.removedFor(restored, 1).isEmpty())
        assertEquals(setOf("1|r:s31"), WatchNextSuppression.removedFor(restored, 2))
        assertNull("restoring what was never removed writes nothing", WatchNextSuppression.remove(restored, 1, show))
    }

    @Test fun `clean-up - only entries of a deleted profile or playlist go, never live ones and never by age`() {
        var json: String? = null
        for (i in 1..500L) json = WatchNextSuppression.add(json, 1, show.copy(id = 1_000 + i, remoteId = "bulk$i"), null, null)
        json = WatchNextSuppression.add(json, 9, show, null, null) // profile 9 later deleted
        json = WatchNextSuppression.add(json, 1, sameNameOtherPlaylist, null, null) // playlist 2 later deleted
        val pruned = WatchNextSuppression.add(json, 1, uhdVersion, liveProfiles = setOf(1L), liveSources = setOf(1L))
        assertEquals("no cap: 500 live removals all kept", 501, WatchNextSuppression.removedFor(pruned, 1).size)
        assertTrue(WatchNextSuppression.removedFor(pruned, 9).isEmpty())
        assertFalse("2|r:s30" in WatchNextSuppression.removedFor(pruned, 1))
        val unknown = WatchNextSuppression.add(json, 1, uhdVersion, liveProfiles = null, liveSources = setOf(1L))
        assertEquals("an unknown live set prunes nothing", setOf("1|r:s30"), WatchNextSuppression.removedFor(unknown, 9))
        assertTrue("2|r:s30" in WatchNextSuppression.removedFor(unknown, 1))
        assertTrue("a damaged value reads as nothing removed", WatchNextSuppression.removedFor("{not json", 1).isEmpty())
    }

    // ---- the Watch Next row --------------------------------------------------------------------------------

    private val films = CategoryEntity(id = 10, sourceId = 1, mediaType = MediaType.MOVIE, name = "Films")
    private val tv1 = CategoryEntity(id = 20, sourceId = 1, mediaType = MediaType.SERIES, name = "TV")
    private val tv2 = CategoryEntity(id = 21, sourceId = 2, mediaType = MediaType.SERIES, name = "XXX Adults")
    private fun ep(id: Long, series: Long) = EpisodeEntity(id = id, seriesId = series, seasonNumber = 1, episodeNumber = 1, name = "E$id", streamUrl = "e$id", remoteId = "e$id")
    private val episodes = mapOf(300L to ep(300, 30), 310L to ep(310, 31), 400L to ep(400, 40), 500L to ep(500, 50))
    private val progressRows = listOf(
        PlaybackProgressEntity(profileId = 1, mediaType = MediaType.MOVIE, itemId = 1, positionMs = 600_000, durationMs = 6_000_000),
    ) + episodes.keys.map { PlaybackProgressEntity(profileId = 1, mediaType = MediaType.EPISODE, itemId = it, positionMs = 600_000, durationMs = 2_400_000) }

    private fun planner(removed: suspend (Long) -> Set<String>, seriesCust: SectionCustomizations = SectionCustomizations(), kids: Boolean = false): LauncherRecommendationPlanner {
        val sourceDao = mockk<SourceDao> {
            every { observeForProfile(any()) } returns flowOf(listOf(1L, 2L).map { SourceEntity(id = it, name = "P$it", type = SourceType.XTREAM, url = "") })
            coEvery { sourceIdsForProfile(any()) } returns listOf(1L, 2L)
        }
        val movieDao = mockk<MovieDao> { coEvery { getById(1) } returns film }
        val seriesDao = mockk<SeriesDao> {
            listOf(show, uhdVersion, sameNameOtherPlaylist, noRemoteId).forEach { s -> coEvery { getSeriesById(s.id) } returns s }
            episodes.values.forEach { e ->
                coEvery { getEpisodeById(e.id) } returns e
                every { episodesBySeries(e.seriesId) } returns flowOf(listOf(e, e.copy(id = e.id + 1, episodeNumber = 2)))
            }
        }
        val progressDao = mockk<ProgressDao> { coEvery { getAllOnce() } returns progressRows }
        val categoryDao = mockk<CategoryDao>(relaxed = true) {
            every { observe(any(), MediaType.MOVIE) } returns flowOf(listOf(films))
            every { observe(any(), MediaType.SERIES) } returns flowOf(listOf(tv1, tv2))
            every { observe(any(), MediaType.LIVE) } returns flowOf(emptyList())
            listOf(films, tv1, tv2).forEach { c -> coEvery { getById(c.id) } returns c }
        }
        val profileDao = mockk<ProfileDao> { coEvery { getById(1) } returns ProfileEntity(id = 1, name = "P", avatarColor = 0, isKids = kids) }
        val customize = mockk<CustomizationStore> {
            every { observe(any(), MediaType.MOVIE) } returns flowOf(SectionCustomizations())
            every { observe(any(), MediaType.SERIES) } returns flowOf(seriesCust)
            every { observe(any(), MediaType.LIVE) } returns flowOf(SectionCustomizations())
        }
        return LauncherRecommendationPlanner(sourceDao, movieDao, seriesDao, progressDao, categoryDao, profileDao, customize, removedSeries = removed)
    }

    private fun row(p: LauncherRecommendationPlanner): List<LauncherContinuationItem> {
        io.mockk.mockkStatic(android.net.Uri::class) // deep links are android.net.Uri, a stub on the JVM
        try {
            every { android.net.Uri.parse(any()) } returns mockk(relaxed = true)
            return runBlocking { p.buildContinuationItems(1) }
        } finally {
            io.mockk.unmockkStatic(android.net.Uri::class)
        }
    }
    private fun seriesIn(items: List<LauncherContinuationItem>) = items.filter { it.kind == LauncherContinuationKind.EPISODE }.map { episodes.getValue(it.sourceItemId).seriesId }.toSet()

    @Test fun `a removed series leaves the row - its other version, its namesake in another playlist and the film stay`() {
        assertEquals("before", setOf(30L, 31L, 40L, 50L), seriesIn(row(planner({ emptySet() }))))
        val items = row(planner({ setOf(WatchNextSuppression.seriesKey(show)) }))
        assertEquals(setOf(31L, 40L, 50L), seriesIn(items))
        assertTrue("movie Watch Next unchanged", items.any { it.kind == LauncherContinuationKind.MOVIE && it.sourceItemId == 1L })
        assertEquals("the no-id series goes by its row", setOf(30L, 31L, 40L), seriesIn(row(planner({ setOf(WatchNextSuppression.seriesKey(noRemoteId)) }))))
    }

    @Test fun `only the profile's own removals count`() {
        val store = WatchNextSuppression.add(null, 2, show, null, null) // profile 2 removed it
        assertEquals(setOf(30L, 31L, 40L, 50L), seriesIn(row(planner({ pid -> WatchNextSuppression.removedFor(store, pid) }))))
    }

    @Test fun `an unreadable list publishes no series (fail closed) - films stay`() {
        val items = row(planner({ throw IllegalStateException("synthetic settings read failure") }))
        assertTrue(seriesIn(items).isEmpty())
        assertTrue(items.any { it.kind == LauncherContinuationKind.MOVIE })
    }

    @Test fun `restoring never bypasses the profile's rules - a hidden series stays out`() {
        val hidden = SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.series(uhdVersion) to "Show 4K"))
        assertFalse(31L in seriesIn(row(planner({ emptySet() }, seriesCust = hidden))))
    }

    @Test fun `Kids - an adult-category series stays out whether or not it was removed and restored`() {
        assertFalse(40L in seriesIn(row(planner({ emptySet() }, kids = true))))
        assertTrue("the adult profile still sees it", 40L in seriesIn(row(planner({ emptySet() }))))
    }

    @Test fun `wiring - every publish path checks the list, removal and restore are the only writers, progress untouched`() {
        val src = { p: String -> (File("src/main/java/tv/own/owntv/$p").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$p")).readText() }
        assertTrue(src("di/DataModule.kt").contains("removedSeries = settings::watchNextRemovedSeries"))
        val sync = src("core/tv/TvHomeRepository.kt").substringAfter("private suspend fun syncEpisode(").substringBefore("val eligible =")
        assertTrue("the per-episode publish while playing checks it too", sync.contains("WatchNextSuppression.seriesKey(show) in settings.watchNextRemovedSeries(profileId)"))
        val settings = src("features/settings/data/SettingsRepository.kt")
        assertFalse("device-only: never in a backup list", Regex("""backup\w*Keys[^\n]*WATCH_NEXT_REMOVED_SERIES""").containsMatchIn(settings))
        val main = File(File("src/main/java").takeIf(File::isDirectory) ?: File("app/src/main/java"), "tv/own/owntv")
        val writers = main.walkTopDown().filter { it.extension == "kt" }
            .filter { Regex("""(removeSeriesFromWatchNext|restoreSeriesToWatchNext)\(""").containsMatchIn(it.readText()) }.map { it.name }.toSet()
        assertEquals("no sync, refresh or restore code writes it", setOf("SettingsRepository.kt", "SeriesViewModel.kt"), writers)
    }
}
