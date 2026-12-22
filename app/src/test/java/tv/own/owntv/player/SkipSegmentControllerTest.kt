package tv.own.owntv.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.skip.RawSkipSegment
import tv.own.owntv.core.skip.SkipAnswer
import tv.own.owntv.core.skip.SkipChoices
import tv.own.owntv.core.skip.SkipKind
import tv.own.owntv.core.skip.SkipMode
import tv.own.owntv.core.skip.SkipSegmentRepository
import tv.own.owntv.core.skip.TheIntroDbClient

/** P2-A: the skip controller against a fake player: what it asks, when it skips and when it moves on. */
class SkipSegmentControllerTest {

    private class FakePlayback : SkipPlayback {
        override val position = MutableStateFlow(0L)
        override val duration = MutableStateFlow(0L)
        override val currentMeta = MutableStateFlow(MediaMeta())
        override val nav = MutableStateFlow(NavState(hasPrev = false, hasNext = false))
        override var playingLiveOrArchive = false
        override var autoNextIsCancelled = false
        val seeks = ArrayList<Long>()
        var nexts = 0
        override fun seekToMs(targetMs: Long) { seeks += targetMs; position.value = targetMs }
        override fun next() { nexts++ }
    }

    private val player = FakePlayback()
    private val titles = MutableStateFlow<SkipTitle?>(null)
    private val choices = MutableStateFlow(SkipChoices())
    private val autoPlayNext = MutableStateFlow(true)
    private val asked = ArrayList<Pair<SkipSegmentRepository.Key, Long?>>()
    private var answer: TheIntroDbClient.Lookup = TheIntroDbClient.Lookup.NotFound

    private val duration = 2_846_000L
    private fun answer(reference: Long? = 2_847_000, submissions: Int = 24) = TheIntroDbClient.Lookup.Found(
        SkipAnswer(
            listOf(
                RawSkipSegment(SkipKind.INTRO, 290_000, 311_000, submissions = submissions),
                RawSkipSegment(SkipKind.CREDITS, 2_786_000, null, submissions = submissions),
            ),
            type = "tv", season = 5, episode = 14, referenceDurationMs = reference,
        ),
    )
    private val episodeTimes = answer()
    /** What the identity check answers (P2-A: reliable episode identification); null = it throws. */
    private var certain: Boolean? = true
    private val identityAsked = ArrayList<SkipTitle>()

