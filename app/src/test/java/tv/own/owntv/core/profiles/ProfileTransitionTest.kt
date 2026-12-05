package tv.own.owntv.core.profiles

import io.mockk.coEvery
import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.launcher.LauncherDeepLink
import tv.own.owntv.core.launcher.LauncherLaunchResolver
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.features.search.SearchIntent

/** Phase 10N: what each area shows and plays when the active profile changes. See [ProfileTransitionFixture]. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileTransitionTest : ProfileTransitionFixture() {

    // ---- A: the Live TV preview ----

    @Test fun `preview - the parent's channel never starts for Kids while the Kids playlists load`() {
        val vm = liveVm()
        answer(PARENT)
        vm.playPreview(adultCh); settle()
        assertEquals("it works for the parent", listOf("exo ${adultCh.streamUrl}"), started)
        started.clear()
        switchTo(KIDS)
        vm.playPreview(adultCh); vm.playPreview(bbc); settle()
        assertEquals(emptyList<String>(), started)
        answer(KIDS)
        vm.playPreview(adultCh); settle()
        assertEquals("refused once loaded, too", emptyList<String>(), started)
        vm.playPreview(bbc); settle()
        assertEquals("permitted previews return", listOf("exo ${bbc.streamUrl}"), started)
    }

    @Test fun `preview - hidden channels, hidden categories and other playlists never start`() {
        val vm = liveVm()
        answer(PARENT)
        vm.playPreview(bbc); settle()
        assertEquals(listOf("exo ${bbc.streamUrl}"), started)
        started.clear()
        vm.playPreview(foreignCh); settle()
        assertEquals("another playlist", emptyList<String>(), started)
        customizations.value = mapOf((PARENT to MediaType.LIVE) to SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.channel(bbc) to "BBC")))
        settle()
        vm.playPreview(bbc); settle()
        assertEquals("hidden channel", emptyList<String>(), started)
        customizations.value = mapOf((PARENT to MediaType.LIVE) to SectionCustomizations(hiddenCategories = setOf(CustomizeKeys.category(news))))
        settle()
        vm.playPreview(bbc); settle()
        assertEquals("hidden category", emptyList<String>(), started)
        customizations.value = emptyMap(); settle()
        vm.playPreview(bbc); settle()
        assertEquals(listOf("exo ${bbc.streamUrl}"), started)
    }

    @Test fun `preview - the focused channel is forgotten, so its delayed start has nothing to play`() {
        val vm = liveVm()
        answer(PARENT)
        vm.onChannelFocused(adultCh); settle()
        assertEquals(adultCh, vm.previewChannel.value)
        assertTrue(vm.previewArmed.value)
        switchTo(KIDS)
        assertNull(vm.previewChannel.value)
        assertEquals(false, vm.previewArmed.value)
    }

    // ---- B: playback ----

    @Test fun `playback - Live TV full screen stops`() {
        val vm = liveVm()
        answer(PARENT)
        vm.watchFullscreen(adultCh, listOf(bbc, adultCh)); settle()
        assertEquals(listOf("exo ${adultCh.streamUrl}"), started)
        val stops = stopsSeen()
        switchTo(KIDS)
        assertTrue("both engines stop", stopsSeen().first > stops.first && stopsSeen().second > stops.second)
        assertNull(vm.previewChannel.value)
        assertTrue(vm.zapChannels.value.isEmpty())
    }

    @Test fun `playback - a movie and an episode stop, and their titles go`() {
        liveVm() // the shell always has it; it owns the players
        val movies = movieVm()
        answer(PARENT)
        movies.play(adultFilm); settle()
        assertEquals(listOf("mpv ${adultFilm.streamUrl}"), started)
        assertNotNull(movies.playingMovie.value)
        val stops = stopsSeen().second
        switchTo(KIDS)
        assertTrue(stopsSeen().second > stops)
        assertNull(movies.playingMovie.value)

        switchTo(PARENT)
        val series = seriesVm()
        val ep = episode(adultShow, 1)
        started.clear()
        series.playEpisodeQueue(adultShow, listOf(ep), ep); settle()
        assertEquals(listOf("queue ${ep.streamUrl}"), started)
        val before = stopsSeen().second
        switchTo(KIDS)
        assertTrue(stopsSeen().second > before)
        assertNull(series.playingSeries.value)
    }

    @Test fun `pending - a portal movie approved for the parent does not start after away and back`() {
        sourceType = SourceType.STALKER
        for (switched in listOf(false, true)) {
            started.clear()
            activeProfile.value = PARENT
            val slow = gate()
            coEvery { portal.resolve(any(), any(), any(), any()) } coAnswers { withContext(NonCancellable) { slow.await() }; "http://late.invalid/m" }
            val vm = movieVm()
            answer(PARENT)
            vm.play(adultFilm); settle()
            assertEquals("waiting for the portal", emptyList<String>(), started)
            if (switched) { switchTo(KIDS); switchTo(PARENT) }
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("mpv http://late.invalid/m"), started)
        }
    }

    @Test fun `pending - an external launch does not open after the switch`() {
        for (switched in listOf(false, true)) {
            started.clear()
            activeProfile.value = PARENT
            val slow = gate()
            var reads = 0
            coEvery { sourceDao.getById(any()) } coAnswers {
                if (++reads == 2) withContext(NonCancellable) { slow.await() } // the read for the launch itself
                source(firstArg())
            }
            val vm = movieVm()
            answer(PARENT)
            vm.playExternal(adultFilm); settle()
            assertEquals("held at the last read", 2, reads)
            assertEquals(emptyList<String>(), started)
            if (switched) switchTo(KIDS)
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("external ${adultFilm.streamUrl}"), started)
        }
    }

    @Test fun `permission - a deleted Kids profile is never checked as the parent`() {
        val movies = movieVm()
        val live = liveVm()
        answer(PARENT)
        movies.play(adultFilm); live.watchFullscreen(adultCh, listOf(adultCh)); settle()
        assertEquals("they work for the parent", 2, started.size)
        started.clear()
        switchTo(KIDS)
        profiles -= KIDS // its row is deleted before the active profile is updated
        movies.play(adultFilm); live.watchFullscreen(adultCh, listOf(adultCh)); settle()
        assertEquals(emptyList<String>(), started)
    }

    // ---- C: Favorites ----

    @Test fun `favorites - the parent's items leave at once and Kids see only their own`() {
        val vm = favoritesVm()
        watch(vm.state)
        answer(PARENT)
        fun shown() = with(vm.state.value) { live.map { it.name } + movies.map { it.name } + series.map { it.name } }
        assertEquals(listOf("BBC", "Adult channel", "Film", "Adult film", "Cartoon", "Adult show"), shown())
        switchTo(KIDS)
        assertEquals(emptyList<String>(), shown())
        answer(KIDS)
        assertEquals(listOf("BBC", "Film", "Cartoon"), shown())
    }

    @Test fun `favorites - a failed load shows nothing old, and the next profile still loads`() {
        val vm = favoritesVm()
        watch(vm.state)
        answer(PARENT)
        assertEquals(2, vm.state.value.live.size)
        switchTo(KIDS)
        fail(KIDS)
        assertTrue(vm.state.value.live.isEmpty())
        answer(KIDS_2)
        switchTo(KIDS_2)
        assertEquals(listOf("BBC"), vm.state.value.live.map { it.name })
    }

    // ---- the other lists ----

    @Test fun `lists - Live TV rows, count, recently watched and categories leave at once`() {
        val vm = liveVm()
        watch(vm.recentlyWatched); watch(vm.railItems)
        val rows = Rows(vm.channels)
        answer(PARENT); elapse(SEARCH_DEBOUNCE)
        assertEquals(listOf("BBC", "Adult channel"), rows.items.map { it.name })
        assertEquals(listOf("BBC", "Adult channel"), vm.recentlyWatched.value.map { it.name })
        assertTrue(vm.railItems.value.any { it.title == adultLive.name })
        switchTo(KIDS)
        assertEquals("recently watched", emptyList<String>(), vm.recentlyWatched.value.map { it.name })
        assertTrue("categories", vm.railItems.value.none { it.title == adultLive.name })
        assertEquals("rows", emptyList<String>(), rows.items.map { it.name })
        answer(KIDS); elapse(SEARCH_DEBOUNCE)
        assertEquals(listOf("BBC"), rows.items.map { it.name })
        assertEquals(listOf("BBC"), vm.recentlyWatched.value.map { it.name })
    }

    @Test fun `lists - Movies and Series rows and categories leave at once`() {
        val movies = movieVm()
        val series = seriesVm()
        watch(movies.railItems); watch(series.railItems)
        val films = Rows(movies.movies)
        val shows = Rows(series.series)
        answer(PARENT); elapse(SEARCH_DEBOUNCE)
        assertEquals(listOf("Film", "Adult film"), films.items.map { it.name })
        assertEquals(listOf("Cartoon", "Adult show"), shows.items.map { it.name })
        switchTo(KIDS)
        assertTrue("categories", (movies.railItems.value + series.railItems.value).none { it.title == adultMovies.name })
        assertEquals("rows", emptyList<String>(), films.items.map { it.name } + shows.items.map { it.name })
        answer(KIDS); elapse(SEARCH_DEBOUNCE)
        assertEquals(listOf("Film"), films.items.map { it.name })
        assertEquals(listOf("Cartoon"), shows.items.map { it.name })
    }

    @Test fun `lists - nothing is listed before the profile's rules are known`() {
        activeProfile.value = KIDS
        val slow = gate()
        every { profileDao.observeById(any()) } answers {
            kotlinx.coroutines.flow.flow {
                slow.await()
                emit(tv.own.owntv.core.database.entity.ProfileEntity(id = KIDS, name = "Kids", avatarColor = 0, isKids = true))
            }
        }
        val films = Rows(movieVm().movies)
        val channels = Rows(liveVm().channels)
        answer(KIDS); elapse(SEARCH_DEBOUNCE)
        assertEquals(emptyList<String>(), films.items.map { it.name } + channels.items.map { it.name })
        slow.complete(Unit); elapse(SEARCH_DEBOUNCE)
        assertEquals(listOf("Film", "BBC"), films.items.map { it.name } + channels.items.map { it.name })
    }

    @Test fun `details - selected titles and open details close`() {
        val movies = movieVm()
        val series = seriesVm()
        answer(PARENT)
        movies.onMovieFocused(adultFilm); movies.openMovieDetails(adultFilm)
        series.onSeriesFocused(adultShow); series.openSeries(adultShow); settle()
        assertEquals(adultFilm, movies.detailedMovie.value)
        assertEquals(adultShow, series.openedSeries.value)
        switchTo(KIDS)
        assertNull("movie details", movies.detailedMovie.value)
        assertNull("series details", series.openedSeries.value)
        assertNull("focused movie", movies.selectedMovie.value)
        assertNull("focused series", series.selectedSeries.value)
    }

    // ---- every kind of switch ----

    /** What each profile may see; Kids 2 has also hidden the news channel. */
    private val may = mapOf(PARENT to listOf("Film", "Adult film", "BBC", "Adult channel"), KIDS to listOf("Film", "BBC"), KIDS_2 to listOf("Film"))

    private fun kids2HidesBbc() {
        customizations.value = mapOf((KIDS_2 to MediaType.LIVE) to SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.channel(bbc) to "BBC")))
    }

    @Test fun `switching - Parent to Kids, Kids to Parent, and one Kids profile to another`() {
        kids2HidesBbc()
        for ((from, to) in listOf(PARENT to KIDS, KIDS to PARENT, KIDS to KIDS_2, KIDS_2 to KIDS)) {
            val case = "$from to $to"
            activeProfile.value = from; settle()
            forgetAnswers()
            val live = liveVm()
            val films = Rows(movieVm().movies)
            val channels = Rows(live.channels)
            fun shown() = films.items.map { it.name } + channels.items.map { it.name }
            answer(from); elapse(SEARCH_DEBOUNCE)
            assertEquals(case, may.getValue(from), shown())
            switchTo(to)
            assertEquals("$case, loading", emptyList<String>(), shown())
            started.clear()
            listOf(bbc, adultCh).forEach { live.playPreview(it); settle() }
            assertEquals("$case, loading", emptyList<String>(), started)
            answer(to); elapse(SEARCH_DEBOUNCE)
            assertEquals(case, may.getValue(to), shown())
            listOf(bbc, adultCh).forEach { live.playPreview(it); settle() }
            assertEquals(case, listOf(bbc, adultCh).filter { it.name in may.getValue(to) }.map { "exo ${it.streamUrl}" }, started)
        }
    }

    @Test fun `switching - rapidly, with the playlists answering late and out of order`() {
        kids2HidesBbc()
        val live = liveVm()
        val films = Rows(movieVm().movies)
        val channels = Rows(live.channels)
        fun shown() = films.items.map { it.name } + channels.items.map { it.name }
        answer(PARENT); elapse(SEARCH_DEBOUNCE)
        assertEquals(may.getValue(PARENT), shown())
        // Nobody gets to run between these.
        activeProfile.value = KIDS; activeProfile.value = KIDS_2; activeProfile.value = KIDS; activeProfile.value = KIDS_2
        settle()
        assertEquals(emptyList<String>(), shown())
        answer(KIDS); answer(PARENT); elapse(SEARCH_DEBOUNCE)
        assertEquals("answers for other profiles show nothing", emptyList<String>(), shown())
        live.playPreview(bbc); live.playPreview(adultCh); settle()
        assertEquals(emptyList<String>(), started)
        answer(KIDS_2); elapse(SEARCH_DEBOUNCE)
        assertEquals(may.getValue(KIDS_2), shown())
        live.playPreview(bbc); settle()
        assertEquals("hidden by Kids 2", emptyList<String>(), started)
        switchTo(KIDS); switchTo(PARENT); elapse(SEARCH_DEBOUNCE)
        assertEquals("back with the parent", may.getValue(PARENT), shown())
        live.playPreview(adultCh); settle()
        assertEquals(listOf("exo ${adultCh.streamUrl}"), started)
    }

    @Test fun `switching - a failed load shows and starts nothing until the profile can be read`() {
        val live = liveVm()
        val films = Rows(movieVm().movies)
        answer(PARENT); elapse(SEARCH_DEBOUNCE)
        assertEquals(2, films.items.size)
        switchTo(KIDS)
        fail(KIDS); elapse(SEARCH_DEBOUNCE)
        assertEquals(0, films.items.size)
        live.playPreview(bbc); live.playPreview(adultCh); settle()
        assertEquals(emptyList<String>(), started)
        answer(KIDS); switchTo(PARENT); switchTo(KIDS); elapse(SEARCH_DEBOUNCE) // the next switch to it reads it again
        assertEquals(listOf("Film"), films.items.map { it.name })
        live.playPreview(adultCh); live.playPreview(bbc); settle()
        assertEquals(listOf("exo ${bbc.streamUrl}"), started)
    }

    @Test fun `preview - a portal link for the parent never starts after away and back`() {
        sourceType = SourceType.STALKER
        for (switched in listOf(false, true)) {
            started.clear()
            activeProfile.value = PARENT; settle()
            val slow = gate()
            coEvery { portal.resolve(any(), any(), any(), any()) } coAnswers { withContext(NonCancellable) { slow.await() }; "http://late.invalid/p" }
            val vm = liveVm()
            answer(PARENT); answer(KIDS)
            vm.playPreview(adultCh); settle()
            assertEquals("waiting for the portal", emptyList<String>(), started)
            if (switched) { switchTo(KIDS); switchTo(PARENT) }
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("exo http://late.invalid/p"), started)
        }
    }

    // ---- Search ----

    @Test fun `search - the parent's results leave at once`() {
        coEvery { channelDao.searchListDetailedFts(any(), any(), any()) } returns
            listOf(bbc, adultCh).map { tv.own.owntv.core.database.dao.ChannelSearchResult(it, null) }
        val vm = searchVm()
        watch(vm.results)
        answer(PARENT)
        vm.setQuery("bb"); elapse(SEARCH_DEBOUNCE)
        fun shown() = vm.results.value.channels.map { it.channel.name }
        assertEquals(listOf("BBC", "Adult channel"), shown())
        switchTo(KIDS)
        assertEquals(emptyList<String>(), shown())
        // Phase 10O Stage 6A: the next profile starts with an empty query, not the previous profile's.
        assertEquals("", vm.query.value)
        answer(KIDS)
        vm.setQuery("bb"); elapse(SEARCH_DEBOUNCE)
        assertEquals(listOf("BBC"), shown())
    }

    @Test fun `search - its curated lists follow the profile and its rules`() {
        val vm = searchVm()
        watch(vm.curatedResults)
        answer(PARENT)
        vm.setIntent(SearchIntent.CHANNELS); settle()
        fun shown() = vm.curatedResults.value.channels.map { it.channel.name }
        assertEquals(listOf("BBC", "Adult channel"), shown())
        switchTo(KIDS)
        assertEquals("at once", emptyList<String>(), shown())
        answer(KIDS)
        vm.setIntent(null); vm.setIntent(SearchIntent.CHANNELS); settle()
        assertEquals("Kids rules", listOf("BBC"), shown())
    }

    // ---- the Guide ----

    @Test fun `guide - the parent's channels and categories leave at once`() {
        val vm = epgVm()
        watch(vm.guideCategories)
        answer(PARENT)
        assertTrue(vm.guideCategories.value.any { it.name == adultLive.name })
        vm.load()
        settleUntil("the parent's guide") { vm.state.value.channels.size == 2 && !vm.state.value.refreshing }
        switchTo(KIDS)
        assertEquals("channels", emptyList<String>(), vm.state.value.channels.map { it.name })
        assertEquals("categories", emptyList<String>(), vm.guideCategories.value.map { it.name })
    }

    @Test fun `guide - an external catch-up approved for the parent does not open after the switch`() {
        val programme = EpgProgrammeEntity(id = 1, sourceId = 1, epgChannelId = "a", startMs = 0, stopMs = 1, title = "Late show")
        sourceType = SourceType.STALKER
        for (switched in listOf(false, true)) {
            started.clear()
            activeProfile.value = PARENT
            val slow = gate()
            var asked = false
            coEvery { portal.resolveCatchup(any(), any(), any(), any()) } coAnswers {
                asked = true
                withContext(NonCancellable) { slow.await() }
                "http://late.invalid/c"
            }
            val vm = epgVm()
            val job = startedBy(vm) { vm.playCatchupExternal(adultCh, programme) }
            settleUntil("the portal") { asked }
            assertEquals(emptyList<String>(), started)
            if (switched) switchTo(KIDS)
            slow.complete(Unit)
            settleUntil("the start to finish") { job.isCompleted }
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("external http://late.invalid/c"), started)
        }
    }

    // ---- details reached without a list ----

    @Test fun `details - a hidden series is not opened by a refused episode`() {
        val ep = episode(cartoon, 1)
        answer(PARENT)
        val vm = seriesVm()
        vm.playEpisodeQueue(cartoon, listOf(ep), ep); settle()
        assertEquals("it opens while visible", cartoon, vm.openedSeries.value)
        vm.closeSeries()
        hideCartoon()
        started.clear()
        vm.playEpisodeQueue(cartoon, listOf(ep), ep); settle()
        assertEquals("the episode is refused", emptyList<String>(), started)
        assertNull("and its series page stays closed", vm.openedSeries.value)
    }

    @Test fun `details - a launcher link does not open a hidden series`() {
        coEvery { seriesDao.episodesBySeriesOnce(any()) } returns emptyList()
        answer(PARENT)
        val resolver = LauncherLaunchResolver(sourceDao, channelDao, movieDao, seriesDao, progressDao, categoryDao, profileDao, customize)
        fun opened(): Any? {
            var result: Any? = "pending"
            background.launch { result = resolver.resolveLaunch(PARENT, LauncherDeepLink.Episode(seriesItemId = cartoon.id)) }
            settleUntil("the link") { result != "pending" }
            return result
        }
        assertNotNull("it opens while visible", opened())
        hideCartoon()
        assertNull("the link opens nothing", opened())
    }

    private fun hideCartoon() {
        customizations.value = mapOf((PARENT to MediaType.SERIES) to SectionCustomizations(hiddenItems = mapOf(CustomizeKeys.series(cartoon) to "Cartoon")))
        settle()
    }

    // ---- helpers ----

    /** How often each player was told to stop: the preview engine, then the main player. */
    private fun stopsSeen(): Pair<Int, Int> = exoStops to mpvStops
    private var exoStops = 0
    private var mpvStops = 0

    @org.junit.Before fun countStops() {
        every { engine.stop() } answers { exoStops++ }
        every { player.stop() } answers { mpvStops++ }
        verify(exactly = 0) { engine.stop() }
    }
}
