package tv.own.owntv.features.live

import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.features.settings.data.SettingsRepository.SortMode
import java.io.File

/**
 * Phase 10O (SERIES-AZ-ORDER-001): with A–Z chosen, a category folder was still shown in provider order in Live TV,
 * Movies and Series (the A–Z queries were unused since eb31a793). A–Z is A–Z in a folder now; every other sort and the
 * manual order (Playlist sort) are unchanged.
 */
class FolderAlphaOrderTest {
    private val channels = mockk<ChannelDao>(relaxed = true)

    private fun page(sort: SortMode, manual: Boolean) =
        livePagingSource(LiveKey.Folder(7), 1, listOf(1), "", sort, channels, mockk(relaxed = true), { "ctx" }, { manual })

    @Test fun `Live - A-Z in a folder is A-Z, with or without a manual order`() {
        page(SortMode.ALPHA, manual = false)
        page(SortMode.ALPHA, manual = true)
        verify(exactly = 2) { channels.pagingByCategoryAlpha(7) }
        verify(exactly = 0) { channels.pagingByCategory(any()) }
        verify(exactly = 0) { channels.pagingByCategoryManual(any(), any(), any()) }
    }

    @Test fun `Live - Playlist order is unchanged, manual order included`() {
        page(SortMode.PLAYLIST, manual = false)
        page(SortMode.PLAYLIST, manual = true)
        verify(exactly = 1) { channels.pagingByCategory(7) }
        verify(exactly = 1) { channels.pagingByCategoryManual(7, 1, "ctx") }
        verify(exactly = 0) { channels.pagingByCategoryAlpha(any()) }
    }

    private fun src(path: String) = (File("src/main/java/tv/own/owntv/$path").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$path")).readText()

    @Test fun `Movies and Series - the folder branch takes A-Z before provider and manual order`() {
        for ((vm, dao) in listOf("features/movies/MovieViewModel.kt" to "movieDao", "features/series/SeriesViewModel.kt" to "seriesDao")) {
            val folder = src(vm).substringAfter("is LiveKey.Folder -> {").substringBefore("} else when (key)")
            val alpha = folder.indexOf("sort == SettingsRepository.SortMode.ALPHA -> catalogOnly($dao.pagingByCategoryAlpha(key.id))")
            assertTrue(vm, alpha >= 0)
            assertTrue(vm, alpha < folder.indexOf("$dao.pagingByCategory(key.id)") && alpha < folder.indexOf("$dao.pagingByCategoryManual("))
        }
    }

    @Test fun `the A-Z folder queries are stable across pages for equal names`() {
        for ((dao, table) in listOf("ChannelDao" to "channels", "MovieDao" to "movies", "SeriesDao" to "series")) {
            assertTrue(dao, src("core/database/dao/$dao.kt").contains("SELECT * FROM $table WHERE categoryId = :categoryId ORDER BY name ASC, id ASC"))
        }
    }
}
