package tv.own.owntv.core.tv

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Test
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.TvProviderProgramDao
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.launcher.LauncherRecommendationPlanner
import tv.own.owntv.core.launcher.WatchNextSuppression
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.features.settings.data.SettingsRepository

/**
 * BUG-036: the per-episode Watch Next publish that runs while an episode plays (and for every row on a rebuild) keeps
 * a series removed from history out, and deletes its row if one is there; an unreadable list publishes nothing.
 * Fake launcher store and content resolver; nothing reaches a real launcher.
 */
class TvHomeWatchNextRemovalTest {

    private val show = SeriesEntity(id = 10, sourceId = 1, categoryId = 100, name = "Show", remoteId = "s10")
    private val episode = EpisodeEntity(id = 101, seriesId = 10, seasonNumber = 1, episodeNumber = 1, name = "E1", streamUrl = "e", remoteId = "r101")
    private val programs = mockk<TvProviderProgramDao>(relaxed = true)
    private val settings = mockk<SettingsRepository>(relaxed = true) {
        every { androidTvHomeEnabled } returns flowOf(true)
        every { activeProfileId } returns flowOf(1L) // 6B: the launcher publishes the active profile only
    }

    private fun repo(): TvHomeRepository {
        val seriesDao = mockk<SeriesDao> {
            coEvery { getEpisodeById(101) } returns episode
            coEvery { getSeriesById(10) } returns show
        }
        val planner = mockk<LauncherRecommendationPlanner>(relaxed = true) {
            coEvery { isVisibleToProfile(1, 1, MediaType.SERIES) } returns true
            coEvery { isCategoryVisibleToProfile(1, 100) } returns true
            coEvery { orderedEpisodes(10) } returns listOf(episode, episode.copy(id = 102, episodeNumber = 2))
            every { episodeStableKeyHash(show, episode) } returns 42L
            every { eligibleForWatchNext(any(), any()) } returns true
            every { isCompleted(any<Long>(), any()) } returns false
        }
        val customize = mockk<CustomizationStore> { every { observe(any(), any()) } returns flowOf(SectionCustomizations()) }
        return TvHomeRepository(
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), seriesDao,
            mockk(relaxed = true), programs, customize, settings, planner, mockk(relaxed = true),
        )
    }

    @Test fun `while it plays, a removed series is not published - its existing row is deleted instead`() {
        coEvery { settings.watchNextRemovedSeries(1) } returns setOf(WatchNextSuppression.seriesKey(show))
        runBlocking { repo().publishEpisodeProgress(1, 101, 600_000, 2_400_000) }
        coVerify { programs.delete(1, TvProviderSurface.WATCH_NEXT, MediaType.EPISODE, 42L) }
        coVerify(exactly = 0) { programs.upsert(any()) }
    }

    @Test fun `an unreadable list publishes nothing`() {
        coEvery { settings.watchNextRemovedSeries(1) } throws IllegalStateException("synthetic settings read failure")
        runBlocking { repo().publishEpisodeProgress(1, 101, 600_000, 2_400_000) }
        coVerify { programs.delete(1, TvProviderSurface.WATCH_NEXT, MediaType.EPISODE, 42L) }
        coVerify(exactly = 0) { programs.upsert(any()) }
    }
}
