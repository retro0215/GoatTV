package tv.own.owntv.player

import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Phase 10N: the real main player's episode queue when the active profile changes. The items are portal (Stalker)
 * episodes: the player asks for each link before it loads anything, so the test sees which episode it wants without
 * the native player.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayerProfileChangeTest {
    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val asked = CopyOnWriteArrayList<String>()
    private val never = CompletableDeferred<String>()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    /** The lookups wait on a real background thread and end on Main, so Main is given back only once they have ended. */
    @After fun tearDown() {
        never.cancel()
        val job = (OwnTVPlayer::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(player) as CoroutineScope)
            .coroutineContext.job
        job.cancel()
        val end = System.nanoTime() + 10_000_000_000
        while (!job.isCompleted) { scope.runCurrent(); check(System.nanoTime() < end) { "the player's jobs never ended" }; Thread.yield() }
        Dispatchers.resetMain()
    }

    private lateinit var player: OwnTVPlayer

    @Suppress("UNCHECKED_CAST")
    private fun currentMeta() = OwnTVPlayer::class.java.getDeclaredField("_currentMeta").apply { isAccessible = true }
        .get(player) as kotlinx.coroutines.flow.MutableStateFlow<MediaMeta>

    private fun item(name: String) = PlaylistItem(url = name, meta = MediaMeta(title = name), resolveUrl = { asked += name; never.await() })

    private fun newPlayer() = OwnTVPlayer(
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
    ).also { scope.runCurrent() }

    private fun settleUntil(size: Int) {
        val end = System.nanoTime() + 10_000_000_000
        while (asked.size < size) { scope.runCurrent(); check(System.nanoTime() < end) { "timed out: $asked" }; Thread.yield() }
    }

    @Test fun `Next and Previous cannot bring back the previous profile's queue`() {
        player = newPlayer()
        player.playEpisodes(listOf(item("one"), item("two"), item("three")), startIndex = 1)
        settleUntil(1)
        player.next()
        settleUntil(2)
        assertEquals("Next works while it plays", listOf("two", "three"), asked)
        assertTrue(player.nav.value.hasPrev)

        currentMeta().value = MediaMeta(title = "three") // as once its link had answered
        player.endForProfileChange()
        player.previous()
        player.next()
        player.retry()
        player.onAppForegrounded()
        scope.runCurrent()
        assertFalse(player.nav.value.hasPrev)
        assertEquals("no title left for the media session", MediaMeta(), player.currentMeta.value)
        player.playEpisodes(listOf(item("kids")), startIndex = 0)
        settleUntil(3)
        assertEquals("only the new profile's own episode", listOf("two", "three", "kids"), asked)
    }
}
