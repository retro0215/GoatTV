package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.features.sports.SportsSources
import tv.own.owntv.player.LivePreviewEngine
import java.io.File
import java.util.TimeZone

/**
 * Phase 10G: BUG-023 (a default playlist of another profile no longer empties Sports), BUG-024 (refresh at once on
 * entry, when the network returns, and from Retry, without duplicate requests or ignoring Retry-After), BUG-026 (no
 * active playlist among several Xtream ones is explained, never guessed), BUG-030 (Game Details follows channel
 * changes; Watch says when the feed went), BUG-031 (the day label changes at midnight), BUG-032 (only this tune's
 * state arms or disarms the event-video start timeout). Synthetic API answers, a fake clock, no player.
 */
class SportsPhase10GTest {

    private fun src(path: String) =
        (File("src/main/java/tv/own/owntv/$path").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$path")).readText()

    // ---- BUG-023 ----

    private val a = SourceEntity(id = 1, name = "A", type = SourceType.XTREAM, url = "a")
    private val b = SourceEntity(id = 2, name = "B", type = SourceType.XTREAM, url = "b")
    private val m3u = SourceEntity(id = 3, name = "M", type = SourceType.M3U, url = "m")

    @Test fun `BUG-023 - a default playlist that is another profile's is ignored, one of this profile's narrows`() {
        assertEquals("profile B's own playlists, not nothing", listOf(b), SportsSources.scoped(listOf(b), defaultId = 1))
        assertEquals(listOf(a), SportsSources.scoped(listOf(a, b), defaultId = 1))
        assertEquals(listOf(a, b), SportsSources.scoped(listOf(a, b), defaultId = -1))
        assertEquals("event channels too", b, SportsActiveSource.pick(listOf(b, m3u), defaultId = 1))
        assertEquals(a, SportsActiveSource.pick(listOf(a, b), defaultId = 1))
    }

    // ---- BUG-026 ----

    @Test fun `BUG-026 - several Xtream playlists and none active - no guess, and Where to Watch says choose one`() = runBlocking {
        assertEquals(null, SportsActiveSource.pick(listOf(a, b), defaultId = -1))
        assertTrue(SportsActiveSource.needsChoice(listOf(a, b, m3u), defaultId = -1))
        assertFalse("one Xtream playlist resolves", SportsActiveSource.needsChoice(listOf(a, m3u), defaultId = -1))
        assertFalse("no Xtream playlist: nothing to choose", SportsActiveSource.needsChoice(listOf(m3u), defaultId = -1))

        val lookup = object : SportsChannelLookup {
            val queried = mutableListOf<Long>()
            override suspend fun activeSource(): SourceEntity? = null
            override suspend fun needsActivePlaylist() = true
            override suspend fun findByRemote(sourceId: Long, remoteId: String): ChannelEntity? { queried += sourceId; return null }
            override suspend fun channelAccess() = tv.own.owntv.core.content.LiveChannelAccess(1, false, emptySet(), emptySet(), emptySet())
            override suspend fun isActiveProfile(profileId: Long) = true
        }
        val ref = SportsChannelRef("sch_1", "52001", "ESPN.us", "US: ESPN", "USA | Sports", null, "espn", 95, "network_exact")
        val r = SportsChannelResolver(lookup).resolve(listOf(ref))
        assertTrue(r.accepted.isEmpty())
        assertEquals(RejectReason.NO_ACTIVE_PLAYLIST, r.rejected.single().reason)
        assertTrue("no other playlist is tried", lookup.queried.isEmpty())
        val ui = src("features/sports/live/SportsWatchUi.kt")
        // The choose-a-playlist wording still comes first (4.6.6 adds the retrying wording after it).
        val wording = ui.substringAfter("rows.isEmpty() -> Text(").substringBefore("modifier =")
        assertTrue(wording.indexOf("state.needsActivePlaylist -> R.string.sports_watch_choose_playlist") in 0 until wording.indexOf("R.string.sports_watch_retrying"))
        assertTrue(wording.contains("else -> R.string.sports_watch_none"))
    }

    // ---- BUG-024 ----

    private class FakeApi : SportsApi {
        val homeResults = ArrayDeque<SportsApiResult<SportsHomePayload>>()
        var calls = 0
        override suspend fun home(): SportsApiResult<SportsHomePayload> { calls++; return homeResults.removeFirst() }
        override suspend fun eventsSince(cursor: String): SportsApiResult<SportsEventsPayload> = error("not used")
        override suspend fun eventsForSport(sport: String, fromMs: Long, toMs: Long): SportsApiResult<SportsEventsPayload> =
            SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK)
    }

