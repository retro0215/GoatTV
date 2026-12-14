package tv.own.owntv.features.sports.live

/**
 * Stuck-game expiry on the device (P0-c; mirrors the backend's P0-b `isExpired`, sports-service
 * `src/core/stale_status.ts` + `src/core/monitoring/freshness.ts`). Pure, unit-tested.
 *
 * A game is left out (never turned into FINAL, never kept to fill the page) when ALL of:
 *  - its status is unfinished: LIVE, DELAYED, SCHEDULED or UNKNOWN (SB-070's presentation of an unfinished stored
 *    status, and catalog listings past their start);
 *  - now > start + the sport's maximum game length ([maxGameMs]; doubled while DELAYED) + [EXPIRY_MARGIN_MS];
 *  - it has not changed for [FRESH_MS] (its `updatedAtMs`: the backend's update time, or for device-derived games the
 *    first time the device feed saw its current content, so a still-moving marathon game stays).
 * The same rule applies to backend games kept as last-known-good while the backend is unreachable, to backend games
 * whose live state came from this device, and to device-discovered games (including ones read back from a cache).
 * The next real update brings a game back on its own (a pure function of now and the game's data).
 */
internal object SportsGameExpiry {
    /** Backend EXPIRY_MARGIN_MS. */
    const val EXPIRY_MARGIN_MS = 2 * 3_600_000L

    /** Backend OVERDUE_FRESH_MS: a game still changing this recently is never expired. */
    const val FRESH_MS = 30 * 60_000L

    /** Backend MAX_GAME_HOURS (scheduled start to final, overtime / extra time / full cards included), in minutes. */
    private val MAX_GAME_MINUTES: Map<String, Long> = mapOf(
        "basketball" to 210L, // 3.5 h
        "hockey" to 240L, // 4 h
        "football" to 270L, // 4.5 h
        "baseball" to 300L, // 5 h
        "soccer" to 165L, // 2.75 h
        "mma" to 420L, // 7 h
        "boxing" to 420L, // 7 h
    )
    private const val DEFAULT_MAX_MINUTES = 240L // backend DEFAULT_MAX_HOURS = 4

    /** League id → sport for leagues the device knows without a backend league list (device layer leagues). */
    private val KNOWN_SPORTS: Map<String, String> = mapOf(
        "nba" to "basketball", "wnba" to "basketball", "ncaab" to "basketball", "ncaaw" to "basketball",
        "nfl" to "football", "ncaaf" to "football",
        "nhl" to "hockey", "mlb" to "baseball", "ufc" to "mma",
    )

    fun sportOf(leagueId: String, leagues: Collection<SportsLeague>): String? =
        leagues.firstOrNull { it.id == leagueId }?.sport?.lowercase() ?: KNOWN_SPORTS[leagueId]

    fun maxGameMs(sport: String?, delayed: Boolean): Long =
        (MAX_GAME_MINUTES[sport?.lowercase()] ?: DEFAULT_MAX_MINUTES) * 60_000L * (if (delayed) 2 else 1)

    private fun unfinished(s: SportsEventStatus): Boolean =
        s == SportsEventStatus.LIVE || s == SportsEventStatus.DELAYED || s == SportsEventStatus.SCHEDULED || s == SportsEventStatus.UNKNOWN

    /** True when [e] is a stuck game that must not be shown (see the class rule). */
    fun isExpired(e: SportsEvent, sport: String?, nowMs: Long): Boolean {
        if (!unfinished(e.status)) return false
        if (nowMs <= e.startTimeMs + maxGameMs(sport, e.status == SportsEventStatus.DELAYED) + EXPIRY_MARGIN_MS) return false
        return !(e.updatedAtMs > 0 && nowMs - e.updatedAtMs in 0..FRESH_MS)
    }

    fun isExpired(e: SportsEvent, leagues: Collection<SportsLeague>, nowMs: Long): Boolean =
        isExpired(e, sportOf(e.leagueId, leagues), nowMs)

    /** A device feed game in the same stuck shape (its own state, start and update time). */
    fun isExpired(m: NativeSportsMatch, leagueId: String?, nowMs: Long): Boolean {
        val status = when (m.state) {
            NativeMatchState.PRE -> SportsEventStatus.SCHEDULED
            NativeMatchState.IN -> SportsEventStatus.LIVE
            NativeMatchState.DELAYED -> SportsEventStatus.DELAYED
            else -> return false
        }
        if (nowMs <= m.startTimeMs + maxGameMs(leagueId?.let { KNOWN_SPORTS[it] }, status == SportsEventStatus.DELAYED) + EXPIRY_MARGIN_MS) return false
        // A game read back from a cache counts from when it was fetched, never from a later re-read.
        val updated = minOf(m.updatedAtMs, m.cachedAtMs ?: Long.MAX_VALUE)
        return !(updated > 0 && nowMs - updated in 0..FRESH_MS)
    }
}
