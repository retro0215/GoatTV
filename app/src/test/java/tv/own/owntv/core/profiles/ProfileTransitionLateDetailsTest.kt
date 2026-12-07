package tv.own.owntv.core.profiles

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.database.entity.EpgChannelEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.features.downloads.DownloadsViewModel
import tv.own.owntv.features.versions.VersionOption
import tv.own.owntv.features.versions.VersionsUi
import tv.own.owntv.player.EnginePreference
import tv.own.owntv.player.OwnTVPlayer

/** Phase 10N: more late results (see [ProfileTransitionLateResultsTest]): what is around the playback itself. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileTransitionLateDetailsTest : ProfileTransitionFixture() {

    @Test fun `a movie and an episode sent outside the app by hand`() {
        val ep = episode(cartoon, 1)
        val movies = movieVm(); val series = seriesVm()
        fun holdLastRead(pause: suspend () -> Unit) {
            var reads = 0
            coEvery { sourceDao.getById(any()) } coAnswers { if (++reads == 2) pause(); source(firstArg()) }
        }
        late(listOf("external ${film.streamUrl}"), emptyList(), ::holdLastRead, { movies.playExternal(film) }, { started.toList() })
        late(listOf("external ${ep.streamUrl}"), emptyList(), ::holdLastRead, { series.playEpisodeExternal(ep) }, { started.toList() })
    }

    @Test fun `a download sent outside the app by hand`() {
        val download = mockk<DownloadEntity>(relaxed = true) {
            every { profileId } returns PARENT
            every { itemId } returns film.id
            every { mediaType } returns MediaType.MOVIE
            every { filePath } returns "/downloads/1"
        }
        val vm = DownloadsViewModel(
            downloadDao = mockk(relaxed = true), movieDao = movieDao, seriesDao = seriesDao, categoryDao = categoryDao,
            profileDao = profileDao, sourceDao = sourceDao, customize = customize, settings = settings, downloadManager = mockk(relaxed = true),
            player = player, externalPlayerLauncher = external, subtitleController = subtitles, metadata = metadata,
            transitions = transitions,
        ).kept()
        late(listOf("external /downloads/1"), emptyList(), { pause ->
            coEvery { movieDao.getById(any()) } coAnswers { pause(); film }
        }, { vm.playExternal(download) }, { started.toList() })
    }

    /** What the player's subtitle search is for: "movie 1", "episode 1", or nothing. */
    private var subtitlesFor: String? = null
    private fun followSubtitles() {
        every { subtitles.clear() } answers { subtitlesFor = null }
        every { subtitles.setMovie(any(), any(), any(), any()) } answers { subtitlesFor = "movie" }
        every { subtitles.setEpisode(any(), any(), any(), any(), any()) } answers { subtitlesFor = "episode" }
    }

    @Test fun `the subtitle search for a movie, an episode and a download`() {
        followSubtitles()
        val ep = episode(cartoon, 1)
        val movies = movieVm(); val series = seriesVm()
        coEvery { metadata.resolveSeries(any(), any()) } returns null
        late<String?>("movie", null, { pause ->
            coEvery { metadata.resolveMovie(any(), any()) } coAnswers { pause(); null }
        }, { movies.play(film) }, { subtitlesFor })
        late<String?>("episode", null, { pause ->
            coEvery { metadata.resolveSeries(any(), any()) } coAnswers { pause(); null }
        }, { series.playEpisodeQueue(cartoon, listOf(ep), ep) }, { subtitlesFor })

        every { settings.externalPlayerFor(any()) } returns flowOf(false)
        val download = mockk<DownloadEntity>(relaxed = true) {
            every { profileId } returns PARENT
            every { itemId } returns film.id
            every { mediaType } returns MediaType.MOVIE
            every { filePath } returns "/downloads/1"
        }
        val downloads = DownloadsViewModel(
            downloadDao = mockk(relaxed = true), movieDao = movieDao, seriesDao = seriesDao, categoryDao = categoryDao,
            profileDao = profileDao, sourceDao = sourceDao, customize = customize, settings = settings, downloadManager = mockk(relaxed = true),
            player = player, externalPlayerLauncher = external, subtitleController = subtitles, metadata = metadata,
            transitions = transitions,
        ).kept()
        late<String?>("movie", null, { pause ->
            coEvery { metadata.resolveMovie(any(), any()) } coAnswers { pause(); null }
        }, { downloads.play(download) }, { subtitlesFor })
    }

    @Test fun `the Guide's match results, for one channel and for all`() {
        val vm = epgVm()
        coEvery { channelDao.allForSources(any(), any()) } returns emptyList()
        fun holdCandidates(pause: suspend () -> Unit) {
            coEvery { epgDao.listEpgChannels(any(), any(), any()) } coAnswers {
                pause()
                listOf(EpgChannelEntity(sourceId = 1, epgChannelId = "zz", displayName = "Quite different"))
            }
        }
        late(true, false, ::holdCandidates, { vm.autoMatchOne(adultCh) }, { vm.matchSummary.value != null || vm.review.value.isNotEmpty() })
        late(true, false, ::holdCandidates, { vm.autoMatchEpg() }, { vm.matchSummary.value != null || vm.review.value.isNotEmpty() })
    }

    @Test fun `the Guide's category filter`() {
        for (switched in listOf(false, true)) {
            val vm = epgVm()
            watch(vm.guideCategories)
            answer(PARENT); answer(KIDS)
            vm.setCategoryFilter(null)
            vm.load()
            settleUntil("the guide") { vm.state.value.channels.size == 2 && !vm.state.value.loading && !vm.state.value.refreshing }
            val slow = gate()
            var held = false
            var reads = 0
            coEvery { profileDao.getById(PARENT) } coAnswers {
                if (++reads == 1) { held = true; withContext(NonCancellable) { slow.await() } }
                tv.own.owntv.core.database.entity.ProfileEntity(id = PARENT, name = "P", avatarColor = 0)
            }
            val before = allJobs()
            vm.setCategoryFilter(vm.guideCategories.value.first { it.name == news.name }.key)
            settleUntil("the held read") { held }
            val begun = allJobs() - before
            if (switched) { switchTo(KIDS); switchTo(PARENT) }
            slow.complete(Unit)
            if (switched) settleUntil("everything begun to end") { begun.all { it.isCompleted } }
            else settleUntil("the filtered guide") { vm.state.value.channels == listOf(bbc) }
            assertEquals("switched=$switched", if (switched) emptyList() else listOf(bbc), vm.state.value.channels)
            assertTrue("switched=$switched", !switched || !vm.state.value.refreshing)
        }
    }

    @Test fun `the channel remembered from the last visit`() {
        every { settings.rememberLastLive } returns flowOf(true)
        coEvery { settings.lastLiveChannel(any(), any()) } returns bbc.id
        for (switched in listOf(false, true)) {
            val slow = gate()
            var held = false
            coEvery { channelDao.getById(bbc.id) } coAnswers { held = true; withContext(NonCancellable) { slow.await() }; bbc }
            val vm = liveVm()
            answer(PARENT); answer(KIDS)
            settleUntil("the held read") { held }
            if (switched) { switchTo(KIDS); switchTo(PARENT) }
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) null else bbc, vm.previewChannel.value)
        }
    }

    @Test fun `an engine switch to ExoPlayer, waiting for mpv to let go`() {
        every { settings.liveEnginePreference } returns flowOf(EnginePreference.MPV_FIRST)
        for (switched in listOf(false, true)) {
            activeProfile.value = PARENT; settle()
            val vm = liveVm()
            answer(PARENT); answer(KIDS)
            vm.watchFullscreen(bbc, listOf(bbc)); elapse(OwnTVPlayer.SURFACE_HANDOFF_MS)
            assertEquals("mpv ${bbc.streamUrl}", started.last())
            started.clear()
            vm.toggleForceMpv(); settle() // now in the hand-over pause
            assertEquals(emptyList<String>(), started)
            if (switched) { switchTo(KIDS); vm.onChannelFocused(bbc) }
            elapse(OwnTVPlayer.SURFACE_HANDOFF_MS)
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("exo ${bbc.streamUrl}"), started)
        }
    }

    // ---- the series page ----

    @Test fun `a series page opened by id, by an episode, and by Home`() {
        val ep = episode(cartoon, 1)
        coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } returns null
        coEvery { seriesDao.getEpisodeById(any()) } returns ep
        every { seriesDao.episodesBySeries(any()) } returns flowOf(listOf(ep))
        val vm = seriesVm()
        fun holdShow(pause: suspend () -> Unit) {
            var first = true
            coEvery { seriesDao.getSeriesById(cartoon.id) } coAnswers { if (first) { first = false; pause() }; cartoon }
        }
        late<SeriesEntity?>(cartoon, null, ::holdShow, { vm.openSeriesById(cartoon.id) }, { vm.openedSeries.value })
        late<SeriesEntity?>(cartoon, null, ::holdShow, { vm.playEpisodeQueue(cartoon, listOf(ep), ep) }, { vm.openedSeries.value })
        var opened: Boolean? = null
        late<Boolean?>(true, null, { opened = null; holdShow(it) }, {
            background.launch { opened = vm.playFromHomeAsync(cartoon.id, ep.id) }
        }, { opened.takeIf { it == true } })
        assertEquals("told not to open a player", false, opened)
    }

    @Test fun `a version chosen for an episode by the parent is neither saved nor opened for Kids`() {
        val ep = episode(cartoon, 1)
        coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } returns null
        val done = mutableListOf<String>()
        coEvery { settings.setVersionChoice(any(), any(), any(), any()) } answers { done += "saved for ${firstArg<Long>()}" }
        for (current in listOf(false, true)) for (switched in listOf(false, true)) {
            val case = "current=$current, switched=$switched"
            activeProfile.value = PARENT; settle()
            done.clear()
            val option = mockk<VersionOption>(relaxed = true) {
                every { itemId } returns ep.id; every { unavailable } returns null; every { isCurrent } returns current
            }
            val ui = mockk<VersionsUi>(relaxed = true) { every { options } returns listOf(option) }
            val slow = gate()
            var held = false
            coEvery { seriesDao.getEpisodeById(ep.id) } coAnswers { held = true; withContext(NonCancellable) { slow.await() }; ep }
            val vm = seriesVm()
            answer(PARENT); answer(KIDS)
            vm.chooseEpisodeVersion(ui, option) { _, _, _ -> done += "plays" }; settle()
            assertTrue(case, held && done.isEmpty())
            if (switched) switchTo(KIDS)
            slow.complete(Unit); settle()
            assertEquals(case, if (switched) emptyList() else if (current) listOf("plays") else listOf("saved for 1", "plays"), done)
            if (switched) assertNull(case, vm.openedSeries.value)
        }
    }

    @Test fun `another version of the open show chosen by the parent is neither saved nor opened for Kids`() {
        val target = cartoon.copy(id = 9, name = "Cartoon 4K")
        val ep = episode(target, 1)
        coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } returns null
        coEvery { seriesDao.episodesBySeriesOnce(any()) } returns listOf(ep)
        coEvery { progressDao.lastWatchedEpisodeId(any(), any()) } returns null
        val saved = mutableListOf<Long>()
        coEvery { settings.setVersionChoice(any(), any(), any(), any()) } answers { saved += firstArg<Long>() }
        val option = mockk<VersionOption>(relaxed = true) { every { itemId } returns target.id; every { isCurrent } returns false }
        val ui = mockk<VersionsUi>(relaxed = true)
        for (switched in listOf(false, true)) {
            activeProfile.value = PARENT; settle()
            saved.clear()
            val slow = gate()
            var held = false
            coEvery { seriesDao.getSeriesById(target.id) } coAnswers { held = true; withContext(NonCancellable) { slow.await() }; target }
            val vm = seriesVm()
            answer(PARENT); answer(KIDS)
            vm.openSeries(cartoon); settle()
            vm.switchSeriesVersion(ui, option, null); settle()
            assertTrue(held)
            if (switched) { switchTo(KIDS); vm.openSeries(cartoon); settle() } // Kids open the same show themselves
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf(PARENT), saved)
            assertEquals("switched=$switched", if (switched) cartoon else target, vm.openedSeries.value)
        }
    }

    // ---- what is saved, and what a missing profile sees ----

    @Test fun `an episode's position is saved for the profile that was watching`() {
        liveVm()
        val vm = seriesVm()
        val ep = episode(adultShow, 1)
        val saved = mutableListOf<Pair<Long, Long>>()
        coEvery { progressDao.save(any()) } answers { firstArg<PlaybackProgressEntity>().let { saved += it.profileId to it.positionMs } }
        answer(PARENT)
        vm.playEpisodeQueue(adultShow, listOf(ep), ep); settle()
        every { player.currentMediaContentKey } returns tv.own.owntv.core.player.enginePinKey(adultShow.sourceId, "EPISODE", ep.remoteId)
        every { player.currentMediaUrl } returns ep.streamUrl
        every { player.isLiveContent } returns false
        every { player.persistableVodProgress() } returns (40_000L to 600_000L)
        switchTo(KIDS)
        assertEquals(listOf(PARENT to 40_000L), saved)
        elapse(20_000)
        assertEquals("nothing more, and never for Kids", 1, saved.size)
    }

    @Test fun `a profile whose row is gone is shown nothing`() {
        val films = Rows(movieVm().movies)
        answer(PARENT); elapse(SEARCH_DEBOUNCE)
        assertEquals(2, films.items.size)
        profiles -= KIDS
        answer(KIDS)
        switchTo(KIDS); elapse(SEARCH_DEBOUNCE)
        assertEquals(0, films.items.size)
    }

    @Test fun `recently watched follows the Kids rules even for a channel in their own history`() {
        every { channelDao.recentlyWatched(any(), any()) } returns flowOf(listOf(bbc, adultCh))
        val vm = liveVm()
        watch(vm.recentlyWatched)
        answer(PARENT); answer(KIDS)
        assertEquals(listOf(bbc, adultCh), vm.recentlyWatched.value)
        switchTo(KIDS)
        assertEquals(listOf(bbc), vm.recentlyWatched.value)
    }
}
