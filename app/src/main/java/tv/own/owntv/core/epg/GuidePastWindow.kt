package tv.own.owntv.core.epg

/**
 * P2-C: how far into the past a guide import keeps a channel's programmes.
 *
 * The import used to keep 7 days back for every channel, then the next prune removed the past again: on a provider
 * feed that lists past days, most rows written were the past of channels nobody can rewind. Upstream OwnTV_Core
 * 5a1ff5fc ("the past is accepted only where retention keeps it") keeps 6 hours, and the archive window for catch-up
 * channels. Here:
 * - a channel with catch-up keeps its archive depth, at most [MAX_PAST_MS] (the 7 days the guide always kept);
 * - a guide id the user matched by hand, or an import that cannot tell which ids it needs, keeps [MAX_PAST_MS];
 * - every other channel keeps [PLAIN_PAST_MS]. The filter is on the END time, so a long programme still running now
 *   is always kept.
 */
internal class GuidePastWindow(
    now: Long,
    archiveDaysByEpgId: Map<String, Int>,
    keepFull: Set<String>,
    private val unfiltered: Boolean,
) {
    private val plainFrom = now - PLAIN_PAST_MS
    private val fullFrom = now - MAX_PAST_MS
    private val fromById: Map<String, Long> = HashMap<String, Long>(archiveDaysByEpgId.size + keepFull.size).apply {
        for ((id, days) in archiveDaysByEpgId) {
            // Catch-up with no stated depth (0): the whole window, as the guide's catch-up view assumes.
            put(id, now - if (days <= 0) MAX_PAST_MS else minOf(days * DAY_MS, MAX_PAST_MS))
        }
        for (id in keepFull) put(id, fullFrom)
    }

    /** The earliest END time kept for [epgId] (lowercased, trimmed). */
    fun from(epgId: String): Long = if (unfiltered) fullFrom else fromById[epgId] ?: plainFrom

    companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val MAX_PAST_MS = 7 * DAY_MS
        const val PLAIN_PAST_MS = 6L * 60 * 60 * 1000
    }
}
