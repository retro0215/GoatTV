package tv.own.owntv.core.profiles

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.features.live.LiveKey

/**
 * Phase 10O Stage 6A — CHILD-FOLDER-COUNT-001 (P1) and PROFILE-BROWSE-ISOLATION-001, reproduced the way the device
 * showed them (2026-12-04): a parent selects a folder, then the profile is switched WITHOUT restarting the app (the
 * view models outlive the switch). Playlist 1 is the family's; playlist 7 is the parent's only.
 *
 * Before the fix the Kids profile kept the parent's folder: the header showed its raw item count under "Favorites",
 * and a folder of playlist 7 even listed its titles.
 */
class ChildFolderSwitchTest : ProfileTransitionFixture() {
    private val lateNightLive = CategoryEntity(id = 3, sourceId = 7, mediaType = MediaType.LIVE, name = "Late night", remoteId = "ll")
    private val lateNightMovies = CategoryEntity(id = 12, sourceId = 7, mediaType = MediaType.MOVIE, name = "Late night", remoteId = "lm")
    private val lateNightSeries = CategoryEntity(id = 22, sourceId = 7, mediaType = MediaType.SERIES, name = "Late night", remoteId = "ls")
    private val lateFilm = film.copy(id = 3, sourceId = 7, categoryId = 12, name = "Late film", remoteId = "3")
    private val films = listOf(film, adultFilm, lateFilm)

    @Before fun playlistsOwnTheirCategories() {
        every { categoryDao.observe(any(), any()) } answers {
            val ids = firstArg<List<Long>>()
            val (family, own7) = when (secondArg<MediaType>()) {
                MediaType.LIVE -> listOf(news, adultLive) to lateNightLive
                MediaType.MOVIE -> listOf(drama, adultMovies) to lateNightMovies
                else -> listOf(cartoons, adultSeries) to lateNightSeries
            }
            flowOf((if (1L in ids) family else emptyList()) + (if (7L in ids) listOf(own7) else emptyList()))
        }
        // Folder sizes are 100 + the folder id, so a leaked folder count is recognisable; All (filtered) is 1.
        every { movieDao.countByCategory(any()) } answers { flowOf(100 + firstArg<Long>().toInt()) }
        every { seriesDao.countByCategory(any()) } answers { flowOf(100 + firstArg<Long>().toInt()) }
        every { channelDao.countByCategory(any()) } answers { flowOf(100 + firstArg<Long>().toInt()) }
        every { movieDao.countAllExcluding(any(), any()) } returns flowOf(1)
        every { seriesDao.countAllExcluding(any(), any()) } returns flowOf(1)
        every { channelDao.countAllExcluding(any(), any()) } returns flowOf(1)
        every { movieDao.countAll(any()) } answers { flowOf(films.count { it.sourceId in firstArg<List<Long>>() }) }
        every { movieDao.pagingByCategory(any()) } answers {
            val id = firstArg<Long>()
            page(films.filter { it.categoryId == id }, listOf(1L, 7L)) { it.sourceId }
        }
        // The fixture's Movies sort is A–Z, so a folder pages through the A–Z query (SERIES-AZ-ORDER-001).
        every { movieDao.pagingByCategoryAlpha(any()) } answers {
            val id = firstArg<Long>()
            page(films.filter { it.categoryId == id }.sortedWith(compareBy({ it.name }, { it.id })), listOf(1L, 7L)) { it.sourceId }
        }
        every { movieDao.pagingAll(any()) } answers { page(films, firstArg()) { it.sourceId } }
    }

    // ---- Movies: what the Kids profile is shown after the parent's folder ----

    @Test fun `the parent's adult folder is gone the moment Kids takes over - label, list and count`() {
        val vm = movieVm()
        answer(PARENT); answer(KIDS)
        watch(vm.selectedKey); watch(vm.count)
        val rows = Rows(vm.movies)
        vm.select(LiveKey.Folder(adultMovies.id)); elapse(1_000)
        assertEquals(LiveKey.Folder(adultMovies.id), vm.selectedKey.value)
        assertEquals(111, vm.count.value)
        assertEquals(listOf(adultFilm), rows.items)

        switchTo(KIDS); elapse(1_000)
        assertEquals("Kids starts on its own All", LiveKey.All, vm.selectedKey.value)
        assertEquals("All's count, not the adult folder's", 1, vm.count.value)
        assertEquals(listOf(film), rows.items)
    }

    @Test fun `a folder of a playlist Kids does not have never lists its titles or its count`() {
        val vm = movieVm()
        answerPlaylists(PARENT, 1, 7); answer(KIDS)
        watch(vm.selectedKey); watch(vm.count)
        val rows = Rows(vm.movies)
        vm.select(LiveKey.Folder(lateNightMovies.id)); elapse(1_000)
        assertEquals(listOf(lateFilm), rows.items)
        assertEquals(112, vm.count.value)

        switchTo(KIDS); elapse(1_000)
        assertEquals(LiveKey.All, vm.selectedKey.value)
        assertFalse("the device showed this card on Kids before the fix", lateFilm in rows.items)
        assertEquals(listOf(film), rows.items)
        assertEquals(1, vm.count.value)
    }

