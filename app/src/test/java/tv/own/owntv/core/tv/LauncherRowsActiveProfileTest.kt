package tv.own.owntv.core.tv

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.dao.TvProviderProgramDao
import tv.own.owntv.core.database.entity.TvProviderProgramEntity
import tv.own.owntv.features.settings.data.SettingsRepository
import java.io.File

/**
 * Phase 10O Stage 6B (LAUNCHER-ROWS-KIDS-001): the Android TV launcher's Watch Next / Recent Live rows kept every
 * profile's items, so a parent's titles and posters showed on the launcher during a Kids session. Only the active
 * profile publishes now; the switch clears the others, and a refresh for another profile clears it.
 */
class LauncherRowsActiveProfileTest {
    private val parent = 1L
    private val kids = 2L
    private val active = MutableStateFlow(kids)
    private val programs = mockk<TvProviderProgramDao>(relaxed = true)
    private val settings = mockk<SettingsRepository>(relaxed = true) {
        every { androidTvHomeEnabled } returns flowOf(true)
        every { activeProfileId } returns active
    }
    private val parentRow = mockk<TvProviderProgramEntity>(relaxed = true) { every { providerProgramId } returns null }

    private fun repo() = TvHomeRepository(
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), programs, mockk(relaxed = true), settings, mockk(relaxed = true), mockk(relaxed = true),
    )

    @Test fun `only the active profile publishes, and switching clears every other profile`() {
        assertTrue(LauncherRows.publishes(kids, kids))
        assertFalse(LauncherRows.publishes(parent, kids))
        assertFalse("no active profile: nothing", LauncherRows.publishes(-1, -1))
        assertEquals(listOf(parent, 3L), LauncherRows.othersToClear(kids, listOf(parent, kids, 3L, parent)))
        assertEquals(emptyList<Long>(), LauncherRows.othersToClear(kids, listOf(kids)))
    }

    @Test fun `a parent's progress saved during a Kids session is not published`() {
        runBlocking {
            repo().publishMovieProgress(parent, 5, 600_000, 6_000_000)
            repo().publishEpisodeProgress(parent, 6, 600_000, 2_400_000)
            repo().refreshRecentLive(parent)
        }
        coVerify(exactly = 0) { programs.upsert(any()) }
        coVerify(exactly = 0) { programs.find(parent, any(), any(), any()) }
    }

    @Test fun `a refresh for a profile that is not active takes its rows off the launcher`() {
        coEvery { programs.getAllForProfile(parent) } returns listOf(parentRow)
        runBlocking { repo().refreshProfile(parent) }
        coVerify { programs.deleteForProfile(parent) }
        coVerify(exactly = 0) { programs.deleteForProfile(kids) }
    }

    @Test fun `wiring - the active profile's refresh clears the others before it publishes`() {
        val src = (File("src/main/java/tv/own/owntv/core/tv/TvHomeRepository.kt").takeIf(File::exists)
            ?: File("app/src/main/java/tv/own/owntv/core/tv/TvHomeRepository.kt")).readText()
        val refresh = src.substringAfter("suspend fun refreshProfile(").substringBefore("suspend fun clearProfile(")
        assertTrue(refresh.indexOf("othersToClear(active, tvProviderProgramDao.profileIdsWithRows())") in 0 until refresh.indexOf("refreshWatchNextLocked(profileId)"))
    }
}
