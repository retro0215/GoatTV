package tv.own.owntv.features.home

import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity

/**
 * PERF-013: stable item keys for the Home expandable rows (Top Rated, Recently Added).
 *
 * The rows were laid out by position only, so when a row refreshed (a sync, a return to Home) Compose
 * reused each slot's state — its focus, its width animation — for whatever title now sat at that position.
 * Keyed by the title itself, a card keeps its own state when the row around it changes.
 *
 * Compose requires keys to be unique within a row; a title that somehow appears twice gets a `#n` suffix
 * rather than crashing the row.
 */
internal object HomeRowKeys {
    fun of(items: List<Any>): List<String> {
        val seen = HashMap<String, Int>(items.size * 2)
        return items.mapIndexed { index, item ->
            val base = baseKey(item, index)
            val n = seen.merge(base, 1, Int::plus)!!
            if (n == 1) base else "$base#$n"
        }
    }

    fun contentType(item: Any): String = when (item) {
        is MovieEntity -> "movie"
        is SeriesEntity -> "series"
        else -> "other"
    }

    private fun baseKey(item: Any, index: Int): String = when (item) {
        is MovieEntity -> "movie:${item.id}"
        is SeriesEntity -> "series:${item.id}"
        else -> "index:$index"
    }
}