    @Test fun `even a selection that slipped through is not used for a profile that may not open it`() {
        val vm = movieVm()
        answer(KIDS); switchTo(KIDS)
        watch(vm.selectedKey); watch(vm.count)
        val rows = Rows(vm.movies)
        vm.select(LiveKey.Folder(lateNightMovies.id)); elapse(1_000) // not in Kids' rail (e.g. a stale key)
        assertEquals(LiveKey.All, vm.selectedKey.value)
        assertEquals(1, vm.count.value)
        assertEquals(listOf(film), rows.items)
        vm.select(LiveKey.Folder(adultMovies.id)); elapse(1_000) // adult: hidden for Kids
        assertEquals(LiveKey.All, vm.selectedKey.value)
        assertEquals(listOf(film), rows.items)
    }

    @Test fun `a harmless folder of a shared playlist does not follow the switch either`() {
        val vm = movieVm()
        answer(PARENT); answer(KIDS)
        watch(vm.selectedKey)
        vm.select(LiveKey.Folder(drama.id)); elapse(1_000)
        switchTo(KIDS); elapse(1_000)
        assertEquals(LiveKey.All, vm.selectedKey.value)
    }

    // ---- Series and Live TV: the same rule ----

    @Test fun `Series and Live TV drop the parent's folder and its count on a switch`() {
        val series = seriesVm(); val live = liveVm()
        answerPlaylists(PARENT, 1, 7); answer(KIDS)
        watch(series.selectedKey); watch(series.count); watch(live.selectedKey); watch(live.count)
        series.select(LiveKey.Folder(adultSeries.id)); live.select(LiveKey.Folder(lateNightLive.id)); elapse(1_000)
        assertEquals(121, series.count.value)
        assertEquals(103, live.count.value)

        switchTo(KIDS); elapse(1_000)
        assertEquals(LiveKey.All, series.selectedKey.value)
        assertEquals(1, series.count.value)
        assertEquals(LiveKey.All, live.selectedKey.value)
        assertEquals(1, live.count.value)
    }

    // ---- per-profile remembered category (PROFILE-BROWSE-ISOLATION-001) ----

    @Test fun `each profile gets its own remembered category back and Kids never adopts the device-wide one`() {
        every { settings.rememberCategoryMovies } returns flowOf(true)
        coEvery { settings.lastCategory(MediaType.MOVIE, PARENT, any()) } returns "FOLDER:${adultMovies.id}"
        coEvery { settings.lastCategory(MediaType.MOVIE, KIDS, any()) } returns "FOLDER:${drama.id}"
        val vm = movieVm()
        answer(PARENT); answer(KIDS)
        watch(vm.selectedKey); elapse(6_000)
        assertEquals(LiveKey.Folder(adultMovies.id), vm.selectedKey.value)

        switchTo(KIDS); elapse(6_000)
        assertEquals(LiveKey.Folder(drama.id), vm.selectedKey.value)
        coVerify { settings.lastCategory(MediaType.MOVIE, PARENT, adoptLegacy = true) }
        coVerify { settings.lastCategory(MediaType.MOVIE, KIDS, adoptLegacy = false) }
        coVerify(exactly = 0) { settings.lastCategory(MediaType.MOVIE, KIDS, adoptLegacy = true) }
    }

    @Test fun `a remembered folder Kids may not open is not restored`() {
        every { settings.rememberCategoryMovies } returns flowOf(true)
        coEvery { settings.lastCategory(MediaType.MOVIE, any(), any()) } returns "FOLDER:${adultMovies.id}"
        val vm = movieVm()
        answer(KIDS); switchTo(KIDS)
        watch(vm.selectedKey); elapse(6_000)
        assertEquals(LiveKey.All, vm.selectedKey.value)
    }

    @Test fun `a pick made just before a switch is remembered for the profile that made it`() {
        val vm = movieVm()
        answer(PARENT); answer(KIDS)
        watch(vm.selectedKey)
        vm.select(LiveKey.Folder(drama.id)); elapse(100) // well inside the save debounce
        switchTo(KIDS); elapse(2_000)
        coVerify { settings.setLastCategory(MediaType.MOVIE, PARENT, "FOLDER:${drama.id}") }
        coVerify(exactly = 0) { settings.setLastCategory(MediaType.MOVIE, KIDS, any()) }
    }

    @Test fun `the profile change itself is never remembered as a pick`() {
        val vm = movieVm()
        answer(PARENT); answer(KIDS)
        watch(vm.selectedKey)
        switchTo(KIDS); elapse(2_000)
        coVerify(exactly = 0) { settings.setLastCategory(any(), any(), any()) }
    }
}
