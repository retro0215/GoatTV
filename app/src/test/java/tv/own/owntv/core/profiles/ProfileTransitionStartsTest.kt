package tv.own.owntv.core.profiles

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.DownloadEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.features.downloads.DownloadsViewModel

/**
 * Phase 10N: every other way playback begins, and the player's own category browser, when the active profile changes.
 * Each start is held at its last wait, run once without the change (where it must play) and once with it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileTransitionStartsTest : ProfileTransitionFixture() {

    private val programme = EpgProgrammeEntity(id = 1, sourceId = 1, epgChannelId = "a", startMs = 0, stopMs = 1, title = "Late show")
    private val archived = adultCh.copy(catchup = true, catchupDays = 3)

    /** Runs [start] until everything it began in [vm] is done. */
    private fun untilIdle(vm: ViewModel, start: () -> Unit) {
        val job = vm.viewModelScope.coroutineContext.job
        val before = job.children.toSet()
        start()
        settleUntil("the start to finish") { (job.children.toSet() - before).all { it.isCompleted } }
    }

    @Test fun `pending - an in-app catch-up does not start after the switch`() = catchUp(external = false)

    @Test fun `pending - an external catch-up from Live TV does not open after the switch`() = catchUp(external = true)

    private fun catchUp(external: Boolean) {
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
            val vm = liveVm()
            answer(PARENT)
            val job = startedBy(vm) { if (external) vm.playCatchupExternal(archived, programme) else vm.playCatchupProgramme(archived, programme) }
            settleUntil("the portal") { asked }
            assertEquals(emptyList<String>(), started)
            if (switched) switchTo(KIDS)
            slow.complete(Unit)
            settleUntil("the start to finish") { job.isCompleted }
            val expected = if (external) "external http://late.invalid/c" else "mpv http://late.invalid/c"
            assertEquals("switched=$switched", if (switched) emptyList() else listOf(expected), started)
        }
    }

    @Test fun `rewind - opening a channel's archive uses the profile's own rules, also while they load`() {
        sourceType = SourceType.STALKER
        coEvery { portal.resolveCatchup(any(), any(), any(), any()) } returns "http://late.invalid/r"
        val vm = liveVm()
        answer(PARENT)
        vm.playCatchupAt(archived, 600)
        settleUntil("the parent's rewind") { elapse(350); started.isNotEmpty() }
        assertEquals(listOf("mpv http://late.invalid/r"), started)
        started.clear()
        vm.stopPreview(); vm.goToLiveForTest()
        switchTo(KIDS)
        vm.playCatchupAt(archived, 600); elapse(350)
        assertNull("nothing is opened for Kids while their rules load", vm.timeshiftOffsetSec.value)
        assertNull(vm.previewChannel.value)
    }

    /** Ends the first rewind's state without re-tuning anything. */
    private fun tv.own.owntv.features.live.LiveViewModel.goToLiveForTest() { goToLive(); settle(); started.clear() }

    @Test fun `pending - a rewind waiting for its link does not start after away and back`() {
        sourceType = SourceType.STALKER
        for (switched in listOf(false, true)) {
            started.clear()
            activeProfile.value = PARENT
            val slow = gate()
            var asked = false
            coEvery { portal.resolveCatchup(any(), any(), any(), any()) } coAnswers {
                asked = true
                withContext(NonCancellable) { slow.await() }
                "http://late.invalid/r"
            }
            val vm = liveVm()
            answer(PARENT); answer(KIDS)
            vm.playCatchupAt(archived, 600)
            settleUntil("the portal") { elapse(350); asked }
            if (switched) { switchTo(KIDS); switchTo(PARENT) }
            val job = vm.viewModelScope.coroutineContext.job
            val waiting = LiveJobs.timeshift(vm)
            slow.complete(Unit)
            if (switched) settleUntil("the rewind to end") { waiting.isCompleted } else settleUntil("the rewind") { started.isNotEmpty() }
            assertTrue(job.isActive)
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("mpv http://late.invalid/r"), started)
        }
    }

    private object LiveJobs {
        fun timeshift(vm: tv.own.owntv.features.live.LiveViewModel) =
            vm.javaClass.getDeclaredField("timeshiftJob").apply { isAccessible = true }.get(vm) as kotlinx.coroutines.Job
    }

    @Test fun `pending - an episode queue does not start after the switch`() {
        val ep = episode(adultShow, 1)
        for (switched in listOf(false, true)) {
            started.clear()
            activeProfile.value = PARENT
            val slow = gate()
            var held = false
            coEvery { sourceDao.getById(any()) } coAnswers {
                held = true // the last read before the queue is handed over
                withContext(NonCancellable) { slow.await() }
                source(firstArg())
            }
            val vm = seriesVm()
            answer(PARENT)
            vm.playEpisodeQueue(adultShow, listOf(ep), ep); settle()
            assertTrue(held)
            assertEquals(emptyList<String>(), started)
            if (switched) switchTo(KIDS)
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("queue ${ep.streamUrl}"), started)
        }
    }

    @Test fun `pending - an external episode does not open after the switch`() {
        val ep = episode(adultShow, 1)
        for (switched in listOf(false, true)) {
            started.clear()
            activeProfile.value = PARENT
            val slow = gate()
            var reads = 0
            coEvery { sourceDao.getById(any()) } coAnswers {
                if (++reads == 2) withContext(NonCancellable) { slow.await() } // the read for the launch itself
                source(firstArg())
            }
            val vm = seriesVm()
            answer(PARENT)
            vm.playEpisodeExternal(ep); settle()
            assertEquals("held at the last read", 2, reads)
            assertEquals(emptyList<String>(), started)
            if (switched) switchTo(KIDS)
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("external ${ep.streamUrl}"), started)
        }
    }

    @Test fun `pending - a download does not start after the switch, and the list is the profile's own`() {
        fun download(profile: Long, id: Long, title: String) = mockk<DownloadEntity>(relaxed = true) {
            every { profileId } returns profile
            every { this@mockk.id } returns id
            every { itemId } returns id
            every { mediaType } returns MediaType.MOVIE
            every { filePath } returns "/downloads/$id"
            every { this@mockk.title } returns title
        }
        val parentDownload = download(PARENT, adultFilm.id, "Adult film")
        val kidsReady = gate()
        val downloadDao = mockk<tv.own.owntv.core.database.dao.DownloadDao>(relaxed = true)
        every { downloadDao.observeForProfile(PARENT) } returns kotlinx.coroutines.flow.flowOf(listOf(parentDownload))
        every { downloadDao.observeForProfile(KIDS) } returns kotlinx.coroutines.flow.flow { kidsReady.await(); emit(emptyList()) }
        every { settings.externalPlayerFor(any()) } returns kotlinx.coroutines.flow.flowOf(false)
        for (switched in listOf(false, true)) {
            started.clear()
            activeProfile.value = PARENT
            val slow = gate()
            var held = false
            val vm = downloadsVm(downloadDao)
            watch(vm.downloads)
            assertEquals(listOf("Adult film"), vm.downloads.value.map { it.title })
            coEvery { categoryDao.getById(any()) } coAnswers { held = true; withContext(NonCancellable) { slow.await() }; adultMovies }
            coEvery { movieDao.getById(any()) } coAnswers { held = true; withContext(NonCancellable) { slow.await() }; adultFilm }
            vm.play(parentDownload); settle()
            assertTrue(held)
            assertEquals(emptyList<String>(), started)
            if (switched) {
                switchTo(KIDS)
                assertEquals(emptyList<String>(), vm.downloads.value.map { it.title })
            }
            slow.complete(Unit); settle()
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("mpv /downloads/2"), started)
        }
    }

    private fun downloadsVm(dao: tv.own.owntv.core.database.dao.DownloadDao) = DownloadsViewModel(
        downloadDao = dao, movieDao = movieDao, seriesDao = seriesDao, categoryDao = categoryDao, profileDao = profileDao, sourceDao = sourceDao,
        customize = customize, settings = settings, downloadManager = mockk(relaxed = true), player = player,
        externalPlayerLauncher = external, subtitleController = mockk(relaxed = true), metadata = mockk(relaxed = true), transitions = transitions,
    ).kept()

    @Test fun `player browser - Kids see neither adult category names nor their channels`() {
        coEvery { channelDao.snapshotByCategoryManual(any(), any(), any(), any()) } answers {
            listOf(bbc, adultCh).filter { it.categoryId == firstArg<Long>() }
        }
        val vm = liveVm()
        watch(vm.browserCategories)
        answer(PARENT); answer(KIDS)
        assertEquals(listOf(news.name, adultLive.name), vm.browserCategories.value.map { it.second })
        vm.loadChannelsForCategory(adultLive.id); settle()
        assertEquals(listOf(adultCh.name), vm.zapChannels.value.map { it.name })
        switchTo(KIDS)
        assertEquals("names", listOf(news.name), vm.browserCategories.value.map { it.second })
        vm.loadChannelsForCategory(news.id); settle()
        assertEquals("permitted channels", listOf(bbc.name), vm.zapChannels.value.map { it.name })
        vm.loadChannelsForCategory(adultLive.id); settle()
        assertTrue("adult channels", vm.zapChannels.value.none { it.id == adultCh.id })
    }

    @Test fun `pending - an engine switch pressed by the parent does not start the channel Kids then focus`() {
        for (switched in listOf(false, true)) {
            started.clear()
            activeProfile.value = PARENT; settle()
            val slow = gate()
            var held = false
            coEvery { enginePins.pin(any(), any()) } coAnswers { held = true; withContext(NonCancellable) { slow.await() } }
            val vm = liveVm()
            answer(PARENT); answer(KIDS)
            vm.watchFullscreen(bbc, listOf(bbc)); settle()
            assertEquals(listOf("exo ${bbc.streamUrl}"), started)
            started.clear()
            vm.toggleForceMpv(); settle()
            assertTrue("saving the choice", held)
            if (switched) { switchTo(KIDS); vm.onChannelFocused(bbc) } // focused in the list, not played
            slow.complete(Unit); settle()
            elapse(tv.own.owntv.player.OwnTVPlayer.SURFACE_HANDOFF_MS)
            assertEquals("switched=$switched", if (switched) emptyList() else listOf("mpv ${bbc.streamUrl}"), started)
        }
    }

    @Test fun `history - a channel the parent tuned is never recorded for Kids`() {
        val recorded = mutableListOf<Pair<Long, Long>>()
        coEvery { liveHistory.record(any()) } answers {
            firstArg<tv.own.owntv.core.database.entity.WatchHistoryEntity>().let { recorded += it.profileId to it.itemId }
        }
        for (switched in listOf(false, true)) {
            recorded.clear()
            activeProfile.value = PARENT
            val vm = liveVm()
            answer(PARENT); answer(KIDS)
            vm.watchFullscreen(adultCh, listOf(bbc, adultCh)); elapse(1_000)
            assertEquals("not yet: it counts after a few seconds", 0, recorded.size)
            if (switched) switchTo(KIDS)
            elapse(10_000)
            assertEquals("switched=$switched", if (switched) emptyList() else listOf(PARENT to adultCh.id), recorded)
        }
    }

    @Test fun `startup - the remembered channel is shown only to a profile that may see it`() {
        every { settings.rememberLastLive } returns kotlinx.coroutines.flow.flowOf(true)
        for ((profile, channel) in listOf(PARENT to adultCh, KIDS to bbc, KIDS to adultCh, PARENT to foreignCh)) {
            activeProfile.value = profile
            io.mockk.coEvery { settings.lastLiveChannel(any(), any()) } returns channel.id
            val vm = liveVm()
            answer(profile)
            val allowed = (profile == PARENT && channel == adultCh) || channel == bbc
            assertEquals("profile $profile, ${channel.name}", channel.takeIf { allowed }, vm.previewChannel.value)
        }
    }

    @Test fun `progress - the outgoing profile's position is saved for that profile only`() {
        liveVm()
        val movies = movieVm()
        val saved = mutableListOf<Pair<Long, Long>>()
        coEvery { progressDao.save(any()) } answers {
            firstArg<tv.own.owntv.core.database.entity.PlaybackProgressEntity>().let { saved += it.profileId to it.positionMs }
        }
        answer(PARENT)
        movies.play(adultFilm); settle()
        every { player.currentMediaContentKey } returns tv.own.owntv.core.player.enginePinKey(adultFilm.sourceId, "MOVIE", adultFilm.remoteId)
        every { player.currentMediaUrl } returns adultFilm.streamUrl
        every { player.isLiveContent } returns false
        every { player.persistableVodProgress() } returns (123_000L to 600_000L)
        movies.saveProgressNow(); settle()
        assertEquals("saving works", listOf(PARENT to 123_000L), saved)
        every { player.persistableVodProgress() } returns (130_000L to 600_000L)
        switchTo(KIDS)
        assertEquals(listOf(PARENT to 123_000L, PARENT to 130_000L), saved)
        elapse(20_000)
        assertEquals("nothing more, and never for Kids", 2, saved.size)
    }
}
