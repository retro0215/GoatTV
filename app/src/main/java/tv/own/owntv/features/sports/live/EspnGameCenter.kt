package tv.own.owntv.features.sports.live

import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException

/**
 * Which ESPN game each on-screen GoatTV event is (backend `evt_…` events paired by the overlay, device-discovered
 * `dev_…` events and their linked backend events), for on-demand Game Center summaries. In memory only, bounded,
 * and cleared when the remote grant goes off.
 */
object SportsEspnRefs {
    data class Ref(
        val leagueId: String,
        val providerEventId: String,
        val state: NativeMatchState,
        val startTimeMs: Long,
        /** From the latest scoreboard answer: records and period scores, each only when stated. */
        val awayRecord: String? = null,
        val homeRecord: String? = null,
        val awayLine: List<String?> = emptyList(),
        val homeLine: List<String?> = emptyList(),
    )

    private const val MAX = 600
    private val refs = object : LinkedHashMap<String, Ref>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Ref>?): Boolean = size > MAX
    }

    @Synchronized
    fun record(eventId: String, m: NativeSportsMatch) {
        val league = NativeLeagueMap.goatLeagueId(m.leagueSlug) ?: return
        refs[eventId] = Ref(league, m.providerEventId, m.state, m.startTimeMs, m.away.record, m.home.record, m.away.lineScores, m.home.lineScores)
    }

    @Synchronized
    fun get(eventId: String): Ref? = refs[eventId]

    @Synchronized
    fun clear() = refs.clear()

    /** Status order: scheduled 0, live 1, over (final / postponed / canceled) 2. */
    fun rank(state: NativeMatchState): Int = when (state) {
        NativeMatchState.PRE -> 0
        NativeMatchState.IN, NativeMatchState.DELAYED -> 1
        NativeMatchState.POST, NativeMatchState.POSTPONED, NativeMatchState.CANCELED -> 2
    }
}

/**
 * One ESPN game summary on demand (the open Game Center only), sharing the device feed's [EspnAccess]: the same
 * 6-a-minute budget (the scoreboard then leaves one token for it), the same 401/403 stop and 429 back-off.
 *
 * Cache (memory only, per game): a final game is kept for the session ([MAX_FINALS], oldest dropped); a live
 * summary is reused for [LIVE_REUSE_MS]; a pre-game one for [PREGAME_REUSE_MS]. A summary describing an earlier
 * state than the scoreboard now reports (pre-game while the game is live) is never reused as is: it is asked
 * again, and served only while no newer one can be fetched. Nothing is asked while [networkAllowed] is false
 * (the cache is dropped then), and nothing is persisted, uploaded or logged beyond counts.
 */
