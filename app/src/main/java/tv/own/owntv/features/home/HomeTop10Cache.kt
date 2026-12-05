package tv.own.owntv.features.home

import java.util.concurrent.atomic.AtomicInteger

/**
 * PERF-008: the Home Top-10 rails, computed once and reused until something they depend on changes.
 *
 * Every return to Home recomputed both rails: `refresh()` reset the old cache's timestamp, so the cache never
 * applied — and when it did (a reload after a sync), it was keyed by profile only and could keep the pre-sync
 * lists for up to 24 h. An entry is now reused only when its [Key] is equal, which covers:
 * - the profile (an entry never serves another profile — there is only one entry, replaced on a switch);
 * - every input the ranking reads: the active playlists, the adult and hidden categories and hidden titles
 *   (Kids rules included), and the catalogue version from
 *   [tv.own.owntv.core.database.CatalogChangeSignal] — the titles, their ratings and dates, categories and
 *   the watch history. A null version (a sync writing now) is never cached;
 * - time: the ranking itself reads the clock (a title's age), so an entry also ends after [maxAgeMs].
 *
 * The version is read before the inputs and the computation, so a write that lands during the computation
 * makes the stored entry miss next time. [invalidate] (a manual refresh) also stops a computation already
 * running from storing what it read. Memory: one entry, two lists of at most ten titles.
 *
 * BUG-018 (Phase 10A): the key's inputs are the profile's whole [HomeContentRules] (hidden titles, hidden and
 * Kids-restricted categories, adult categories, Kids flag), and a computation that started before another
 * never replaces the other's entry. The cache is not the safety boundary, though: Home passes every cached
 * list through [revalidate] with the rules read for that load, so a cached title is shown only if it is
 * still allowed and still exists, whatever the cache holds.
 */
internal class HomeTop10Cache<T : Any>(
    private val maxAgeMs: Long = MAX_AGE_MS,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /** [inputs] must be a value with equals (a list of sets, say); [catalogVersion] as read before them. */
    data class Key(val profileId: Long, val inputs: Any, val catalogVersion: Long?)

    private class Entry<T>(val key: Key, val computedAt: Long, val value: T, val sequence: Long)

    private val lock = Any()
    @Volatile private var entry: Entry<T>? = null
    private var generation = 0L
    private var started = 0L
    private val computedCount = AtomicInteger()

    /** How many times [getOrCompute] had to compute (measurements and tests). */
    val computations: Int get() = computedCount.get()

    suspend fun getOrCompute(key: Key, compute: suspend () -> T): T {
        val startedAt = nowMs()
        val (generationAtStart, sequence) = synchronized(lock) { generation to ++started }
        entry?.let { cached ->
            if (key.catalogVersion != null && cached.key == key && startedAt - cached.computedAt in 0 until maxAgeMs) {
                return cached.value
            }
        }
        val value = compute()
        computedCount.incrementAndGet()
        if (key.catalogVersion != null) {
            synchronized(lock) {
                val newer = entry?.let { it.sequence > sequence } == true
                if (generation == generationAtStart && !newer) entry = Entry(key, startedAt, value, sequence)
            }
        }
        return value
    }

    /** A manual refresh: the next request computes, and a computation running now is not kept. */
    fun invalidate() {
        synchronized(lock) {
            generation++
            entry = null
        }
    }

    companion object {
        /**
         * BUG-018: [cached] as it is in the database now, in the same order: titles that are gone are dropped,
         * the rest are the current rows (a sync may have moved one into another category), and only those
         * [allowed] by the caller's current rules remain. One query of at most ten ids.
         */
        suspend fun <E, I> revalidate(
            cached: List<E>,
            idOf: (E) -> I,
            reload: suspend (List<I>) -> List<E>,
            allowed: (E) -> Boolean,
        ): List<E> {
            if (cached.isEmpty()) return cached
            val fresh = reload(cached.map(idOf)).associateBy(idOf)
            return cached.mapNotNull { fresh[idOf(it)] }.filter(allowed)
        }

        /** The ranking's freshness term moves by at most 0.006 points an hour (4 points over 30 days). */
        const val MAX_AGE_MS = 60 * 60 * 1000L
    }
}
