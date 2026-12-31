package tv.own.owntv.player

import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.After
import java.lang.reflect.Proxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain

/** 4.6.7 review: an announcement lowers what is heard and always gives the level back. */
@OptIn(ExperimentalCoroutinesApi::class)
class AnnouncementDuckTest {
    @Before fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun reset() = Dispatchers.resetMain()

    private val session by lazy { PlaybackSession(mockk(relaxed = true)) }

    /** Only the volume matters here. */
    private class Engine(start: Int) {
        val volume = MutableStateFlow(start)
        val engine = Proxy.newProxyInstance(PlaybackEngine::class.java.classLoader, arrayOf(PlaybackEngine::class.java)) { p, m, a ->
            when (m.name) {
                "getVolume" -> volume
                "adjustVolume" -> { volume.value += a[0] as Int; Unit }
                "equals" -> p === a[0]
                "hashCode" -> 1
                "toString" -> "engine"
                else -> null
            }
        } as PlaybackEngine
    }

    @Test fun `an audible preview is lowered and gets its level back`() {
        val live = Engine(80)
        session.setAssistantDuck(true, live.engine)
        assertTrue(live.volume.value in 1..79)
        assertTrue(session.homePreviewDucked.value)
        session.setAssistantDuck(false)
        org.junit.Assert.assertEquals(80, live.volume.value)
        assertFalse(session.homePreviewDucked.value)
    }

    @Test fun `a volume the customer sets meanwhile stays, a silent preview stays silent`() {
        val live = Engine(80)
        session.setAssistantDuck(true, live.engine)
        live.volume.value = 40
        session.setAssistantDuck(false)
        org.junit.Assert.assertEquals(40, live.volume.value)
        val muted = Engine(0)
        session.setAssistantDuck(true, muted.engine)
        org.junit.Assert.assertEquals(0, muted.volume.value)
        session.setAssistantDuck(false)
        org.junit.Assert.assertEquals(0, muted.volume.value)
    }

    @Test fun `Home gets its sound back also when the session dropped its own duck meanwhile`() {
        session.setAssistantDuck(true)
        PlaybackSession::class.java.getDeclaredField("assistantDucked").apply { isAccessible = true }.setBoolean(session, false) // a film ended, or focus was lost
        session.setAssistantDuck(false)
        assertFalse(session.homePreviewDucked.value)
    }
}