    private var clock = SportsApiParser.parseIsoUtcMs("2026-10-02T12:00:00Z")!!
    private fun homeOk() = SportsApiResult.Success(SportsApiParser.parseHome(SportsFixtures.home(listOf(SportsFixtures.event("evt_a")), listOf("evt_a")))!!)
    private val down = SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK)

    @Test fun `BUG-024 - after failures, entering Sports or Retry refreshes now instead of waiting up to 10 minutes`() = runBlocking {
        val api = FakeApi()
        val store = SportsLiveStore(api) { clock }
        repeat(4) { api.homeResults += down; store.refresh() }
        assertEquals(SportsLiveState.TemporarilyUnavailable, store.state.value)
        assertTrue("the back-off had grown to minutes", store.millisUntilDue() >= 5 * 60_000)
        clock += 10_000 // Wi-Fi is back seconds later
        api.homeResults += homeOk()
        assertTrue(store.refreshNowIfFailing())
        assertTrue(store.state.value is SportsLiveState.Content)
        val calls = api.calls
        assertFalse("working: no extra request", store.refreshNowIfFailing())
        assertEquals(calls, api.calls)
    }

    @Test fun `BUG-024 - the provider's Retry-After is still honoured by Retry and entry`() = runBlocking {
        val api = FakeApi()
        val store = SportsLiveStore(api) { clock }
        api.homeResults += SportsApiResult.RateLimited(120)
        store.refresh()
        clock += 30_000
        assertFalse(store.refreshNowIfFailing())
        assertEquals(1, api.calls)
        clock += 91_000
        api.homeResults += homeOk()
        assertTrue(store.refreshNowIfFailing())
    }

    @Test fun `BUG-024 wiring - entry, network return and the Retry button, one loop, no duplicate request`() {
        // 4.6.7: the loop is the app-wide SportsLoader's (one engine for the screen and the background first fill).
        val vm = src("features/sports/live/SportsEventsViewModel.kt")
        val loop = vm.substringAfter("suspend fun runWhileVisible()").substringBefore("fun retryNow()")
        assertTrue(loop.contains("loader.runForeground()"))
        val loader = src("features/sports/live/SportsLoader.kt")
        val entry = loader.substringAfter("suspend fun runForeground()").substringBefore("awaitCancellation()")
        assertTrue("on entry", entry.contains("if (store.refreshNowIfFailing()) wake.trySend(Unit)"))
        val engine = loader.substringAfter("private suspend fun runEngine()").substringBefore("suspend fun retryNow()")
        assertTrue("on the network returning", engine.contains(".collect { if (store.refreshNowIfFailing()) wake.trySend(Unit) }"))
        assertTrue("only a change back to online", engine.contains("isOnline.distinctUntilChanged().drop(1).filter { it }"))
        assertTrue("the loop re-reads the schedule instead of refreshing again", engine.contains("withTimeoutOrNull(minOf(wait, TICK_MS * 5)) { wake.receive() }"))
        assertTrue(vm.contains("viewModelScope.launch { loader.retryNow() }"))
        assertTrue(loader.substringAfter("suspend fun retryNow()").contains("if (store.refreshNowIfFailing()) wake.trySend(Unit)"))
        assertTrue("BUG-022 window kept", loop.contains("preview.onVisible()") && loop.contains("preview.onHidden()"))
        assertTrue(src("features/sports/SportsScreen.kt").contains("onRetry = eventsVm::retryNow,"))
    }

    // ---- BUG-030 ----

    @Test fun `BUG-030 - Game Details re-checks on channel and rule changes, and Watch says when the feed went`() {
        val screen = src("features/sports/SportsScreen.kt")
        assertTrue(screen.contains("emptyList(), selectedEvent.id, selectedEvent.channels, channelAccess,"))
        val watch = screen.substringAfter("fun watchEventChannel(").substringBefore("fun previewEventChannel(")
        assertTrue(watch.contains("?: run { toast.show(channelGoneMessage); return@launch }"))
        val preview = screen.substringAfter("fun previewEventChannel(").substringBefore("\n    }\n")
        assertTrue(preview.contains("?: run { toast.show(channelGoneMessage); return@launch }"))
        assertFalse("no silent return left on a re-verification", Regex("""reverify\([^)]*\) \?: return@launch""").containsMatchIn(screen))
    }

    // ---- BUG-031 ----

    @Test fun `BUG-031 - the day key changes exactly at local midnight, and the label is keyed on it`() {
        val zone = TimeZone.getTimeZone("America/New_York")
        val beforeMidnight = SportsApiParser.parseIsoUtcMs("2026-10-03T03:59:59Z")!! // 23:59:59 local
        val wait = SportsTimeLabels.millisUntilNextDay(beforeMidnight, zone)
        assertEquals(1_000L, wait)
        assertTrue(SportsTimeLabels.dayKey(beforeMidnight, zone) != SportsTimeLabels.dayKey(beforeMidnight + wait, zone))
        val start = SportsApiParser.parseIsoUtcMs("2026-10-03T23:00:00Z")!! // tomorrow evening, local
        assertEquals(1, SportsTimeLabels.dayOffset(start, beforeMidnight, zone))
        assertEquals("after midnight the same game is today", 0, SportsTimeLabels.dayOffset(start, beforeMidnight + wait, zone))
        val ui = src("features/sports/live/SportsEventUi.kt")
        // The label is keyed on the day (and, since the 14 Dec time audit, on the device zone too).
        assertTrue(ui.contains("return remember(range, listing, time, date, today, tomorrow, dayTime, single, rangeFormat, day, zone.id) {"))
    }

    // ---- BUG-032 ----

    @Test fun `BUG-032 - the previous stream's playing state no longer disarms the start timeout`() {
        val w = SportsEventVideoStart()
        assertFalse(w.onState(LivePreviewEngine.State.PLAYING, onThisChannel = false)) // the old preview
        assertFalse(w.onState(LivePreviewEngine.State.ERROR, onThisChannel = false)) // the old stream's error is not ours
        assertTrue("a hung tune falls back to Game Center", w.timedOut())

        val ok = SportsEventVideoStart()
        ok.onState(LivePreviewEngine.State.LOADING, onThisChannel = true)
        assertFalse(ok.timedOut())
        assertTrue("this tune's error falls back", ok.onState(LivePreviewEngine.State.ERROR, onThisChannel = true))

        val same = SportsEventVideoStart()
        same.onState(LivePreviewEngine.State.PLAYING, onThisChannel = true) // already on this channel
        assertFalse(same.timedOut())

        // Phase 10H review: "cannot tell" is no longer a pass; the screen identifies the tune by its content key.
        assertTrue(src("features/sports/SportsScreen.kt").contains("onThisChannel = { liveVm.previewIsOn(videoMode.channel) },"))
    }

    @Test fun `Phase 10H review - an unrelated stream never satisfies the start check, identity is the tune's content key`() {
        val w = SportsEventVideoStart()
        repeat(3) { w.onState(LivePreviewEngine.State.PLAYING, onThisChannel = false) } // another channel's preview playing
        assertTrue(w.timedOut())
        val vm = src("features/live/LiveViewModel.kt").substringAfter("fun previewIsOn(channel: ChannelEntity): Boolean {").substringBefore("\n    }\n")
        assertTrue("by the content key every preview tune records (Stalker included)", vm.contains("if (key != null) return previewEngine.currentMeta.value.contentKey == key"))
        assertTrue("unknown is no", vm.contains("val url = previewTargetUrl(channel) ?: return false"))
    }
}
