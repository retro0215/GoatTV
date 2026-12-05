package tv.own.owntv.core.profiles

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.parser.XtProviderMetadata
import tv.own.owntv.features.versions.VersionOption
import tv.own.owntv.features.versions.VersionsUi

/**
 * Phase 10N: results that arrive late. Each case is held at one exact read that cannot be cancelled, and runs twice:
 * without a change, where the result must appear, and after the profile went away and came back, where it must not.
 * The profile id is the same again by then, so only [ProfileTransitions.epoch] can tell.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileTransitionLateResultsTest : ProfileTransitionFixture() {

    // ---- starts ----

    @Test fun `a movie by id, as from Home`() {
        val vm = movieVm()
        late(listOf("mpv ${film.streamUrl}"), emptyList(), { pause ->
            var first = true
            coEvery { movieDao.getById(film.id) } coAnswers { if (first) { first = false; pause() }; film }
        }, { vm.playById(film.id) }, { started.toList() })
    }

    @Test fun `a movie by id that Home waits for, which then opens no player`() {
        val vm = movieVm()
        var opened: Boolean? = null
        late<Boolean?>(true, null, { pause ->
            opened = null
            var first = true
            coEvery { movieDao.getById(film.id) } coAnswers { if (first) { first = false; pause() }; film }
        }, { background.launch { opened = vm.playByIdAsync(film.id) } }, { opened.takeIf { it == true } })
        assertEquals("told not to open it", false, opened)
    }

    @Test fun `a movie from Search, at its saved place`() {
        val vm = movieVm()
        coEvery { progressDao.get(any(), any(), any()) } returns null
        late(listOf("mpv ${film.streamUrl}"), emptyList(), { pause ->
            var first = true
            coEvery { progressDao.get(any(), any(), any()) } coAnswers { if (first) { first = false; pause() }; null }
        }, { vm.playWithSavedPosition(film) }, { started.toList() })
    }

    @Test fun `a movie and an episode that always open outside the app`() {
        every { settings.externalPlayerMovies } returns flowOf(true)
        every { settings.externalPlayerSeries } returns flowOf(true)
        val ep = episode(cartoon, 1)
        val movies = movieVm(); val series = seriesVm()
        fun holdLastRead(pause: suspend () -> Unit) {
            var reads = 0
            coEvery { sourceDao.getById(any()) } coAnswers { if (++reads == 2) pause(); source(firstArg()) }
        }
        late(listOf("external ${film.streamUrl}"), emptyList(), ::holdLastRead, { movies.play(film) }, { started.toList() })
        late(listOf("external ${ep.streamUrl}"), emptyList(), ::holdLastRead, { series.playEpisodeQueue(cartoon, listOf(ep), ep) }, { started.toList() })
    }

    @Test fun `an episode from Home, from another version, and the next season`() {
        val ep = episode(cartoon, 1)
        val next = episode(cartoon, 2).copy(seasonNumber = 2)
        coEvery { seriesDao.getEpisodeById(any()) } returns ep
        every { seriesDao.episodesBySeries(any()) } returns flowOf(listOf(ep))
        coEvery { seriesDao.episodesBySeriesOnce(any()) } returns listOf(ep, next)
        coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } returns null
        val ended = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        every { player.queueEnded } returns ended
        val vm = seriesVm()
        late(listOf("queue ${ep.streamUrl}"), emptyList(), { pause ->
            coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } coAnswers { pause(); null }
        }, { vm.playFromHome(cartoon.id, ep.id) }, { started.toList() })
        fun holdEpisodes(pause: suspend () -> Unit) {
            coEvery { seriesDao.episodesBySeriesOnce(any()) } coAnswers { pause(); listOf(ep, next) }
        }
        late(listOf("queue ${ep.streamUrl}"), emptyList(), ::holdEpisodes, { vm.playEpisodeOf(cartoon, ep, 0) }, { started.toList() })
        every { player.currentMediaContentKey } returns tv.own.owntv.core.player.enginePinKey(cartoon.sourceId, "EPISODE", ep.remoteId)
        every { player.currentMediaUrl } returns ep.streamUrl
        late(listOf("queue ${next.streamUrl}"), emptyList(), { pause ->
            vm.playEpisodeQueue(cartoon, listOf(ep), ep); settle() // playing its only episode of the season
            started.clear()
            holdEpisodes(pause)
        }, { ended.tryEmit(Unit) }, { started.toList() })
    }

    @Test fun `a channel by id`() {
        val vm = liveVm()
        fun holdFirstRead(pause: suspend () -> Unit) {
            var first = true
            coEvery { channelDao.getById(bbc.id) } coAnswers { if (first) { first = false; pause() }; bbc }
        }
        late(listOf("exo ${bbc.streamUrl}"), emptyList(), ::holdFirstRead, { vm.ensurePlayingById(bbc.id) }, { started.toList() })
        var opened: Boolean? = null
        late<Boolean?>(true, null, { opened = null; holdFirstRead(it) }, { background.launch { opened = vm.ensurePlayingByIdAsync(bbc.id) } }, { opened.takeIf { it == true } })
        assertEquals("told not to open a player", false, opened)
    }

    // ---- lists, details and choices ----

    @Test fun `the player's channel list, opened by category or built for a channel`() {
        coEvery { channelDao.snapshotByCategoryManual(any(), any(), any(), any()) } returns listOf(bbc)
        val vm = liveVm()
        fun holdList(pause: suspend () -> Unit) {
            coEvery { channelDao.snapshotByCategoryManual(any(), any(), any(), any()) } coAnswers { pause(); listOf(bbc) }
        }
        late(listOf(bbc), emptyList(), ::holdList, { vm.loadChannelsForCategory(news.id) }, { vm.zapChannels.value })
        late(listOf(bbc), emptyList(), { pause -> holdList(pause) }, { vm.watchFromGuide(bbc) }, { vm.zapChannels.value })
    }

    @Test fun `a series page's plot, and where the customer left off`() {
        val info = mockk<XtProviderMetadata>()
        val ep = episode(adultShow, 7).copy(seasonNumber = 3)
        every { seriesDao.episodesBySeries(any()) } returns flowOf(listOf(ep))
        coEvery { progressDao.lastWatchedEpisodeId(any(), any()) } returns ep.id
        val vm = seriesVm()
        late<XtProviderMetadata?>(info, null, { pause ->
            coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } coAnswers { pause(); info }
        }, { vm.openSeries(adultShow) }, { vm.openedSeriesMeta.value })
        coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } returns info
        vm.closeSeries()
        late(3 to ep.id, 1 to null, { pause ->
            coEvery { progressDao.lastWatchedEpisodeId(any(), any()) } coAnswers { pause(); ep.id }
        }, { vm.openSeries(adultShow) }, { vm.selectedSeason.value to vm.lastPlayedEpisodeId.value })
    }

    @Test fun `alternate versions of a movie and a series`() {
        val movies = movieVm(); val series = seriesVm()
        late<Boolean?>(true, null, { pause ->
            coEvery { versions.movieVersions(any()) } coAnswers { pause(); emptyList() }
        }, { movies.loadVersions(adultFilm) }, { movies.versions.value?.ready?.takeIf { it } })
        coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } returns null
        late<Boolean?>(true, null, { pause ->
            coEvery { versions.seriesVersions(any()) } coAnswers { pause(); emptyList() }
        }, { series.loadSeriesVersions(adultShow) }, { series.seriesVersions.value?.ready?.takeIf { it } })
    }

    @Test fun `a movie version chosen by the parent is neither saved nor played`() {
        val option = mockk<VersionOption>(relaxed = true) { every { itemId } returns adultFilm.id }
        val ui = mockk<VersionsUi>(relaxed = true) { every { options } returns listOf(option) }
        val done = mutableListOf<String>()
        coEvery { settings.setVersionChoice(any(), any(), any()) } answers { done += "saved for ${firstArg<Long>()}" }
        val vm = movieVm()
        late(listOf("saved for 1", "plays"), emptyList(), { pause ->
            done.clear()
            coEvery { movieDao.getById(adultFilm.id) } coAnswers { pause(); adultFilm }
        }, { vm.chooseVersion(ui, option) { _, _ -> done += "plays" } }, { done.toList() })
    }

    @Test fun `the Guide's channels`() {
        val vm = epgVm()
        late(2, 0, { pause ->
            coEvery { channelDao.byIds(any()) } coAnswers { pause(); listOf(bbc, adultCh) }
        }, { vm.load() }, { vm.state.value.channels.size })
    }

    @Test fun `the Guide loads again by itself when it is on screen`() {
        val vm = epgVm()
        answer(PARENT); answer(KIDS)
        vm.setScreenVisible(true)
        vm.load()
        settleUntil("the parent's guide") { vm.state.value.channels.size == 2 }
        switchTo(KIDS)
        assertTrue(vm.state.value.channels.none { it.id == adultCh.id })
        settleUntil("the Kids guide") { vm.state.value.channels.map { it.name } == listOf("BBC") }
    }
}
