package tv.own.owntv.core.profiles

import io.mockk.coEvery
import io.mockk.coVerify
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
import tv.own.owntv.core.catalog.versions.ContentVersion
import tv.own.owntv.core.catalog.versions.VersionLabel
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.catalog.versions.VersionCandidateRow
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.features.versions.VersionOption
import tv.own.owntv.features.versions.VersionsUi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Phase 10N: the last moment. A cancelled job still runs on from its last wait to the end, so each case here is held at
 * the very last read before the result, where only the check made right before it can stop it (and, for the Guide, on
 * a real background thread). Every case also runs without a change, where the result must appear.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileTransitionLastMomentTest : ProfileTransitionFixture() {

    @Test fun `a preview asked for in the instant the profile changes is checked for the new one`() {
        val vm = liveVm()
        answer(PARENT); answer(KIDS)
        // Asks as soon as the id changes: after the player was stopped, before the parent's rules are gone.
        val rulesThen = mutableListOf<Boolean>()
        background.launch {
            activeProfile.collect {
                rulesThen += vm.previewReady.value
                vm.playPreview(adultCh)
            }
        }
        settle()
        assertEquals("the parent's own", listOf("exo ${adultCh.streamUrl}"), started)
        started.clear()
        switchTo(KIDS)
        assertEquals("rules were still there both times", listOf(true, true), rulesThen)
        assertEquals(emptyList<String>(), started)
    }

    @Test fun `a movie requested by the parent does not cancel the film Kids are starting`() {
        sourceType = SourceType.STALKER
        val late = gate()
        val link = gate()
        var first = true
        coEvery { movieDao.getById(adultFilm.id) } coAnswers {
            if (first) { first = false; withContext(NonCancellable) { late.await() } }
            adultFilm
        }
        coEvery { portal.resolve(any(), any(), any(), any()) } coAnswers { link.await(); secondArg() }
        val vm = movieVm()
        answer(PARENT); answer(KIDS)
        vm.playById(adultFilm.id); settle()
        switchTo(KIDS)
        vm.play(film); settle()
        late.complete(Unit); settle()
        link.complete(Unit); settle()
        assertEquals(listOf("mpv ${film.streamUrl}"), started)
    }

    /** Holds the last of the profile reads that [begin] makes; how many there are is counted in a free run first. */
    private fun heldAtLastProfileRead(expected: String, begin: () -> Unit) {
        answer(PARENT); answer(KIDS)
        var reads = 0
        coEvery { profileDao.getById(PARENT) } answers { reads++; ProfileEntity(id = PARENT, name = "P", avatarColor = 0) }
        begin(); settle()
        assertEquals("a free run", listOf(expected), started)
        val last = reads
        for (switched in listOf(false, true)) {
            switchTo(KIDS); switchTo(PARENT)
            started.clear()
            val slow = gate()
            reads = 0
            var held = false
            coEvery { profileDao.getById(PARENT) } coAnswers {
                if (++reads == last) { held = true; withContext(NonCancellable) { slow.await() } }
                ProfileEntity(id = PARENT, name = "P", avatarColor = 0)
            }
            begin(); settle()
            assertTrue("held", held && started.isEmpty())
            if (switched) { switchTo(KIDS); switchTo(PARENT) }
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf(expected), started)
        }
    }

    @Test fun `a movie, held at the last profile check before it plays`() {
        val vm = movieVm()
        heldAtLastProfileRead("mpv ${film.streamUrl}") { vm.play(film) }
    }

    @Test fun `a movie that opens outside the app, held at the last profile check before it opens`() {
        every { settings.externalPlayerMovies } returns flowOf(true)
        val vm = movieVm()
        heldAtLastProfileRead("external ${film.streamUrl}") { vm.play(film) }
    }

    @Test fun `a movie version, held at the read before it is saved, and while it is being saved`() {
        val option = mockk<VersionOption>(relaxed = true) { every { itemId } returns film.id }
        val ui = mockk<VersionsUi>(relaxed = true) { every { options } returns listOf(option) }
        val done = mutableListOf<String>()
        val vm = movieVm()
        coEvery { settings.setVersionChoice(any(), any(), any()) } answers { done += "saved" }
        late(listOf("saved", "plays"), emptyList(), { pause ->
            done.clear()
            coEvery { profileDao.getById(PARENT) } coAnswers { pause(); ProfileEntity(id = PARENT, name = "P", avatarColor = 0) }
        }, { vm.chooseVersion(ui, option) { _, _ -> done += "plays" } }, { done.toList() })
        coEvery { profileDao.getById(PARENT) } returns ProfileEntity(id = PARENT, name = "P", avatarColor = 0)
        late(listOf("plays"), emptyList(), { pause ->
            done.clear()
            coEvery { settings.setVersionChoice(any(), any(), any()) } coAnswers { pause() }
        }, { vm.chooseVersion(ui, option) { _, _ -> done += "plays" } }, { done.toList() })
    }

    @Test fun `an episode's version, held at the last read before it opens`() {
        val ep = episode(cartoon, 1)
        coEvery { seriesDao.getEpisodeById(any()) } returns ep
        coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } returns null
        val vm = seriesVm()
        val done = mutableListOf<String>()
        for (current in listOf(false, true)) {
            val option = mockk<VersionOption>(relaxed = true) {
                every { itemId } returns ep.id; every { unavailable } returns null; every { isCurrent } returns current
            }
            val ui = mockk<VersionsUi>(relaxed = true) { every { options } returns listOf(option) }
            late(listOf("plays"), emptyList(), { pause ->
                done.clear()
                if (current) {
                    var reads = 0 // the profile itself, then its Kids rule: the last read when nothing has to be loaded
                    coEvery { profileDao.getById(PARENT) } coAnswers {
                        if (++reads == 2) pause()
                        ProfileEntity(id = PARENT, name = "P", avatarColor = 0)
                    }
                } else {
                    coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } coAnswers { pause(); null }
                }
            }, { vm.chooseEpisodeVersion(ui, option) { _, _, _ -> done += "plays" } }, { done.toList() })
            coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } returns null
        }
    }

    @Test fun `another version of the open show, held at the last read before it opens`() { // E44
        val target = cartoon.copy(id = 9, name = "Cartoon 4K")
        coEvery { seriesDao.getSeriesById(target.id) } returns target
        coEvery { seriesDao.episodesBySeriesOnce(any()) } returns listOf(episode(target, 1))
        coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } returns null
        coEvery { progressDao.lastWatchedEpisodeId(any(), any()) } returns null
        val option = mockk<VersionOption>(relaxed = true) { every { itemId } returns target.id; every { isCurrent } returns false }
        val vm = seriesVm()
        late<SeriesEntity?>(target, null, { pause ->
            coEvery { progressDao.lastWatchedEpisodeId(any(), any()) } returns null
            vm.openSeries(cartoon); settle()
            coEvery { progressDao.lastWatchedEpisodeId(any(), target.id) } coAnswers { pause(); null }
        }, { vm.switchSeriesVersion(mockk(relaxed = true), option, null) }, { vm.openedSeries.value.takeIf { it?.id != cartoon.id } })
        assertNull("after the change no page is open", vm.openedSeries.value)
    }

    @Test fun `an episode's alternate versions, held at the last read before they are listed`() { // E45
        val other = cartoon.copy(id = 9, name = "Cartoon 4K")
        val ep = episode(cartoon, 1)
        fun version(show: SeriesEntity) = ContentVersion(
            row = VersionCandidateRow(
                id = show.id, sourceId = 1, categoryId = 20, categoryName = "Cartoons", categoryRemoteId = null, name = show.name,
                remoteId = show.remoteId, titleSignature = "cartoon", parsedYear = null, providerLanguage = null, qualityRank = 1,
                advertisedCapabilities = null,
            ),
            label = VersionLabel(qualityRank = 1, advertisedPicture = null, language = null),
            isAnchor = show.id == cartoon.id,
        )
        coEvery { versions.seriesVersions(any()) } returns listOf(version(cartoon), version(other))
        coEvery { seriesDao.getSeriesById(other.id) } returns other
        coEvery { seriesDao.episodesBySeriesOnce(any()) } answers { listOf(ep.copy(seriesId = firstArg())) }
        coEvery { seriesRepository.loadEpisodesWithInfo(any(), any()) } returns null
        coEvery { progressDao.lastWatchedEpisodeId(any(), any()) } returns null
        coEvery { progressDao.get(any(), any(), any()) } returns null
        val vm = seriesVm()
        late<Boolean?>(true, null, { pause ->
            coEvery { settings.versionChoice(any(), any(), any()) } returns null
            vm.openSeries(cartoon); settle()
            assertEquals("both versions are known", true, vm.seriesVersions.value?.ready)
            coEvery { settings.versionChoice(any(), any(), any()) } coAnswers { pause(); null }
        }, { vm.loadEpisodeVersions(ep) }, { vm.episodeVersions.value?.ready?.takeIf { it } })
    }

    // ---- the Guide ----

    private val bbcWithGuide = bbc.copy(epgChannelId = "g")

    /** A Guide load held at [hold]'s read, after its channels are already on screen. */
    private fun guideLoad(hold: (suspend () -> Unit) -> Unit, check: (tv.own.owntv.features.epg.EpgViewModel, Boolean) -> Unit) {
        for (switched in listOf(false, true)) {
            val vm = epgVm()
            coEvery { epgDao.countForSources(any()) } returns 5
            coEvery { epgDao.programmesInWindowPage(any(), any(), any(), any(), any()) } returns listOf(
                EpgProgrammeEntity(id = 1, sourceId = 1, epgChannelId = "g", startMs = 0, stopMs = Long.MAX_VALUE, title = "Now"),
            )
            answer(PARENT); answer(KIDS)
            val slow = gate()
            var held = false
            hold { held = true; withContext(NonCancellable) { slow.await() } }
            val before = allJobs()
            vm.load()
            settleUntil("the held read") { held && vm.state.value.channels.size == 2 }
            val begun = allJobs() - before
            if (switched) { switchTo(KIDS); switchTo(PARENT) }
            slow.complete(Unit)
            if (switched) settleUntil("everything begun to end") { begun.all { it.isCompleted } }
            else settleUntil("the load to end") { !vm.state.value.refreshing && vm.hasGuideInWindow(bbcWithGuide) == true }
            check(vm, switched)
        }
    }

    // Phase 10O (B2/B3): the status line no longer counts the guide keys again (their held set is the count), so the
    // count that comes last before the finished list is the stored programme count, now awaited there.
    @Test fun `the Guide's finished list, held at the last count before it is shown`() { // E11
        guideLoad({ pause -> coEvery { epgDao.countForSources(any()) } coAnswers { pause(); 5 } }) { vm, switched ->
            assertEquals("switched=$switched", if (switched) 0 else 2, vm.state.value.channels.size)
        }
        coVerify(exactly = 0) { epgDao.countGuideChannels(any()) }
    }

    @Test fun `the Guide's programmes, held while they are read`() { // E10
        guideLoad({ pause ->
            coEvery { epgDao.programmesInWindowPage(any(), any(), any(), any(), any()) } coAnswers {
                pause()
                listOf(EpgProgrammeEntity(id = 1, sourceId = 1, epgChannelId = "g", startMs = 0, stopMs = Long.MAX_VALUE, title = "Now"))
            }
        }) { vm, switched ->
            assertEquals("switched=$switched", if (switched) null else listOf("Now"), vm.cachedProgrammes(bbcWithGuide)?.map { it.title })
            assertEquals("switched=$switched", if (switched) 0 else 2, vm.state.value.channels.size)
        }
    }

    /** "Moved" items as usual, except that looking one up waits, on whatever thread asks, while [armed]. */
    private class SlowLookups(private val map: Map<String, String> = mapOf("other" to "x")) : Map<String, String> by map {
        @Volatile var armed = false
        val asked = CountDownLatch(1)
        val go = CountDownLatch(1)
        override fun get(key: String): String? {
            if (armed) { asked.countDown(); check(go.await(10, TimeUnit.SECONDS)) }
            return map[key]
        }
    }

    @Test fun `the Guide's category filter, held in the middle of filtering`() { // E07
        for (switched in listOf(false, true)) {
            val lookups = SlowLookups()
            customizations.value = mapOf((PARENT to MediaType.LIVE) to SectionCustomizations(movedFromOrigin = lookups))
            settle()
            val vm = epgVm()
            watch(vm.guideCategories)
            answer(PARENT); answer(KIDS)
            vm.load()
            settleUntil("the guide") { vm.state.value.channels.size == 2 && !vm.state.value.refreshing && !vm.state.value.loading }
            val before = allJobs()
            lookups.armed = true
            vm.setCategoryFilter(CustomizeKeys.category(news)); settle()
            assertTrue("filtering", lookups.asked.await(10, TimeUnit.SECONDS))
            val begun = allJobs() - before
            if (switched) { switchTo(KIDS); switchTo(PARENT) }
            lookups.armed = false
            lookups.go.countDown()
            if (switched) settleUntil("everything begun to end") { begun.all { it.isCompleted } }
            else settleUntil("the filtered guide") { vm.state.value.channels == listOf(bbc) }
            assertEquals("switched=$switched", if (switched) emptyList() else listOf(bbc), vm.state.value.channels)
        }
    }
}
