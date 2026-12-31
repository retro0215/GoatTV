package tv.own.owntv.features.sports.live

import org.json.JSONArray
import org.json.JSONObject

/**
 * Scheduling settings for the device ESPN layer. The local [DEFAULT] applies until a backend answer carries a valid
 * `deviceFeed.config` (version 1) with a live grant, and again as soon as the grant ends or is withdrawn.
 *
 * Remote values can only keep or REDUCE device traffic: the shared budget never exceeds [MAX_PER_MINUTE] requests a
 * minute ([MAX_BURST] saved), every polling interval is at least its local default (a remote value can lengthen it,
 * never shorten it), and leagues or days can be left out but never added. Validation is strict: a field of the wrong
 * type or out of range keeps its local default; a missing or unknown version, or a non-object, keeps every default.
 * Nothing here can grant, extend or bypass the authorization itself ([SportsDeviceFeedRemote]).
 *
 * Soccer look-ahead (SOC-LOOKAHEAD-001, 4.6.6): [lookAheadDays] and [lookAheadMatchDays] may also be raised up to
 * their bounds ([MAX_LOOKAHEAD_DAYS], [MAX_LOOKAHEAD_MATCH_DAYS]); those requests stay in the lowest priority class and
 * inside the same [MAX_PER_MINUTE] budget, so the device's request ceiling is unchanged. Either set to 0 restores the
 * 4.6.5 behaviour (no soccer day beyond tomorrow is asked).
 *
 * 4.6.3 devices ignore `deviceFeed.config` (their parser reads only enabled / issuedAt / expiresAt), so a backend
 * that sends it stays compatible with them.
 */
