package tv.own.owntv.core.repository

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.database.entity.EpgHashProjection

/** P2-C: within one import the first programme at a channel and start wins, so the row stops flipping every sync. */
class ProgrammeHashTrackerTest {
    private fun dao(stored: Map<String, List<EpgHashProjection>> = emptyMap()) = mockk<EpgDao>().also { d ->
        coEvery { d.epgHashesForChannel(any(), any()) } answers { stored[secondArg()] ?: emptyList() }
    }

    @Test fun `fresh source - a second programme at the same start is a repeat`() = runBlocking {
        val t = ProgrammeHashTracker(dao(), 1, freshSource = true, maxEntries = 1_000)
        assertEquals(ProgrammeDecision.New, t.observe("c", 100, 1))
        assertEquals(ProgrammeDecision.Repeat, t.observe("c", 100, 2))
        assertEquals(ProgrammeDecision.New, t.observe("c", 200, 3))
    }

    @Test fun `stored rows - the first copy decides, the repeat never flips the row`() = runBlocking {
        val stored = mapOf("c" to listOf(EpgHashProjection(7, "c", 100, 1)))
        val t = ProgrammeHashTracker(dao(stored), 1, freshSource = false, maxEntries = 1_000)
        // Last sync stored "X" (hash 1). The feed lists "X" then "Live: X" at the same start.
        assertEquals(ProgrammeDecision.Unchanged, t.observe("c", 100, 1))
        assertEquals(ProgrammeDecision.Repeat, t.observe("c", 100, 2))
        t.finish()
        assertEquals(0, t.staleIds().size)
    }

    @Test fun `a repeat on the feed's second visit to a channel is still a repeat`() = runBlocking {
        val t = ProgrammeHashTracker(dao(), 1, freshSource = true, maxEntries = 1_000)
        assertEquals(ProgrammeDecision.New, t.observe("a", 100, 1))
        assertEquals(ProgrammeDecision.New, t.observe("b", 100, 1))
        assertEquals(ProgrammeDecision.Repeat, t.observe("a", 100, 9))
        assertEquals(ProgrammeDecision.New, t.observe("a", 300, 9))
    }
}