internal class EspnSummaryClient(
    private val transport: EspnTransport,
    private val access: EspnAccess,
    private val networkAllowed: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Waited before any ESPN request: a card the viewer only passes over is cancelled here and spends nothing. */
    private val settle: suspend () -> Unit = { delay(SETTLE_MS) },
    /** Remote settings may leave a league out of every device ESPN request ([SportsFeedConfig.disabledLeagues]). */
    private val leagueAllowed: (String) -> Boolean = { true },
) {
    sealed interface Result {
        /** [fetchedAtMs]: when ESPN answered it (cache hits keep their original time). */
        data class Got(val summary: EspnSummary.Converted, val fetchedAtMs: Long) : Result
        /** Nothing usable now (refused, backing off, no budget, failed): retry on the normal schedule. */
        data object None : Result
    }

    /**
     * [finalSinceMs]: when a FINAL summary of this game was first had; [confirmed]: the one re-check
     * [FINAL_CONFIRM_MS] later has been made (ESPN completes box scores after the final; the backend did the same).
     */
    private class Entry(val summary: EspnSummary.Converted, val atMs: Long, val finalSinceMs: Long? = null, val confirmed: Boolean = false)

    private val mutex = Mutex()
    private val cache = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > MAX_ENTRIES
    }

    /** Requests made (tests, diagnostics). */
    @Volatile var requests: Int = 0
        private set

    suspend fun summary(ref: SportsEspnRefs.Ref, eventId: String): Result = mutex.withLock {
        if (!networkAllowed()) {
            cache.clear()
            return@withLock Result.None
        }
        if (!leagueAllowed(ref.leagueId)) return@withLock Result.None
        val key = ref.leagueId + "/" + ref.providerEventId
        val cached = cache[key]
        val known = SportsEspnRefs.rank(ref.state)
        if (cached != null && reusable(cached, known, clock())) return@withLock Result.Got(hinted(retarget(cached.summary, eventId), cached, clock()), cached.atMs)
        val url = EspnSummary.url(ref.leagueId, ref.providerEventId) ?: return@withLock Result.None
        val fallback = cached?.takeIf { rankOf(it.summary.phase) >= known }?.let { Result.Got(retarget(it.summary, eventId), it.atMs) } ?: Result.None
        settle()
        if (!networkAllowed()) return@withLock Result.None // withdrawn while waiting
        val now = clock()
        access.detailWanted(now) // the scoreboard leaves this Game Center a token from now on
        if (access.blocked(now)) return@withLock fallback.also { miss(ref, "blocked") }
        if (!access.budget.tryTake(now)) return@withLock fallback.also { miss(ref, "budget") }
        requests++
        val response = try {
            transport.get(url)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            return@withLock fallback.also { miss(ref, "error ${e.javaClass.simpleName}") }
        }
        access.onStatus(response.code, response.retryAfterSeconds, now, EspnSportsStatusFeed.MIN_BACKOFF_MS)
        if (response.code !in 200..299) return@withLock fallback.also { miss(ref, "http ${response.code}") }
        val converted = EspnSummary.convert(response.body, ref.leagueId, eventId)
            ?: return@withLock fallback.also { miss(ref, "unusable chars=${response.body.length}") }
        // Never replace a newer summary by an older one (an ESPN edge cache can lag a few seconds).
        if (cached != null && rankOf(converted.phase) < rankOf(cached.summary.phase)) return@withLock Result.Got(retarget(cached.summary, eventId), cached.atMs)
        val entry = if (converted.phase != EspnSummary.Phase.FINAL) Entry(converted, now) else {
            val since = cached?.finalSinceMs ?: now
            // The re-check: a FINAL asked again at least FINAL_CONFIRM_MS after the first final is final for good.
            Entry(converted, now, since, confirmed = cached?.finalSinceMs != null && now - since >= FINAL_CONFIRM_MS)
        }
        cache[key] = entry
        Log.d(TAG, "summary ${ref.leagueId} ${converted.phase} (requests=$requests)")
        Result.Got(hinted(converted, entry, now), now)
    }

    fun clear() {
        if (mutex.tryLock()) try { cache.clear() } finally { mutex.unlock() }
    }

    /** Whether a summary not had now may be had shortly (only the budget was short), so asking again soon is worth it. */
    fun mayAskSoon(): Boolean = networkAllowed() && !access.blocked(clock())

    /** Counts and status codes only: never the game or its data. */
    private fun miss(ref: SportsEspnRefs.Ref, reason: String) = Log.d(TAG, "summary ${ref.leagueId} none: $reason (requests=$requests)")

    private fun reusable(e: Entry, knownRank: Int, now: Long): Boolean {
        val phase = e.summary.phase
        if (rankOf(phase) < knownRank) return false // the scoreboard knows a later state: ask again
        val age = now - e.atMs
        if (age < 0) return false
        return when (phase) {
            // Reused until the one re-check FINAL_CONFIRM_MS after the first final, then for the session.
            EspnSummary.Phase.FINAL -> e.confirmed || e.finalSinceMs == null || now - e.finalSinceMs < FINAL_CONFIRM_MS
            EspnSummary.Phase.LIVE -> age < LIVE_REUSE_MS
            EspnSummary.Phase.PREGAME, EspnSummary.Phase.OTHER -> age < PREGAME_REUSE_MS
        }
    }

    /** An unconfirmed FINAL tells an open Game Center when to ask again (the re-check); anything else is unchanged. */
    private fun hinted(s: EspnSummary.Converted, e: Entry, now: Long): EspnSummary.Converted {
        val since = e.finalSinceMs ?: return s
        if (s.phase != EspnSummary.Phase.FINAL || e.confirmed) return s
        val seconds = maxOf(60L, (since + FINAL_CONFIRM_MS - now + 999) / 1000)
        return s.copy(dto = s.dto.copy(refreshAfterSeconds = seconds))
    }

    private fun retarget(s: EspnSummary.Converted, eventId: String): EspnSummary.Converted =
        if (s.dto.eventId == eventId) s else s.copy(dto = s.dto.copy(eventId = eventId))

    companion object {
        private const val TAG = "SportsGameCenter"
        const val LIVE_REUSE_MS = 25_000L
        const val PREGAME_REUSE_MS = 10 * 60_000L
        /** A final summary is asked once more this long after it was first had (backend `finalConfirmMs`). */
        const val FINAL_CONFIRM_MS = 90 * 60_000L
        const val MAX_ENTRIES = 40
        /** With the preview's own settle and the backend answer first, about two seconds on a card before ESPN is asked. */
        const val SETTLE_MS = 1_200L

        fun rankOf(p: EspnSummary.Phase): Int = when (p) {
            EspnSummary.Phase.PREGAME -> 0
            EspnSummary.Phase.LIVE -> 1
            EspnSummary.Phase.FINAL, EspnSummary.Phase.OTHER -> 2
        }
    }
}