data class SportsFeedConfig(
    val perMinute: Int = MAX_PER_MINUTE,
    val burst: Int = MAX_BURST,
    val liveInViewMs: Long = EspnPollingPolicy.LIVE_IN_VIEW_MS,
    val liveMs: Long = EspnPollingPolicy.LIVE_MS,
    val soonInViewMs: Long = EspnPollingPolicy.SOON_IN_VIEW_MS,
    val soonMs: Long = EspnPollingPolicy.SOON_MS,
    val laterInViewMs: Long = EspnPollingPolicy.LATER_IN_VIEW_MS,
    val laterMs: Long = EspnPollingPolicy.LATER_MS,
    /** A league-day with only finished games (or nothing upcoming): new-game discovery and final-score corrections. */
    val quietMs: Long = EspnPollingPolicy.QUIET_MS,
    val noDataInViewMs: Long = EspnPollingPolicy.NO_DATA_IN_VIEW_MS,
    val noDataMs: Long = EspnPollingPolicy.NO_DATA_MS,
    /** A league with no backend games in the loaded window (off season). */
    val inactiveMs: Long = EspnSportsStatusFeed.INACTIVE_INTERVAL_MS,
    /** Tie-break order between leagues of the same priority class (supported GoatTV league ids only). */
    val leaguePriority: List<String> = emptyList(),
    /** Leagues this device must not ask ESPN about at all (scoreboards and Game Center summaries). */
    val disabledLeagues: Set<String> = emptySet(),
    /** Initial loading: every active league's today before any yesterday / tomorrow. */
    val todayFirst: Boolean = true,
    val includeYesterday: Boolean = true,
    val includeTomorrow: Boolean = true,
    /** Off-season leagues are still asked (hourly by default) for new-game discovery. */
    val includeInactive: Boolean = true,
    /**
     * Persistent score cache ([SportsScoreCache]). On by default since 4.6.5 (owner 14 Dec 2026: ESPN data authorized,
     * persistent cache approved for all four brands); the grant can still switch it off (`"cacheEnabled": false`). It
     * also needs its build gate (SPORTS_FEED_PERSIST) and only ever applies under a valid grant.
     */
    val cacheEnabled: Boolean = true,
    /** A cached live score older than this is not shown (it waits for a fresh answer). Remote can only shorten it. */
    val cacheLiveMaxAgeMs: Long = CACHE_LIVE_MAX_AGE_MS,
    /** Retention of cached league-days (finals until their correction check). Remote can only shorten it. */
    val cacheMaxAgeMs: Long = CACHE_MAX_AGE_MS,
    /**
     * Soccer look-ahead horizon in ESPN days after today (SOC-LOOKAHEAD-001): match days within it (from the
     * competition's ESPN calendar) are asked for upcoming fixtures. 0 = off (4.6.5 behaviour).
     */
    val lookAheadDays: Int = DEFAULT_LOOKAHEAD_DAYS,
    /** Per soccer competition, at most this many upcoming match days inside [lookAheadDays] are asked. 0 = off. */
    val lookAheadMatchDays: Int = DEFAULT_LOOKAHEAD_MATCH_DAYS,
    /** Re-poll of a look-ahead day while its competition is not in view (fixtures change rarely). */
    val lookAheadMs: Long = LOOKAHEAD_MS,
    /** Re-poll of a look-ahead day while its competition is in view (preview pane / Game Center / detail panel). */
    val lookAheadInViewMs: Long = LOOKAHEAD_IN_VIEW_MS,
) {
    /** Whether upcoming soccer match days beyond tomorrow are asked at all. */
    val lookAheadOn: Boolean get() = lookAheadDays > 0 && lookAheadMatchDays > 0

    /** Interval for one league-day, from its latest answer ([EspnPollingPolicy]). */
    fun intervalMs(matches: List<NativeSportsMatch>?, inView: Boolean, now: Long): Long =
        EspnPollingPolicy.intervalMs(matches, inView, now, this)

    /** Whether the device may ask ESPN about [league] under these settings. */
    fun allows(league: String): Boolean = league !in disabledLeagues

    companion object {
        const val VERSION = 1
        const val MAX_PER_MINUTE = 6
        const val MAX_BURST = 3
        /** Upper bound for every interval a remote value may set. */
        const val MAX_INTERVAL_MS = 6 * 3_600_000L
        const val CACHE_LIVE_MAX_AGE_MS = 30 * 60_000L
        const val CACHE_MAX_AGE_MS = 36 * 3_600_000L
        /** The soccer row's own window is 13 days ahead ([SportsSlateLogic.EXTENDED_WINDOWS]): no use asking further. */
        const val MAX_LOOKAHEAD_DAYS = 13
        const val DEFAULT_LOOKAHEAD_DAYS = 13
        const val MAX_LOOKAHEAD_MATCH_DAYS = 5
        const val DEFAULT_LOOKAHEAD_MATCH_DAYS = 3
        const val LOOKAHEAD_MS = 60 * 60_000L
        const val LOOKAHEAD_IN_VIEW_MS = 15 * 60_000L
        val DEFAULT = SportsFeedConfig()

        /**
         * `deviceFeed.config`, or [DEFAULT] when absent or unusable. Never throws.
         * Example: `{"version":1,"perMinute":4,"liveMs":180000,"leaguePriority":["nfl","nba"],"disabledLeagues":["wnba"]}`.
         * Soccer look-ahead: `{"version":1,"lookAheadDays":7,"lookAheadMatchDays":2,"lookAheadMs":7200000}`; `"lookAheadDays":0` = off.
         */
        fun parse(o: JSONObject?): SportsFeedConfig {
            if (o == null || o.opt("version") != VERSION) return DEFAULT
            val d = DEFAULT
            return SportsFeedConfig(
                perMinute = o.int("perMinute", 1..MAX_PER_MINUTE) ?: d.perMinute,
                burst = o.int("burst", 1..MAX_BURST) ?: d.burst,
                liveInViewMs = o.interval("liveInViewMs", d.liveInViewMs),
                liveMs = o.interval("liveMs", d.liveMs),
                soonInViewMs = o.interval("soonInViewMs", d.soonInViewMs),
                soonMs = o.interval("soonMs", d.soonMs),
                laterInViewMs = o.interval("laterInViewMs", d.laterInViewMs),
                laterMs = o.interval("laterMs", d.laterMs),
                quietMs = o.interval("quietMs", d.quietMs),
                noDataInViewMs = o.interval("noDataInViewMs", d.noDataInViewMs),
                noDataMs = o.interval("noDataMs", d.noDataMs),
                inactiveMs = o.long("inactiveMs", d.inactiveMs..24 * 3_600_000L) ?: d.inactiveMs,
                leaguePriority = leagues(o.opt("leaguePriority"))?.toList() ?: d.leaguePriority,
                disabledLeagues = leagues(o.opt("disabledLeagues")) ?: d.disabledLeagues,
                todayFirst = o.bool("todayFirst") ?: d.todayFirst,
                includeYesterday = o.bool("includeYesterday") ?: d.includeYesterday,
                includeTomorrow = o.bool("includeTomorrow") ?: d.includeTomorrow,
                includeInactive = o.bool("includeInactive") ?: d.includeInactive,
                cacheEnabled = o.bool("cacheEnabled") ?: d.cacheEnabled,
                cacheLiveMaxAgeMs = o.long("cacheLiveMaxAgeMs", 0L..d.cacheLiveMaxAgeMs) ?: d.cacheLiveMaxAgeMs,
                cacheMaxAgeMs = o.long("cacheMaxAgeMs", 3_600_000L..d.cacheMaxAgeMs) ?: d.cacheMaxAgeMs,
                lookAheadDays = o.int("lookAheadDays", 0..MAX_LOOKAHEAD_DAYS) ?: d.lookAheadDays,
                lookAheadMatchDays = o.int("lookAheadMatchDays", 0..MAX_LOOKAHEAD_MATCH_DAYS) ?: d.lookAheadMatchDays,
                lookAheadMs = o.interval("lookAheadMs", d.lookAheadMs),
                lookAheadInViewMs = o.interval("lookAheadInViewMs", d.lookAheadInViewMs),
            )
        }

        private fun JSONObject.bool(key: String): Boolean? = opt(key) as? Boolean

        /** Whole numbers only (JSON integers); a double, string or boolean is invalid. */
        private fun JSONObject.long(key: String, range: LongRange): Long? = when (val v = opt(key)) {
            is Int -> v.toLong()
            is Long -> v
            else -> null
        }?.takeIf { it in range }

        private fun JSONObject.int(key: String, range: IntRange): Int? =
            long(key, range.first.toLong()..range.last.toLong())?.toInt()

        /** A polling interval: never below its local default (remote can only slow polling down), at most 6 h. */
        private fun JSONObject.interval(key: String, default: Long): Long = long(key, default..MAX_INTERVAL_MS) ?: default

        /** Supported league ids, in order, without duplicates; anything else in the list invalidates it. */
        private fun leagues(v: Any?): LinkedHashSet<String>? {
            val arr = v as? JSONArray ?: return null
            if (arr.length() > NativeLeagueMap.supportedLeagueIds.size * 2) return null
            val out = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val id = arr.opt(i) as? String ?: return null
                if (id !in NativeLeagueMap.supportedLeagueIds) return null
                out += id
            }
            return out
        }
    }
}
