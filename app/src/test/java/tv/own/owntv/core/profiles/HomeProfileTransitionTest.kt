package tv.own.owntv.core.profiles

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.HistoryDao
import tv.own.owntv.core.database.dao.TrendingDao
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.promotions.HomePromotionRepository
import tv.own.owntv.features.home.HomeUiState
import tv.own.owntv.features.home.HomeViewModel

/**
 * Phase 10N: Home when the active profile changes, with the real view model. Its promotions client is replaced before
 * the view model exists, so nothing is ever requested from the backend.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeProfileTransitionTest : ProfileTransitionFixture() {

    private val historyDao = mockk<HistoryDao>(relaxed = true)
    private val trendingDao = mockk<TrendingDao>(relaxed = true)

    @Before fun noBackend() {
        mockkConstructor(HomePromotionRepository::class)
        coEvery { anyConstructed<HomePromotionRepository>().fetchEligiblePromotions() } returns emptyList()
        every { trendingDao.observeAllItems() } returns flow { }
    }

    @After fun restore() = unmockkConstructor(HomePromotionRepository::class)

    private fun homeVm() = HomeViewModel(
        planner = mockk(relaxed = true), movieDao = movieDao, seriesDao = seriesDao, channelDao = channelDao,
        categoryDao = categoryDao, customize = customize, sourceDao = sourceDao, settings = settings, profileDao = profileDao,
        heroPreviewEngine = mockk(relaxed = true), epgSourceStore = mockk(relaxed = true), epgDao = epgDao,
        historyDao = historyDao, progressDao = progressDao, metadata = mockk(relaxed = true), trendingDao = trendingDao,
        providerMetadataDao = mockk(relaxed = true), movieRepository = mockk(relaxed = true),
        seriesRepository = mockk(relaxed = true), catalogChanges = mockk(relaxed = true), transitions = transitions,
    ).kept()

    /** Rows as the parent's load leaves them. */
    @Suppress("UNCHECKED_CAST")
    private fun HomeViewModel.showParentRows() {
        val state = HomeViewModel::class.java.getDeclaredField("_uiState").apply { isAccessible = true }.get(this) as MutableStateFlow<HomeUiState>
        state.value = HomeUiState(topRatedMovies = listOf(film, adultFilm), recentLive = listOf(adultCh), profileId = PARENT)
    }

    @Test fun `home - the parent's rows leave at once, even while the Kids rules load`() {
        val slow = gate()
        every { customize.observe(KIDS, any()) } answers { flow { slow.await(); emit(SectionCustomizations()) } }
        val vm = homeVm()
        vm.showParentRows(); settle()
        assertEquals("shown to the parent", 2, vm.uiState.value.topRatedMovies.size)
        switchTo(KIDS)
        assertEquals(HomeUiState(), vm.uiState.value)
    }

    @Test fun `home - the Continue shortcut drops the parent's title at once, and a late one never returns`() {
        val parentHistory = WatchHistoryEntity(profileId = PARENT, mediaType = MediaType.MOVIE, itemId = adultFilm.id)
        val kidsHistory = parentHistory.copy(profileId = KIDS, itemId = film.id)
        val slow = gate()
        val parentAgain = MutableStateFlow(parentHistory)
        every { historyDao.observeMostRecent(PARENT) } returns parentAgain
        every { historyDao.observeMostRecent(KIDS) } returns flowOf(kidsHistory)
        coEvery { progressDao.get(any(), any(), any()) } returns null
        val vm = homeVm()
        watch(vm.continueTarget)
        assertEquals(adultFilm.name, vm.continueTarget.value?.name)

        // The parent's entry is being resolved again when the profile changes, in a read that cannot be cancelled.
        coEvery { movieDao.getById(adultFilm.id) } coAnswers { withContext(NonCancellable) { slow.await() }; adultFilm }
        parentAgain.value = parentHistory.copy(watchedAt = parentHistory.watchedAt + 1); settle()
        switchTo(KIDS)
        assertEquals("their own, without waiting for the parent's read", film.name, vm.continueTarget.value?.name)
        slow.complete(Unit); settle()
        assertEquals("the parent's late answer is dropped", film.name, vm.continueTarget.value?.name)
    }
}
