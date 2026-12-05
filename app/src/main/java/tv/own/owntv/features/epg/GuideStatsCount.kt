package tv.own.owntv.features.epg

/**
 * Phase 10O (B2): the Guide status line's "channels with guide data". The Guide already holds the set of guide keys
 * (`SELECT DISTINCT epgChannelId … WHERE sourceId IN (…)`) while the stored guide is unchanged, and its size is
 * exactly `COUNT(DISTINCT epgChannelId)` under the same filter. Counting again scanned the whole programme index a
 * second time after the window preload. The query still runs when no current set is held (e.g. during an import).
 */
internal object GuideStatsCount {
    suspend fun guideChannels(stored: Int, heldKeys: Int?, count: suspend () -> Int): Int = when {
        stored <= 0 -> 0
        heldKeys != null -> heldKeys
        else -> count()
    }
}