    private fun TestScope.controller(): Pair<SkipSegmentController, CoroutineScope> {
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job())
        val repo = SkipSegmentRepository(lookup = { key, d -> asked += key to d; answer })
        return SkipSegmentController(player, titles, repo, choices, autoPlayNext, scope, identityCertain = { t ->
            identityAsked += t
            certain ?: error("metadata unavailable")
        }) to scope
    }

    private fun startEpisode(season: Int = 5, episode: Int = 14, hasNext: Boolean = true) {
        player.currentMeta.value = MediaMeta(title = "Show", contentKey = "ep-$season-$episode", seasonNumber = season, episodeNumber = episode)
        player.nav.value = NavState(hasPrev = false, hasNext = hasNext)
        player.position.value = 0
        player.duration.value = duration
        titles.value = SkipTitle("ep-$season-$episode", tmdbId = 1396, isEpisode = true, season = season, episode = episode)
    }

    /** Plays from [fromMs] to [toMs] in one-second steps, as the player's position ticks do. */
    private fun play(fromMs: Long, toMs: Long) {
        var p = fromMs
        while (p <= toMs) { player.position.value = p; p += 1_000 }
    }

    @Test fun `an episode is looked up once with the show's id, its numbers and the playing copy's length`() = runTest {
        answer = episodeTimes
        val (c, scope) = controller()
        startEpisode()
        assertEquals(listOf(SkipSegmentRepository.Key(1396, 5, 14) to duration), asked)
        play(289_000, 292_000)
        assertEquals(SkipAction.SKIP_INTRO, c.active.value?.action)
        scope.cancel()
    }

    @Test fun `the button skips past the intro, and the button hides until the playhead leaves the part`() = runTest {
        answer = episodeTimes
        val (c, scope) = controller()
        startEpisode()
        play(289_000, 295_000)
        c.skip()
        assertEquals(listOf(311_000L), player.seeks)
        assertNull(c.active.value)
        scope.cancel()
    }

    @Test fun `automatic mode skips when the intro plays in, but not when a seek lands inside it`() = runTest {
        answer = episodeTimes
        choices.value = SkipChoices(intro = SkipMode.AUTO)
        val (c, scope) = controller()
        startEpisode()
        val notices = ArrayList<SkipKind>()
        val collector = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + Job())
        collector.launch { c.skipped.collect { notices += it } }
        play(288_000, 291_000)
        assertEquals(listOf(311_000L), player.seeks)
        assertEquals(listOf(SkipKind.INTRO), notices)

        // Seeking back into it afterwards: it already fired once for this item, so it stays.
        player.seeks.clear()
        player.position.value = 100_000
        player.position.value = 300_000
        player.position.value = 301_000
        assertTrue(player.seeks.isEmpty())
        collector.cancel()
        scope.cancel()
    }

    @Test fun `end credits with autoplay - the card window, then the next episode when played through`() = runTest {
        answer = episodeTimes
        val (c, scope) = controller()
        startEpisode()
        val up = c.upNext.value!!
        assertEquals(UpNext(2_786_000, 2_796_000, notice = false, coreAdvances = true), up)
        assertNull("the card handles the end credits, no button", run { play(2_785_000, 2_787_000); c.active.value })
        play(2_788_000, 2_797_000)
        assertEquals(1, player.nexts)
        scope.cancel()
    }

    @Test fun `Cancel on the card stops the move-on`() = runTest {
        answer = episodeTimes
        val (_, scope) = controller()
        startEpisode()
        play(2_785_000, 2_790_000)
        player.autoNextIsCancelled = true
        play(2_791_000, 2_800_000)
        assertEquals(0, player.nexts)
        scope.cancel()
    }

    @Test fun `a season's last episode - Skip credits lands just short of the end`() = runTest {
        answer = episodeTimes
        val (c, scope) = controller()
        startEpisode(hasNext = false)
        assertNull(c.upNext.value)
        play(2_785_000, 2_788_000)
        assertEquals(SkipAction.SKIP_CREDITS, c.active.value?.action)
        c.skip()
        assertEquals(listOf(duration - 1_000), player.seeks)
        scope.cancel()
    }

    @Test fun `every part off, live or catch-up, or no TMDB match - nothing is asked`() = runTest {
        answer = episodeTimes
        choices.value = SkipChoices(SkipMode.OFF, SkipMode.OFF, SkipMode.OFF, SkipMode.OFF)
        val (_, scope) = controller()
        startEpisode()
        assertTrue(asked.isEmpty())

        choices.value = SkipChoices()
        player.playingLiveOrArchive = true
        startEpisode(episode = 15)
        assertTrue(asked.isEmpty())

        player.playingLiveOrArchive = false
        player.currentMeta.value = MediaMeta(title = "Film", contentKey = "film")
        titles.value = SkipTitle("film", tmdbId = null, isEpisode = false, season = null, episode = null)
        assertTrue(asked.isEmpty())
        scope.cancel()
    }

    @Test fun `times for the episode that just ended never act on the one that just began`() = runTest {
        answer = episodeTimes
        val (c, scope) = controller()
        startEpisode()
        play(289_000, 292_000)
        assertEquals(SkipAction.SKIP_INTRO, c.active.value?.action)
        // Autoplay starts episode 15 before its screen hands over the new context.
        player.currentMeta.value = MediaMeta(title = "Show", contentKey = "ep-5-15", seasonNumber = 5, episodeNumber = 15)
        assertNull(c.active.value)
        play(293_000, 296_000)
        assertNull(c.active.value)
        assertTrue(player.seeks.isEmpty())
        scope.cancel()
    }

    @Test fun `a context for another episode is never trusted`() = runTest {
        answer = episodeTimes
        val (_, scope) = controller()
        player.currentMeta.value = MediaMeta(title = "Show", contentKey = "ep-2-3", seasonNumber = 2, episodeNumber = 3)
        player.duration.value = duration
        titles.value = SkipTitle("ep", tmdbId = 1396, isEpisode = true, season = 1, episode = 1)
        assertTrue(asked.isEmpty())
        scope.cancel()
    }

    // --- P2-A hardening: never jump into the wrong part ---

    @Test fun `another cut of the episode - no button, no automatic skip, no early move-on`() = runTest {
        answer = answer(reference = 3_100_000)
        choices.value = SkipChoices(intro = SkipMode.AUTO, credits = SkipMode.AUTO)
        val (c, scope) = controller()
        startEpisode()
        play(289_000, 295_000)
        assertNull(c.active.value)
        assertNull(c.upNext.value)
        play(2_785_000, 2_800_000)
        assertTrue(player.seeks.isEmpty())
        assertEquals(0, player.nexts)
        scope.cancel()
    }

    @Test fun `a poorly supported intro in Automatic mode offers the button and never seeks by itself`() = runTest {
        answer = answer(submissions = 1)
        choices.value = SkipChoices(intro = SkipMode.AUTO, credits = SkipMode.AUTO)
        val (c, scope) = controller()
        startEpisode()
        play(288_000, 295_000)
        assertTrue(player.seeks.isEmpty())
        assertEquals(SkipAction.SKIP_INTRO, c.active.value?.action)
        // Untrusted end credits never move the episode on: the old end-of-file timing stays, with a button.
        assertNull(c.upNext.value)
        play(2_785_000, 2_800_000)
        assertEquals(0, player.nexts)
        assertEquals(SkipAction.SKIP_CREDITS, c.active.value?.action)
        c.skip()
        assertEquals(listOf(duration - 1_000), player.seeks)
        scope.cancel()
    }

    @Test fun `an answer without a reference length - button only`() = runTest {
        answer = answer(reference = null)
        choices.value = SkipChoices(intro = SkipMode.AUTO)
        val (c, scope) = controller()
        startEpisode()
        play(288_000, 295_000)
        assertTrue(player.seeks.isEmpty())
        assertEquals(SkipAction.SKIP_INTRO, c.active.value?.action)
        scope.cancel()
    }

    @Test fun `season 0 or episode 0 is never looked up`() = runTest {
        answer = episodeTimes
        val (_, scope) = controller()
        startEpisode(season = 0, episode = 3)
        startEpisode(season = 2, episode = 0)
        assertTrue(asked.isEmpty())
        scope.cancel()
    }

    // ---- P2-A: automatic skipping needs a reliably identified title and episode ----

    private fun TestScope.uncertainEpisodeStaysManual(answerCertain: Boolean?) {
        answer = episodeTimes
        certain = answerCertain
        choices.value = SkipChoices(intro = SkipMode.AUTO, credits = SkipMode.AUTO)
        val (c, scope) = controller()
        startEpisode()
        assertEquals(1, identityAsked.size)
        play(288_000, 292_000)
        assertTrue("no automatic seek when the episode mapping is uncertain", player.seeks.isEmpty())
        assertEquals("the button is still offered", SkipAction.SKIP_INTRO, c.active.value?.action)
        c.skip()
        assertEquals(listOf(311_000L), player.seeks)
        // Untrusted credits never move the episode on by themselves.
        player.seeks.clear()
        play(2_785_000, 2_800_000)
        assertTrue(player.seeks.isEmpty())
        assertEquals(0, player.nexts)
        scope.cancel()
    }

    @Test fun `an uncertain episode mapping gets the button only`() = runTest { uncertainEpisodeStaysManual(false) }

    @Test fun `an identity check that fails counts as uncertain`() = runTest { uncertainEpisodeStaysManual(null) }

    @Test fun `the identity check gets the title's metadata key and numbers`() = runTest {
        answer = episodeTimes
        val (_, scope) = controller()
        player.currentMeta.value = MediaMeta(title = "Show", contentKey = "ep-5-14", seasonNumber = 5, episodeNumber = 14)
        player.nav.value = NavState(hasPrev = false, hasNext = true)
        player.duration.value = duration
        titles.value = SkipTitle("ep-5-14", tmdbId = 1396, isEpisode = true, season = 5, episode = 14, metadataKey = "tv:3:abc")
        assertEquals(listOf(SkipTitle("ep-5-14", 1396, true, 5, 14, "tv:3:abc")), identityAsked)
        scope.cancel()
    }

    @Test fun `no times means no identity check`() = runTest {
        answer = TheIntroDbClient.Lookup.NotFound
        val (_, scope) = controller()
        startEpisode()
        assertTrue(identityAsked.isEmpty())
        scope.cancel()
    }
}
