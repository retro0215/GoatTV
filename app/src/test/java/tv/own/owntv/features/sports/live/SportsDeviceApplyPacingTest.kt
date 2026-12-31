package tv.own.owntv.features.sports.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** 4.6.6 perf fix 3: device answers close together give one pass; the first is applied at once. Virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class SportsDeviceApplyPacingTest {

    @Test fun firstAtOnce_closeAnswersMergedIntoOnePass_laterAnswersAtOnceAgain() = runTest {
        val revisions = MutableStateFlow(0L)
        val passes = mutableListOf<Pair<Long, Long>>() // (virtual time, revision seen)
        backgroundScope.launch {
            revisions.collectPaced(DEVICE_APPLY_MIN_SPACING_MS) { passes += testScheduler.currentTime to it }
        }
        runCurrent()
        assertEquals(listOf(0L to 0L), passes) // the current value at once (as before)

        advanceTimeBy(5_000); runCurrent()
        revisions.value = 1; runCurrent()
        assertEquals(5_000L to 1L, passes.last()) // first answer after a quiet spell: at once

        // Four answers within 600 ms: one more pass, at the end of the spacing, with the latest revision.
        for (r in 2L..5L) { advanceTimeBy(150); revisions.value = r; runCurrent() }
        assertEquals(2, passes.size)
        advanceTimeBy(DEVICE_APPLY_MIN_SPACING_MS); runCurrent()
        assertEquals(listOf(0L to 0L, 5_000L to 1L, 7_000L to 5L), passes)

        // Quiet again: the next answer is applied at once.
        advanceTimeBy(10_000); runCurrent()
        revisions.value = 6; runCurrent()
        assertEquals(testScheduler.currentTime to 6L, passes.last())
        assertEquals(4, passes.size)
    }

    @Test fun aSlowPassStillGivesOnePassForEverythingThatArrivedMeanwhile() = runTest {
        val revisions = MutableStateFlow(0L)
        val seen = mutableListOf<Long>()
        backgroundScope.launch {
            revisions.collectPaced(DEVICE_APPLY_MIN_SPACING_MS) {
                seen += it
                kotlinx.coroutines.delay(3_000) // a long pass
            }
        }
        runCurrent()
        for (r in 1L..10L) { advanceTimeBy(200); revisions.value = r; runCurrent() }
        advanceTimeBy(10_000); runCurrent()
        assertEquals(listOf(0L, 10L), seen)
    }
}
