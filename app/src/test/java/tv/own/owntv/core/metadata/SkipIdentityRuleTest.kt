package tv.own.owntv.core.metadata

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.MetadataMatchEntity

/** P2-A: automatic skips need a reliably identified title and episode; anything uncertain is button-only. */
class SkipIdentityRuleTest {
    private fun match(tmdbId: Int?, confidence: Double) = MetadataMatchEntity("tv:1:x", "tv", tmdbId, confidence, 0L)
    private val listed = setOf(Triple(1396, 5, 14))
    private fun rule(m: MetadataMatchEntity?, id: Long = 1396, s: Int? = 5, e: Int? = 14) = runBlocking {
        MetadataRepository.skipIdentityRule(m, id, s, e) { t, ss, ee -> Triple(t, ss, ee) in listed }
    }

    @Test fun `an exact match listing this episode is certain`() = assertTrue(rule(match(1396, 1.0)))

    @Test fun `a fuzzy title match is not`() {
        assertFalse(rule(match(1396, 0.9)))
        assertFalse(rule(match(1396, 0.6)))
    }

    @Test fun `no match, a negative match or another id is not`() {
        assertFalse(rule(null))
        assertFalse(rule(match(null, 0.0)))
        assertFalse(rule(match(1396, 1.0), id = 1399))
    }

    @Test fun `an episode TMDB does not list for the show is not (absolute numbering, other ordering)`() {
        assertFalse(rule(match(1396, 1.0), s = 1, e = 57))
        assertFalse(rule(match(1396, 1.0), s = 5, e = 17))
    }

    @Test fun `specials and unknown numbers are not`() {
        assertFalse(rule(match(1396, 1.0), s = 0, e = 1))
        assertFalse(rule(match(1396, 1.0), s = 5, e = 0))
        assertFalse(rule(match(1396, 1.0), s = 5, e = null))
        assertFalse(rule(match(1396, 1.0), s = null, e = 14))
    }

    @Test fun `a film needs only the certain title match`() {
        assertTrue(rule(match(550, 1.0), id = 550, s = null, e = null))
        assertFalse(rule(match(550, 0.8), id = 550, s = null, e = null))
    }
}
