package tv.own.owntv.features.askai

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AskAiAccessTest {
    private class Service(var allowed: () -> Set<String>) : AskAiEngine {
        var asked = 0
        var forgotten = 0
        override suspend fun capabilities(): Set<String> { asked++; return allowed() }
        override fun forgetSubscription() { forgotten++ }
        override suspend fun interpret(question: String, kidsProfile: Boolean): AskAiIntent = error("not used")
        override suspend fun rank(intent: AskAiIntent, candidates: AskAiCandidates, kidsProfile: Boolean): AskAiRanking = error("not used")
    }

    private val source = MutableStateFlow<Any?>("line-1")
    private fun TestScope.access(service: Service?, always: Boolean = false) =
        AskAiAccess(always, { service }, source, now = { currentTime })

    @Test
    fun customersSeeNothingUntilTheServiceAllowsThem_andNothingIsAskedDuringStart() = runTest {
        val s = Service { emptySet() }
        val a = access(s)
        backgroundScope.launch { a.watch() }
        advanceTimeBy(AskAiAccess.START_DELAY_MS - 1); runCurrent()
        assertEquals(0, s.asked)
        advanceTimeBy(2); runCurrent()
        assertEquals(1, s.asked)
        assertFalse(a.open.value)
        advanceTimeBy(AskAiAccess.CLOSED_RECHECK_MS - 10); runCurrent()
        assertEquals("a refused app asks once an hour", 1, s.asked)
        s.allowed = { setOf("discover") }
        advanceTimeBy(20); runCurrent()
        assertTrue(a.open.value)
    }

    @Test
    fun revokedOrFailingChecksCloseIt() = runTest {
        val s = Service { setOf("discover") }
        val a = access(s)
        backgroundScope.launch { a.watch() }
        advanceTimeBy(AskAiAccess.START_DELAY_MS + 1); runCurrent()
        assertTrue(a.open.value)
        s.allowed = { error("broken") }
        advanceTimeBy(AskAiAccess.OPEN_RECHECK_MS + 1); runCurrent()
        assertFalse(a.open.value)
    }

    @Test
    fun aShortBreakReopensIt_butALastingRefusalGoesBackToOnceAnHour() = runTest {
        val s = Service { setOf("discover") }
        val a = access(s)
        backgroundScope.launch { a.watch() }
        advanceTimeBy(AskAiAccess.START_DELAY_MS + 1); runCurrent()
        s.allowed = { error("offline") }
        advanceTimeBy(AskAiAccess.OPEN_RECHECK_MS); runCurrent()
        assertFalse(a.open.value)
        s.allowed = { setOf("discover") }
        advanceTimeBy(AskAiAccess.QUICK_RECHECK_MS); runCurrent()
        assertTrue(a.open.value)
        s.allowed = { emptySet() }
        advanceTimeBy(AskAiAccess.OPEN_RECHECK_MS); runCurrent()
        val before = s.asked
        advanceTimeBy(AskAiAccess.CLOSED_RECHECK_MS - 1_000); runCurrent()
        assertEquals(before + AskAiAccess.QUICK_RECHECKS, s.asked)
        assertFalse(a.open.value)
    }

    @Test
    fun anotherPlaylistOrProfileClosesItAtOnce_andIsCheckedAnew() = runTest {
        val s = Service { setOf("discover") }
        val a = access(s)
        backgroundScope.launch { a.watch() }
        advanceTimeBy(AskAiAccess.START_DELAY_MS + 1); runCurrent()
        s.allowed = { emptySet() }
        source.value = "line-2"; runCurrent()
        assertFalse(a.open.value)
        assertEquals(1, s.forgotten)
        advanceTimeBy(AskAiAccess.START_DELAY_MS + 1); runCurrent()
        assertEquals(2, s.asked)
        assertFalse(a.open.value)
    }

    @Test
    fun comingBackToTheAppDoesNotAskAgainEarly() = runTest {
        val s = Service { emptySet() }
        val a = access(s)
        repeat(5) {
            val job = launch { a.watch() }
            advanceTimeBy(AskAiAccess.START_DELAY_MS + 1); runCurrent()
            job.cancel(); runCurrent()
        }
        assertEquals(1, s.asked)
        assertEquals(0, s.forgotten)
    }

    @Test
    fun withoutAServiceAddressItStaysClosed_andTheTestBuildIsAlwaysOpen() = runTest {
        val closed = access(null)
        closed.watch() // returns: nothing to ask
        assertFalse(closed.open.value)
        val s = Service { emptySet() }
        val test = access(s, always = true)
        test.watch()
        assertTrue(test.open.value)
        assertEquals(0, s.asked)
    }

    @Test
    fun anUnansweredFirstCheckIsAskedAgainSoon_aRefusalIsNot() = runTest {
        var silent = true
        val s = object : AskAiEngine {
            var asked = 0
            override val unanswered get() = silent
            override suspend fun capabilities(): Set<String> { asked++; return if (silent) emptySet() else setOf("discover") }
            override suspend fun interpret(question: String, kidsProfile: Boolean): AskAiIntent = error("not used")
            override suspend fun rank(intent: AskAiIntent, candidates: AskAiCandidates, kidsProfile: Boolean): AskAiRanking = error("not used")
        }
        val a = AskAiAccess(false, { s }, source, now = { currentTime })
        backgroundScope.launch { a.watch() }
        advanceTimeBy(AskAiAccess.START_DELAY_MS + 1); runCurrent()
        assertFalse(a.open.value)
        silent = false // Wi-Fi came up
        advanceTimeBy(AskAiAccess.QUICK_RECHECK_MS); runCurrent()
        assertTrue(a.open.value)

        silent = true // an outage that lasts: a few quick tries, then once an hour
        val b = AskAiAccess(false, { s }, source, now = { currentTime })
        backgroundScope.launch { b.watch() }
        val before = s.asked
        a.open.value // (its own checks go on too)
        advanceTimeBy(AskAiAccess.START_DELAY_MS + 3 * AskAiAccess.QUICK_RECHECK_MS + 10); runCurrent()
        assertFalse(b.open.value)
        assertTrue(s.asked > before)
    }

    @Test
    fun aLongOutageIsNotAskedQuicklyForEver() = runTest {
        val s = Service { error("offline") }
        val a = access(s)
        backgroundScope.launch { a.watch() }
        advanceTimeBy(AskAiAccess.START_DELAY_MS + AskAiAccess.QUICK_RECHECKS * AskAiAccess.QUICK_RECHECK_MS + 1); runCurrent()
        assertEquals(1 + AskAiAccess.QUICK_RECHECKS, s.asked)
        advanceTimeBy(AskAiAccess.CLOSED_RECHECK_MS - 1_000); runCurrent()
        assertEquals(1 + AskAiAccess.QUICK_RECHECKS, s.asked)
        advanceTimeBy(2_000); runCurrent()
        assertEquals("then once an hour", 2 + AskAiAccess.QUICK_RECHECKS, s.asked)
    }

    @Test
    fun aRefusalAfterAnOutageGivesTheNextOutageItsQuickChecksBack() = runTest {
        val s = Service { error("offline") }
        val a = access(s)
        backgroundScope.launch { a.watch() }
        advanceTimeBy(AskAiAccess.START_DELAY_MS + AskAiAccess.QUICK_RECHECKS * AskAiAccess.QUICK_RECHECK_MS + 1); runCurrent()
        s.allowed = { emptySet() }
        advanceTimeBy(AskAiAccess.CLOSED_RECHECK_MS); runCurrent()
        s.allowed = { error("offline") }
        advanceTimeBy(AskAiAccess.CLOSED_RECHECK_MS); runCurrent()
        s.allowed = { setOf("discover") }
        advanceTimeBy(AskAiAccess.QUICK_RECHECK_MS + 1); runCurrent()
        assertTrue(a.open.value)
    }
}
