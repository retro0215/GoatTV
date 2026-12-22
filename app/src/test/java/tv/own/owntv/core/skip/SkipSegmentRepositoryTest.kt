package tv.own.owntv.core.skip

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.skip.TheIntroDbClient.Lookup

/** P2-A: the memory-only cache in front of TheIntroDB (ported from upstream OwnTV_Core 283e783b). */
class SkipSegmentRepositoryTest {

    private val key = SkipSegmentRepository.Key(1399, 1, 1)
    private val intro = listOf(RawSkipSegment(SkipKind.INTRO, 0, 60_000))
    private var now = 1_000_000L
    private var calls = 0
    private val durations = ArrayList<Long?>()

    private fun repository(vararg answers: Lookup) = SkipSegmentRepository(
        lookup = { _, durationMs ->
            durations += durationMs
            answers[minOf(calls, answers.size - 1)].also { calls++ }
        },
        clock = { now },
    )

    @Test fun `a found item is asked once for the session, with the playing copy's length`() = runTest {
        val repo = repository(Lookup.Found(SkipAnswer(intro)))
        assertEquals(intro, repo.segmentsFor(key, 3_000_000))
        now += 10 * 60 * 60_000L
        assertEquals(intro, repo.segmentsFor(key, 3_000_000))
        assertEquals(1, calls)
        assertEquals(listOf<Long?>(3_000_000), durations)
    }

    @Test fun `a miss is remembered for thirty minutes only`() = runTest {
        val repo = repository(Lookup.NotFound, Lookup.Found(SkipAnswer(intro)))
        assertTrue(repo.segmentsFor(key, null).isEmpty())
        now += SkipSegmentRepository.MISS_TTL_MS - 1
        assertTrue(repo.segmentsFor(key, null).isEmpty())
        assertEquals(1, calls)
        now += 2
        assertEquals(intro, repo.segmentsFor(key, null))
        assertEquals(2, calls)
    }

    @Test fun `an unlisted title is a miss too`() = runTest {
        val repo = repository(Lookup.Unlisted)
        assertTrue(repo.segmentsFor(key, null).isEmpty())
        assertTrue(repo.segmentsFor(key, null).isEmpty())
        assertEquals(1, calls)
    }

    @Test fun `over the limit nothing is asked until the service's reset`() = runTest {
        val repo = repository(Lookup.Limited(untilMs = now + 60_000), Lookup.Found(SkipAnswer(intro)))
        assertTrue(repo.segmentsFor(key, null).isEmpty())
        assertTrue(repo.segmentsFor(SkipSegmentRepository.Key(550, null, null), null).isEmpty())
        assertEquals(1, calls)
        now += 60_000
        assertEquals(intro, repo.segmentsFor(key, null))
        assertEquals(2, calls)
    }

    @Test fun `a failed lookup is asked again next time`() = runTest {
        val repo = repository(Lookup.Failed, Lookup.Found(SkipAnswer(intro)))
        assertTrue(repo.segmentsFor(key, null).isEmpty())
        assertEquals(intro, repo.segmentsFor(key, null))
        assertEquals(2, calls)
    }

    @Test fun `the cache is bounded - the least recently used title is asked again`() = runTest {
        val repo = repository(Lookup.Found(SkipAnswer(intro)))
        for (id in 1..SkipSegmentRepository.MAX_ENTRIES + 1) repo.segmentsFor(SkipSegmentRepository.Key(id, null, null), null)
        assertEquals(SkipSegmentRepository.MAX_ENTRIES + 1, calls)
        repo.segmentsFor(SkipSegmentRepository.Key(SkipSegmentRepository.MAX_ENTRIES + 1, null, null), null)
        assertEquals(SkipSegmentRepository.MAX_ENTRIES + 1, calls)
        repo.segmentsFor(SkipSegmentRepository.Key(1, null, null), null)
        assertEquals(SkipSegmentRepository.MAX_ENTRIES + 2, calls)
    }
}
