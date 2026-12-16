package tv.own.owntv.features.sports.live

import android.util.Log
import tv.own.owntv.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * GoatTV Test only: one line per Sports event (tag `SportsTrace`) each time the shown slate changes, for real-event
 * verification on the device (owner, 14 Dec 2026). Each line: league, ESPN event id when the device feed holds the game,
 * backend event id, away / home team ids, start (UTC ISO and as shown locally), status, score, period / clock, source
 * (backend / catalog / device) and the reconciliation decision (paired-with ESPN game / shown); plus one line per feed
 * game left out as a duplicate (dropped-as-duplicate-of the event that shows it). No URLs, no channel or stream data,
 * no credentials.
 *
 * Customer builds never log it: it needs [BuildConfig.ISOLATED_TEST_BUILD] (true only in the tutorialTest build type) AND
 * the log tag switched on over adb (`adb shell setprop log.tag.SportsTrace DEBUG`; off again with `INFO`).
 */
internal object SportsTrace {
    const val TAG = "SportsTrace"

    /** Build gate first: in a customer build nothing else is even evaluated. */
    fun enabled(build: Boolean = BuildConfig.ISOLATED_TEST_BUILD): Boolean =
        build && runCatching { Log.isLoggable(TAG, Log.DEBUG) }.getOrDefault(false)

    /** Event id → the ESPN event id the overlay / discovery last tied it to. */
    private val espnIds = ConcurrentHashMap<String, String>()
    /** Backend events the last overlay pass paired with a feed game. */
    private val paired: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile private var dropped: List<SportsDroppedGame> = emptyList()
    @Volatile private var last: List<String>? = null

    fun ref(eventId: String, m: NativeSportsMatch) {
        if (enabled()) espnIds[eventId] = m.providerEventId
    }

    fun pairing(eventIds: List<String>, pairs: Map<String, NativeSportsMatch>) {
        if (!enabled()) return
        for (id in eventIds) if (id in pairs) paired += id else paired -= id
    }

    fun discovery(games: List<SportsDroppedGame>) {
        if (enabled()) dropped = games.toList()
    }

    fun slate(state: SportsLiveState) {
        if (!enabled()) return
        val slate = (state as? SportsLiveState.Content)?.slate ?: return
        val zone = TimeZone.getDefault()
        val local = SimpleDateFormat("EEE yyyy-MM-dd HH:mm zzz", Locale.US).apply { timeZone = zone }
        val out = lines(slate.eventsById.values, espnIds, paired, dropped) { local.format(Date(it)) }
        if (out == last) return
        last = out
        out.forEach { SafeLog.i(TAG, it) }
    }

    /** The trace lines (pure, unit-tested): events in league / start order, then the left-out feed games. */
    internal fun lines(
        events: Collection<SportsEvent>,
        espnIds: Map<String, String>,
        paired: Set<String>,
        dropped: List<SportsDroppedGame>,
        local: (Long) -> String,
    ): List<String> {
        val out = ArrayList<String>(events.size + dropped.size + 1)
        out += "slate events=${events.size} dropped=${dropped.size}"
        for (e in events.sortedWith(compareBy<SportsEvent>({ it.leagueId }, { it.startTimeMs }, { it.id }))) {
            val device = SportsHybridDiscovery.isDeviceEventId(e.id)
            val espn = espnIds[e.id]
            val source = when {
                device -> "device"
                e.source == SportsEvent.SOURCE_CATALOG -> "catalog"
                else -> "backend"
            }
            val decision = when {
                device -> "shown"
                e.id in paired && espn != null -> "paired-with espn:$espn"
                else -> "shown unpaired"
            }
            out += fields(
                league = e.leagueId,
                espn = if (device || e.id in paired) espn else null,
                backend = if (device) null else e.id,
                away = e.away?.let { it.id ?: it.abbreviation },
                home = e.home?.let { it.id ?: it.abbreviation },
                start = e.startTimeMs,
                local = local(e.startTimeMs) + if (e.startIsListing) " (TV listing)" else "",
                status = e.status.name,
                score = if (e.away?.score != null || e.home?.score != null) "${e.away?.score ?: "-"}-${e.home?.score ?: "-"}" else null,
                clock = e.statusDetail,
                source = source,
                decision = decision,
            )
        }
        for (d in dropped.sortedBy { it.match.providerEventId }) {
            val m = d.match
            out += fields(
                league = d.leagueId ?: m.leagueSlug,
                espn = m.providerEventId,
                backend = null,
                away = m.away.abbreviation ?: m.away.displayName,
                home = m.home.abbreviation ?: m.home.displayName,
                start = m.startTimeMs,
                local = local(m.startTimeMs),
                status = SportsStatusOverlay.statusOf(m.state).name,
                score = if (m.away.score != null || m.home.score != null) "${m.away.score ?: "-"}-${m.home.score ?: "-"}" else null,
                clock = m.detail,
                source = "device",
                decision = "dropped-as-duplicate-of ${d.byEventId} (${d.why})",
            )
        }
        return out
    }

    private fun fields(
        league: String, espn: String?, backend: String?, away: String?, home: String?, start: Long, local: String,
        status: String, score: String?, clock: String?, source: String, decision: String,
    ): String = "event league=$league espn=${espn ?: "-"} backend=${backend ?: "-"} away=${clean(away)} home=${clean(home)} " +
        "startUtc=${java.time.Instant.ofEpochMilli(start)} local=\"$local\" status=$status score=${score ?: "-"} " +
        "clock=\"${clean(clock)}\" source=$source decision=$decision"

    /** Short single-line values only (no quotes, no line breaks); never a URL. */
    private fun clean(v: String?): String {
        val t = v?.replace('"', '\'')?.replace('\n', ' ')?.trim()?.take(40)
        return if (t.isNullOrEmpty() || t.contains("://")) "-" else t
    }
}
