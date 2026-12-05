package tv.own.owntv.core.launcher

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

/**
 * BUG-036 (Phase 10C): a title hidden in Customize (or in a hidden category) leaves Android TV's Continue row when it
 * is rebuilt; before, the row's rules knew only the Kids adult category, so Hide changed nothing there. Unfinished
 * titles stay, finished ones still drop out, and nothing is deleted. Synthetic data.
 */
class WatchNextRulesTest {

    private val drama = CategoryEntity(id = 10, sourceId = 1, mediaType = MediaType.MOVIE, name = "Drama")
    private val comedy = CategoryEntity(id = 11, sourceId = 1, mediaType = MediaType.MOVIE, name = "Comedy")
    private val tv = CategoryEntity(id = 20, sourceId = 1, mediaType = MediaType.SERIES, name = "TV")
    private val kept = MovieEntity(id = 1, sourceId = 1, categoryId = 10, name = "Kept", streamUrl = "u1", remoteId = "m1")
    private val hiddenFilm = MovieEntity(id = 2, sourceId = 1, categoryId = 10, name = "Hidden", streamUrl = "u2", remoteId = "m2")
    private val inHiddenCategory = MovieEntity(id = 3, sourceId = 1, categoryId = 11, name = "Comedy film", streamUrl = "u3", remoteId = "m3")
    private val finished = MovieEntity(id = 4, sourceId = 1, categoryId = 10, name = "Finished", streamUrl = "u4", remoteId = "m4")
    private val show = SeriesEntity(id = 30, sourceId = 1, categoryId = 20, name = "Show", remoteId = "s30")
    private val episode = EpisodeEntity(id = 300, seriesId = 30, seasonNumber = 1, episodeNumber = 1, name = "E1", streamUrl = "e300", remoteId = "e300")

    private fun prog(type: MediaType, id: Long, pos: Long, dur: Long) =
        PlaybackProgressEntity(profileId = 1, mediaType = type, itemId = id, positionMs = pos, durationMs = dur)

    private fun planner(movieCust: SectionCustomizations, seriesCust: SectionCustomizations = SectionCustomizations()): LauncherRecommendationPlanner {
        val sourceDao = mockk<SourceDao> {
            every { observeForProfile(any()) } returns flowOf(listOf(SourceEntity(id = 1, name = "Main", type = SourceType.XTREAM, url = "")))
            coEvery { sourceIdsForProfile(any()) } returns listOf(1L)
        }
        val movieDao = mockk<MovieDao> { listOf(kept, hiddenFilm, inHiddenCategory, finished).forEach { m -> coEvery { getById(m.id) } returns m } }
        val seriesDao = mockk<SeriesDao> {
            coEvery { getEpisodeById(300) } returns episode
            coEvery { getSeriesById(30) } returns show
            every { episodesBySeries(30) } returns flowOf(listOf(episode, episode.copy(id = 301, episodeNumber = 2)))
        }
        val progressDao = mockk<ProgressDao> {
            coEvery { getAllOnce() } returns listOf(
                prog(MediaType.MOVIE, 1, 600_000, 6_000_000), prog(MediaType.MOVIE, 2, 600_000, 6_000_000),
                prog(MediaType.MOVIE, 3, 600_000, 6_000_000), prog(MediaType.MOVIE, 4, 5_990_000, 6_000_000),
                prog(MediaType.EPISODE, 300, 600_000, 2_400_000),
            )
        }
        val categoryDao = mockk<CategoryDao>(relaxed = true) {
            every { observe(any(), MediaType.MOVIE) } returns flowOf(listOf(drama, comedy))
            every { observe(any(), MediaType.SERIES) } returns flowOf(listOf(tv))
            every { observe(any(), MediaType.LIVE) } returns flowOf(emptyList())
        }
        val profileDao = mockk<ProfileDao> { coEvery { getById(1) } returns ProfileEntity(id = 1, name = "P", avatarColor = 0) }
        val customize = mockk<CustomizationStore> {
            every { observe(any(), MediaType.MOVIE) } returns flowOf(movieCust)
            every { observe(any(), MediaType.SERIES) } returns flowOf(seriesCust)
            every { observe(any(), MediaType.LIVE) } returns flowOf(SectionCustomizations())
        }
        return LauncherRecommendationPlanner(sourceDao, movieDao, seriesDao, progressDao, categoryDao, profileDao, customize)
    }

    private fun ids(p: LauncherRecommendationPlanner): Set<Long> {
        // Deep links are android.net.Uri, a stub on the JVM.
        io.mockk.mockkStatic(android.net.Uri::class)
        try {
            every { android.net.Uri.parse(any()) } returns mockk(relaxed = true)
            return runBlocking { p.buildContinuationItems(1) }.map { it.sourceItemId }.toSet()
        } finally {
            io.mockk.unmockkStatic(android.net.Uri::class)
        }
    }

    @Test fun `unfinished titles stay, finished ones drop out as before`() {
        assertEquals(setOf(1L, 2L, 3L, 300L), ids(planner(SectionCustomizations())))
    }

    @Test fun `a hidden title or a title in a hidden category leaves the row`() {
        val cust = SectionCustomizations(
            hiddenItems = mapOf(CustomizeKeys.movie(hiddenFilm) to hiddenFilm.name),
            hiddenCategories = setOf(CustomizeKeys.category(comedy)),
        )
        assertEquals(setOf(1L, 300L), ids(planner(cust)))
        assertEquals(setOf(1L, 2L, 3L), ids(planner(SectionCustomizations(), SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.series(show) to show.name)))))
    }
}
