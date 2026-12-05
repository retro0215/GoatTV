package tv.own.owntv.features.home

import tv.own.owntv.core.catalog.versions.VersionMatcher

/**
 * BUG-038: one card per title in Home's Top 10 and Recently Added rails. Two versions of a film or series (1080p and
 * 4K, say) are separate catalogue rows, and the rails only removed repeated row ids, so both versions could sit side
 * by side.
 *
 * The rule is Continue Watching's ([ContinueWatchingFold]): rows are folded only when they are certainly the same
 * title, the same groupable signature and the same explicit year ([VersionMatcher.certainGroupKey]); remakes, generic
 * titles and yearless rows are never merged. The rails are already in their order (the ranking, or newest first), so
 * the version kept is the first one: the best ranked, or the most recently added. Folding happens AFTER each row's
 * hidden, Kids and adult checks, so a refused version never hides an allowed one, and the rail is still filled up to
 * its limit from further rows.
 */
object HomeRailVersions {

    /** [items] with every later version of a title already listed removed, order kept. */
    fun <T> firstOfEachTitle(items: List<T>, signatureOf: (T) -> String, yearOf: (T) -> Int?): List<T> {
        val seen = Seen(signatureOf, yearOf)
        return items.filterNot { seen.repeats(it) }
    }

    /** Remembers the titles taken so far, for rails filled page by page. */
    class Seen<T>(private val signatureOf: (T) -> String, private val yearOf: (T) -> Int?) {
        private val keys = HashSet<String>()

        /** True when [item] is another version of a title already taken; otherwise takes it and returns false. */
        fun repeats(item: T): Boolean {
            val key = VersionMatcher.certainGroupKey(signatureOf(item), yearOf(item)) ?: return false
            return !keys.add(key)
        }
    }
}