/**
 * Game Center for GoatTV Test under the device-feed grant: the backend snapshot when it is good, otherwise this
 * device's own ESPN summary of the same game ([EspnSummaryClient]).
 *
 * The backend answer is kept when it is AVAILABLE, not stale, and describes at least the state the scoreboard
 * now shows for the game (a pre-game snapshot of a live game is not kept). Otherwise (pending, unavailable,
 * stale, behind, failed, or a device-discovered game the backend does not know) the device summary is used; when
 * that cannot be had either, the backend answer stands. Without the grant, for a game the feed has not paired,
 * or for an unsupported league, this is exactly the backend source.
 */
internal class DeviceSummaryGameCenterSource(
    private val backend: GameCenterDetailSource,
    private val summaries: EspnSummaryClient,
    private val enabled: () -> Boolean,
    private val refs: (String) -> SportsEspnRefs.Ref? = SportsEspnRefs::get,
    private val clock: () -> Long = System::currentTimeMillis,
) : GameCenterDetailSource {

    override suspend fun fetch(eventId: String): GameCenterFetch {
        val ref = if (enabled()) refs(eventId)?.takeIf { EspnSummary.url(it.leagueId, it.providerEventId) != null } else null
        if (ref == null) return backend.fetch(eventId)
        val fromBackend = if (GameCenterApi.EVENT_ID.matches(eventId)) backend.fetch(eventId) else null
        val b = (fromBackend as? GameCenterFetch.Loaded)?.detail
        // An answer this device's ESPN data built or changed (a summary, the scoreboard's line / records) is marked,
        // so it can be dropped the moment the device feed is withdrawn; the backend's own answer, unchanged, is not.
        return withDeviceData(eventId, ref, fromBackend, b).let { r ->
            if (r is GameCenterFetch.Loaded && r.detail.copy(refreshAfterMs = b?.refreshAfterMs) != b) GameCenterFetch.Loaded(r.detail.copy(fromDevice = true)) else r
        }
    }

    private suspend fun withDeviceData(eventId: String, ref: SportsEspnRefs.Ref, fromBackend: GameCenterFetch?, b: GameCenterDetail?): GameCenterFetch {
        val known = SportsEspnRefs.rank(ref.state)
        if (b != null && b.availability == GameCenterAvailability.AVAILABLE && !b.stale && phaseRank(b.phase) >= known) {
            return GameCenterFetch.Loaded(withScoreboard(b, ref))
        }
        return when (val d = summaries.summary(ref, eventId)) {
            is EspnSummaryClient.Result.Got -> {
                val detail = GameCenterApi.toDomain(d.summary.dto)
                val lateLive = d.summary.phase == EspnSummary.Phase.LIVE && clock() - d.fetchedAtMs > STALE_LIVE_MS
                // A backend snapshot of a later state than the device summary (rare) wins: never older over newer.
                if (b != null && b.availability == GameCenterAvailability.AVAILABLE && phaseRank(b.phase) > phaseRank(detail.phase)) {
                    GameCenterFetch.Loaded(withScoreboard(b, ref))
                } else {
                    GameCenterFetch.Loaded(withScoreboard(if (lateLive) detail.copy(stale = true) else detail, ref))
                }
            }
            // The backend answer stands; when only the budget was short, ask again in 30 s, not on the backend's
            // (often two-minute) schedule, and never stop asking because a stale snapshot said nothing more comes.
            EspnSummaryClient.Result.None -> (b?.let { GameCenterFetch.Loaded(retrySoon(withScoreboard(it, ref))) } ?: fromBackend)
                ?: GameCenterFetch.Failed(NO_SUMMARY_RETRY_MS)
        }
    }

    private fun retrySoon(d: GameCenterDetail): GameCenterDetail =
        if (!summaries.mayAskSoon()) d else d.copy(refreshAfterMs = minOf(d.refreshAfterMs ?: NO_SUMMARY_RETRY_MS, NO_SUMMARY_RETRY_MS))

    /**
     * Records and period scores from the latest scoreboard where the detail lacks them (the backend contract has no
     * records; its line score can be older than the scoreboard's). Only for an AVAILABLE detail; nothing invented.
     */
    private fun withScoreboard(d: GameCenterDetail, ref: SportsEspnRefs.Ref): GameCenterDetail {
        if (d.availability != GameCenterAvailability.AVAILABLE) return d
        val played = ref.state == NativeMatchState.IN || ref.state == NativeMatchState.POST || ref.state == NativeMatchState.DELAYED
        val n = maxOf(ref.awayLine.size, ref.homeLine.size)
        val scoreboardLine = if (played && n > 0) {
            EspnSummary.lineLabels(ref.leagueId, n)?.let { GameCenterLineScore.of(it, List(n) { i -> ref.awayLine.getOrNull(i) }, List(n) { i -> ref.homeLine.getOrNull(i) }) }
        } else null
        // The scoreboard's line wins over the detail's when it has more periods (it is polled more often).
        val line = when {
            d.lineScore == null -> scoreboardLine
            scoreboardLine != null && scoreboardLine.labels.size > d.lineScore.labels.size -> scoreboardLine
            else -> d.lineScore
        }
        return d.copy(lineScore = line, awayRecord = d.awayRecord ?: ref.awayRecord, homeRecord = d.homeRecord ?: ref.homeRecord)
    }

    private fun phaseRank(p: GameCenterPhase?): Int = when (p) {
        null -> -1
        GameCenterPhase.UPCOMING -> 0
        GameCenterPhase.LIVE -> 1
        GameCenterPhase.FINAL, GameCenterPhase.INTERRUPTED -> 2
    }

    companion object {
        /** A live summary older than this (no budget to refresh it) is shown marked "may be delayed". */
        const val STALE_LIVE_MS = 90_000L
        const val NO_SUMMARY_RETRY_MS = 30_000L
    }
}
