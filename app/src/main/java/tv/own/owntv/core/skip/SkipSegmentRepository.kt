package tv.own.owntv.core.skip

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * P2-A: skip times for the playing film or episode, asked of TheIntroDB at most once per item. Hand-ported from
 * upstream OwnTV_Core 283e783b.
 *
 * **Memory only, by design.** Nothing here reaches Room, a file or a backup, and a restart asks again: answers are
 * kept only as long as it takes to watch, so the app never builds a copy of the service's database.
 *
 * An empty answer is remembered for [MISS_TTL_MS] only (the service grows every day). A 429 stops every lookup until
 * the time the service named, so a household over its daily allowance is not sending refused calls. A network
 * failure is not remembered at all: the next play of the item asks again.
 */
class SkipSegmentRepository(
    private val lookup: suspend (key: Key, durationMs: Long?) -> TheIntroDbClient.Lookup,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** A film is (tmdbId, null, null); an episode is the show's tmdbId with its season and episode. */
    data class Key(val tmdbId: Int, val season: Int?, val episode: Int?)

    private class Entry(val answer: SkipAnswer, val atMs: Long)

    private val mutex = Mutex()
    private val cache = object : LinkedHashMap<Key, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>?): Boolean = size > MAX_ENTRIES
    }
    private var blockedUntilMs = 0L

    /** The answer for [key]; [NONE] when nothing is known or the service cannot be asked right now. */
    suspend fun answerFor(key: Key, durationMs: Long?): SkipAnswer = mutex.withLock {
        val now = clock()
        cache[key]?.let { hit ->
            if (hit.answer.segments.isNotEmpty() || now - hit.atMs < MISS_TTL_MS) return hit.answer
        }
        if (now < blockedUntilMs) return NONE
        when (val result = lookup(key, durationMs)) {
            is TheIntroDbClient.Lookup.Found -> result.answer.also { cache[key] = Entry(it, now) }
            TheIntroDbClient.Lookup.NotFound, TheIntroDbClient.Lookup.Unlisted -> NONE.also { cache[key] = Entry(it, now) }
            is TheIntroDbClient.Lookup.Limited -> NONE.also { blockedUntilMs = result.untilMs }
            TheIntroDbClient.Lookup.Failed -> NONE
        }
    }

    /** The raw parts for [key] (see [answerFor]). */
    suspend fun segmentsFor(key: Key, durationMs: Long?): List<RawSkipSegment> = answerFor(key, durationMs).segments

    companion object {
        const val MAX_ENTRIES = 300
        const val MISS_TTL_MS = 30 * 60_000L
        val NONE = SkipAnswer(emptyList())
    }
}
