package tv.own.owntv.features.sports.live

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transformLatest
import kotlin.coroutines.CoroutineContext

/** The localized row titles the Sports screen hands to [SportsEventsViewModel] for [SportsSlateLogic.sections]. */
data class SportsSectionTitles(val popular: String, val sports: Map<String, String>)

/** Event rows computed off the main thread from exactly this [slate], [query] and [titles]. */
data class SportsReadySections(
    val slate: SportsSlate,
    val query: String,
    val titles: SportsSectionTitles,
    val sections: List<SportsEventSection>,
)

/**
 * 4.6.6 perf: the Sports event rows ([SportsSlateLogic.sections]: filter, sort and group every event) were computed inside
 * composition on the main thread, again after every device update. They are computed here on [work] instead, and
 * recomputed when the next game could expire ([SportsSlateLogic.nextExpiryCheckDelayMs]), also while the slate is
 * frozen (offline), exactly as the screen did.
 */
internal object SportsSectionsPipeline {

    /** The rows the screen shows for these inputs (the same call the screen made). */
    fun build(slate: SportsSlate, query: String, titles: SportsSectionTitles, nowMs: Long): List<SportsEventSection> =
        SportsSlateLogic.sections(
            slate, query, titles.popular, titles.sports,
            nowMs = nowMs,
            // P0-c: enabled leagues without games keep a row with an empty state (not while searching).
            includeEmptyLeagues = query.isBlank(),
        )

    /** Ready rows for the latest inputs; null while there is no slate or the screen has not given its titles yet. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun sections(
        state: Flow<SportsLiveState>,
        query: Flow<String>,
        titles: Flow<SportsSectionTitles?>,
        work: CoroutineContext,
        clock: () -> Long,
    ): Flow<SportsReadySections?> =
        combine(state, query, titles) { s, q, t -> Triple((s as? SportsLiveState.Content)?.slate, q, t) }
            // Only the stale flag changed (same slate object): nothing to recompute.
            .distinctUntilChanged { a, b -> a.first === b.first && a.second == b.second && a.third == b.third }
            .transformLatest { (slate, q, t) ->
                if (slate == null || t == null) {
                    emit(null)
                    return@transformLatest
                }
                while (true) {
                    emit(SportsReadySections(slate, q, t, build(slate, q, t, clock())))
                    delay(SportsSlateLogic.nextExpiryCheckDelayMs(slate, clock()))
                }
            }
            .flowOn(work)
}
