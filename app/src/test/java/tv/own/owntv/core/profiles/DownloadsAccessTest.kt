package tv.own.owntv.core.profiles

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.features.downloads.DownloadsViewModel

/**
 * Phase 10O Stage 6B (DOWNLOADS-ACCESS-001): a download is listed and played under the same rules as the title in
 * Movies: hidden category, playlist no longer assigned to the profile, another profile's download. Before, only the
 * Kids adult rule was asked, so all of these still listed and played.
 */
class DownloadsAccessTest : ProfileTransitionFixture() {

    private fun download(profile: Long, id: Long) = mockk<DownloadEntity>(relaxed = true) {
        every { profileId } returns profile
        every { this@mockk.id } returns id
        every { itemId } returns film.id
        every { mediaType } returns MediaType.MOVIE
        every { filePath } returns "/downloads/$id"
        every { title } returns "Film"
    }

    private val mine = download(PARENT, 1)
    private val listed = MutableStateFlow(listOf(mine))
    private val downloadDao = mockk<tv.own.owntv.core.database.dao.DownloadDao>(relaxed = true)

    private fun vm(): DownloadsViewModel {
        every { downloadDao.observeForProfile(any()) } returns listed
        every { settings.externalPlayerFor(any()) } returns flowOf(false)
        coEvery { movieDao.getById(film.id) } returns film
        return DownloadsViewModel(
            downloadDao = downloadDao, movieDao = movieDao, seriesDao = seriesDao, categoryDao = categoryDao, profileDao = profileDao,
            sourceDao = sourceDao, customize = customize, settings = settings, downloadManager = mockk(relaxed = true), player = player,
            externalPlayerLauncher = external, subtitleController = subtitles, metadata = metadata, transitions = transitions,
        ).kept()
    }

    private fun titles(vm: DownloadsViewModel) = vm.downloads.value.map { it.title }

    @Test fun `an allowed download lists and plays, as before`() {
        val vm = vm()
        watchList(vm)
        assertEquals(listOf("Film"), titles(vm))
        vm.play(mine); settle()
        assertEquals(listOf("mpv /downloads/1"), started)
    }

    @Test fun `a download whose category the profile hid neither lists nor plays`() {
        customizations.value = mapOf((PARENT to MediaType.MOVIE) to SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(drama))))
        val vm = vm()
        watchList(vm)
        assertEquals(emptyList<String>(), titles(vm))
        vm.play(mine); vm.playExternal(mine); settle()
        assertEquals(emptyList<String>(), started)
    }

    @Test fun `a download from a playlist no longer assigned to the profile neither lists nor plays`() {
        coEvery { sourceDao.sourceIdsForProfile(PARENT) } returns listOf(7L)
        val vm = vm()
        watchList(vm)
        assertEquals(emptyList<String>(), titles(vm))
        vm.play(mine); settle()
        assertEquals(emptyList<String>(), started)
    }

    @Test fun `another profile's download is never played from a stale press`() {
        val vm = vm()
        vm.play(download(KIDS, 2)); settle()
        assertEquals(emptyList<String>(), started)
    }

    private fun watchList(vm: DownloadsViewModel) {
        background.launch { vm.downloads.collect { } }
        settle()
    }
}
