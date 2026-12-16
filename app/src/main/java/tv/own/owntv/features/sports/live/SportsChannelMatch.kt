package tv.own.owntv.features.sports.live

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * Client side of SB-069 Option C, `GET /sports/channels/match?brand=&q=` (contract v1,
 * plans/SB-069-option-C-api-contract-2026-12-05.md). Pure and unit-tested; [BackendChannelMatchLinker] does the I/O.
 *
 * Sent per game: league, start, TBD flag, both team names (+ abbreviation) and the listed broadcast names/markets.
 * Never sent: provider ids, scores, device, profile, playlist or user data. The brand is the build's own
 * `?brand=` ([SportsApiClient]), so channels come from this brand's catalog only.
 *
 * A game the backend would refuse (outside its start window, overlong or control-character text, same teams) is
 * never sent, because one bad game makes the whole request fail.
 *
 * 4.6.6 (contract: goattv-admin sports-service/docs/MATCH-ROUTE-SOCCER-UFC.md): soccer and UFC device games are offered
 * too ([NativeLeagueMap.matchLeagueIds]). Soccer items have the team-game shape without "b" (soccer matching never uses
 * networks; answered while SPORTS_API_MATCH_SOCCER is on). A UFC card item is
 * `{"l":"ufc","s":<event date>,"t":0|1,"n":<ESPN event name, 1..120>,"m":[<fighter A>,<fighter B>]}`: never "h" / "a";
 * "m" only when the card flags its main event (ESPN `featured`, or the last competition when it was kept), else left out.
 * Answered while SPORTS_API_MATCH_MMA is on; otherwise 400, cached per league by [BackendChannelMatchLinker].
 * Soccer and UFC games are asked only within [NEW_LEAGUE_AHEAD_MS] of kickoff or while their league is in view
 * ([askNow]) to keep the backend load down; US team leagues are asked as in 4.6.5.
 */
internal object SportsChannelMatch {
    const val MAX_PER_REQUEST = 10
    const val MAX_Q_LENGTH = 1800
    /** Two games this close share no channel (backend CONCURRENT_WINDOW_MINUTES). */
    const val CONCURRENT_WINDOW_MS = 150 * 60_000L
    const val MIN_CONFIDENCE = 75
    const val MAX_CHANNELS = 10

    /** Backend window is now − 6 h … now + 14 d; a margin keeps clock skew from failing a request. */
    private const val PAST_MS = 5 * 3_600_000L
    private const val FUTURE_MS = 13 * 86_400_000L
    private const val MAX_NAME = 80
    private const val MAX_ABBR = 12
    private const val MAX_BROADCAST_NAME = 64
    private const val MAX_CARD_NAME = 120
    /** Soccer / UFC games are offered to the backend only this close to kickoff (or while their league is in view). */
    const val NEW_LEAGUE_AHEAD_MS = 24 * 3_600_000L

    /**
     * Whether [c] is offered to the backend now. US team leagues: always (4.6.5). Soccer and UFC (4.6.6): only a game
     * starting within [NEW_LEAGUE_AHEAD_MS] (or already started), or one whose league is in view ([focus]).
     */
    fun askNow(c: SportsLinkCandidate, now: Long, focus: Set<String>): Boolean {
        val league = c.event.leagueId
        if (league in NativeLeagueMap.teamLeagueIds) return true
        return league in focus || c.match.startTimeMs - now <= NEW_LEAGUE_AHEAD_MS
    }

    /** Reasons the backend may return for a candidate; the network-derived ones are guarded across requests. */
    val BROADCAST_REASONS: Set<String> = setOf("manual", "network_exact", "network_alias", "rsn", "team_rsn")
    /**
     * 4.6.6: also `team_feed`, the backend's guide-verified team channel (and Portuguese guide match); like every reason
     * it still needs [MIN_CONFIDENCE]. Backend order and [MAX_CHANNELS] are unchanged.
     */
    val ACCEPTED_REASONS: Set<String> = BROADCAST_REASONS + "event_channel" + "team_feed"

    private val CONTROL = Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u2028\\u2029]")
    private val WHITESPACE = Regex("\\s+")
    private val MARKETS = setOf("N", "H", "A", "R")

    /** One parsed answer, in request order. */
    sealed interface Answer {
        data class Matched(val channels: List<SportsChannelRef>) : Answer
        data class Stored(val event: SportsEvent) : Answer
        data object NoChannels : Answer
        /** unknown_team / ambiguous_team / placeholder. */
        data object Unresolvable : Answer
        /** unavailable, or a status this app does not know: ask again later. */
        data object Unavailable : Answer
    }

    /** The request item for [c] (compact JSON, deterministic), or null when it must not be sent. */
    fun item(c: SportsLinkCandidate, now: Long): String? {
        val m = c.match
        if (c.event.leagueId !in NativeLeagueMap.matchLeagueIds) return null
        if (m.startTimeMs < now - PAST_MS || m.startTimeMs > now + FUTURE_MS) return null
        val tbd = m.state == NativeMatchState.PRE && m.detail == "TBD"
        if (m.fight != null) return cardItem(c, tbd)
        val home = team(m.home) ?: return null
        val away = team(m.away) ?: return null
        if (SportsStatusOverlay.norm(home.first) == SportsStatusOverlay.norm(away.first)) return null
        val soccer = NativeLeagueMap.isSoccer(c.event.leagueId)
        val b = ArrayList<String>()
        val seen = HashSet<String>()
        for (x in m.broadcasts) {
            val name = clean(x.name, MAX_BROADCAST_NAME) ?: continue
            val market = x.market?.takeIf { it in MARKETS }
            if (!seen.add(name.lowercase() + "|" + market)) continue
            b += if (market == null) q(name) else "[" + q(name) + "," + q(market) + "]"
            if (b.size == NativeSportsMatch.MAX_BROADCASTS) break
        }
        // Written by hand: fixed key order on every org.json implementation, so the same games give the same q.
        return "{\"l\":" + q(c.event.leagueId) + ",\"s\":" + q(SportsApiClient.isoUtc(m.startTimeMs)) +
            ",\"t\":" + (if (tbd) 1 else 0) + ",\"h\":" + teamJson(home) + ",\"a\":" + teamJson(away) +
            (if (soccer) "" else ",\"b\":[" + b.joinToString(",") + "]") + "}"
    }

    /** A UFC card item ("n" required; "m" only for a flagged main event with two distinct named fighters), or null. */
    private fun cardItem(c: SportsLinkCandidate, tbd: Boolean): String? {
        val name = (c.match.title ?: c.event.title)?.let { clean(it, MAX_CARD_NAME) } ?: return null
        val fighters = c.match.fight?.bouts?.firstOrNull { it.mainEvent }?.fighters
            ?.takeIf { it.size == 2 }?.map { clean(it.name, MAX_NAME) }
            ?.takeIf { f -> f.all { it != null && !EspnScoreboard.isPlaceholderFighter(it) } && SportsStatusOverlay.norm(f[0]!!) != SportsStatusOverlay.norm(f[1]!!) }
        return "{\"l\":" + q(c.event.leagueId) + ",\"s\":" + q(SportsApiClient.isoUtc(c.match.startTimeMs)) +
            ",\"t\":" + (if (tbd) 1 else 0) + ",\"n\":" + q(name) +
            (fighters?.let { f -> ",\"m\":[" + q(f[0]!!) + "," + q(f[1]!!) + "]" } ?: "") + "}"
    }

    /**
     * Requests for [items] (candidate → item): one league per request, games in start order, at most
     * [MAX_PER_REQUEST] and [MAX_Q_LENGTH] each. Same games → same requests (CDN-cacheable).
     */
    fun batches(items: List<Pair<SportsLinkCandidate, String>>): List<List<Pair<SportsLinkCandidate, String>>> {
        val out = ArrayList<List<Pair<SportsLinkCandidate, String>>>()
        for ((_, games) in items.groupBy { it.first.event.leagueId }.toSortedMap()) {
            var batch = ArrayList<Pair<SportsLinkCandidate, String>>()
            for (g in games.sortedWith(compareBy({ it.first.match.startTimeMs }, { it.first.event.id }))) {
                if (encodedLength(listOf(g)) > MAX_Q_LENGTH) continue
                if (batch.size == MAX_PER_REQUEST || encodedLength(batch + g) > MAX_Q_LENGTH) {
                    out += batch
                    batch = ArrayList()
                }
                batch += g
            }
            if (batch.isNotEmpty()) out += batch
        }
        return out
    }

    fun encode(items: List<String>): String = base64Url(("[" + items.joinToString(",") + "]").toByteArray(Charsets.UTF_8))

    private fun encodedLength(batch: List<Pair<SportsLinkCandidate, String>>): Int {
        val bytes = 2 + batch.sumOf { it.second.toByteArray(Charsets.UTF_8).size } + maxOf(0, batch.size - 1)
        return (bytes * 4 + 2) / 3
    }

    /** `{"results":[…]}` → answers in request order; null when the body is not that shape. */
    fun parseResults(body: String): List<Answer>? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val arr = root.optJSONArray("results") ?: return null
        return List(arr.length()) { i -> answer(arr.optJSONObject(i)) }
    }

    private fun answer(o: JSONObject?): Answer = when (o?.optString("status")) {
        "matched" -> channels(o.optJSONArray("channels")).let { if (it.isEmpty()) Answer.NoChannels else Answer.Matched(it) }
        "stored" -> o.optJSONObject("event")?.let { SportsApiParser.parseEvent(it) }?.let { Answer.Stored(it) } ?: Answer.Unavailable
        "no_channels" -> Answer.NoChannels
        "unknown_team", "ambiguous_team", "placeholder" -> Answer.Unresolvable
        else -> Answer.Unavailable
    }

    /** Backend ranking kept; anything outside the contract (reason, confidence, missing remote id, duplicates) dropped. */
    private fun channels(arr: JSONArray?): List<SportsChannelRef> =
        SportsApiParser.parseChannels(arr)
            .filter { it.reason in ACCEPTED_REASONS && it.confidence >= MIN_CONFIDENCE && it.remoteId.isNotBlank() }
            .distinctBy { it.channelId }
            .take(MAX_CHANNELS)

    /**
     * Cross-request concurrency guard (contract rule 3, extended to every game on screen): a channel that another
     * game starting less than [CONCURRENT_WINDOW_MS] apart also lists cannot be attributed safely, so it is removed
     * from every device-discovered game. Backend games ([others] and non-`dev_` entries) keep their channels.
     */
    fun withoutConflicts(events: List<SportsEvent>, others: Collection<SportsEvent>): List<SportsEvent> {
        if (events.none { SportsHybridDiscovery.isDeviceEventId(it.id) && it.channels.isNotEmpty() }) return events
        val ids = events.mapTo(HashSet()) { it.id }
        val all = events + others.filter { it.id !in ids }
        return events.map { e ->
            if (!SportsHybridDiscovery.isDeviceEventId(e.id) || e.channels.isEmpty()) return@map e
            val kept = e.channels.filter { ref ->
                all.none { o ->
                    o.id != e.id && abs(o.startTimeMs - e.startTimeMs) < CONCURRENT_WINDOW_MS &&
                        o.channels.any { it.channelId == ref.channelId || it.remoteId == ref.remoteId }
                }
            }
            if (kept.size == e.channels.size) e else e.copy(channels = kept)
        }
    }

    private fun team(c: NativeCompetitor): Pair<String, String?>? {
        val name = clean(c.displayName, MAX_NAME) ?: return null
        return name to c.abbreviation?.let { clean(it, MAX_ABBR) }
    }

    private fun teamJson(t: Pair<String, String?>): String = "[" + q(t.first) + (t.second?.let { "," + q(it) } ?: "") + "]"

    private fun q(s: String): String = JSONObject.quote(s)

    private fun clean(raw: String, max: Int): String? {
        val s = raw.replace(WHITESPACE, " ").trim()
        return s.takeIf { it.isNotEmpty() && it.length <= max && !CONTROL.containsMatchIn(it) }
    }

    private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /** RFC 4648 base64url without padding (java.util.Base64 needs API 26; minSdk is 24). */
    internal fun base64Url(bytes: ByteArray): String {
        val sb = StringBuilder((bytes.size * 4 + 2) / 3)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xff
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xff else -1
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xff else -1
            sb.append(B64[b0 shr 2])
            sb.append(B64[((b0 and 0x03) shl 4) or (if (b1 < 0) 0 else b1 shr 4)])
            if (b1 >= 0) sb.append(B64[((b1 and 0x0f) shl 2) or (if (b2 < 0) 0 else b2 shr 6)])
            if (b2 >= 0) sb.append(B64[b2 and 0x3f])
            i += 3
        }
        return sb.toString()
    }
}

/**
 * [SportsDiscoveryLinker] over the backend channel match. Failure handling (contract v1; 4.6.6 MATCH-LATENCY: bounded):
 *  - 404 (feature off on the backend) → no requests for 30 min (a switch state, not a penalty);
 *  - 429 → no requests for the backend's Retry-After, kept within [MIN_BACKOFF_MS]..[MAX_BACKOFF_MS] (4.6.5: at least
 *    5 min, which locked every device behind one home IP out of channels);
 *  - 5xx / network / malformed → exponential back-off from [FIRST_BACKOFF_MS], at most [MAX_BACKOFF_MS]; a success
 *    resets it;
 *  - 400 → those games are answered [SportsLinkAnswer.Unresolvable];
 *  - at most [MAX_REQUESTS_PER_MINUTE] requests a minute (the backend allows 6 per client).
 * [readyAtMs] says when the next request may go out, so the matching queue ([SportsMatchQueue]) waits for it instead of
 * asking; [lastSentIds] says which games the last call really sent.
 * Games that cannot be sent are [SportsLinkAnswer.Unresolvable]. A `stored` answer is returned as is; the overlay
 * re-validates it ([SportsHybridDiscovery.acceptsLink]).
 */
internal class BackendChannelMatchLinker(
    private val request: suspend (q: String) -> SportsApiResult<List<SportsChannelMatch.Answer>>,
    private val clock: () -> Long = System::currentTimeMillis,
) : SportsDiscoveryLinker {
    private var blockedUntilMs = Long.MIN_VALUE
    private var failureStreak = 0
    private var featureOffUntilMs = Long.MIN_VALUE
    private val sent = ArrayDeque<Long>()
    @Volatile private var lastSent: Set<String> = emptySet()
    /** League → until when the backend is not asked about it ("league is not supported", or a refused UFC request). */
    private val leagueOffUntil = HashMap<String, Long>()

    /** Exposed for tests: the league is not asked about now. */
    fun leagueOff(league: String): Boolean = leagueOffUntil[league]?.let { clock() < it } == true

    /** Exposed for tests and logs. */
    val blockedUntil: Long get() = blockedUntilMs

    override fun readyAtMs(now: Long): Long {
        var at = maxOf(now, blockedUntilMs)
        synchronized(sent) {
            while (sent.isNotEmpty() && now - sent.first() >= 60_000L) sent.removeFirst()
            if (sent.size >= MAX_REQUESTS_PER_MINUTE) at = maxOf(at, sent.first() + 60_000L)
        }
        return at
    }

    override fun lastSentIds(): Set<String> = lastSent

    override fun featureOff(now: Long): Boolean = now < featureOffUntilMs

    override suspend fun link(candidates: List<SportsLinkCandidate>): Map<String, SportsLinkAnswer> {
        val now = clock()
        lastSent = emptySet()
        if (now < blockedUntilMs) return emptyMap()
        val out = HashMap<String, SportsLinkAnswer>()
        val items = ArrayList<Pair<SportsLinkCandidate, String>>()
        for (c in candidates) {
            // A league the backend said it does not support is answered here, without a request (no retry storm).
            val off = leagueOffUntil[c.event.leagueId]?.let { now < it } == true
            val item = if (off) null else SportsChannelMatch.item(c, now)
            if (item == null) out[c.event.id] = SportsLinkAnswer.Unresolvable else items += c to item
        }
        for (batch in SportsChannelMatch.batches(items)) {
            val full = synchronized(sent) {
                while (sent.isNotEmpty() && now - sent.first() >= 60_000L) sent.removeFirst()
                (sent.size >= MAX_REQUESTS_PER_MINUTE).also { if (!it) sent.addLast(now) }
            }
            if (full) break
            // Marked sent before waiting for the answer: a timeout that abandons this call still counts as an attempt.
            lastSent = lastSent + batch.map { it.first.event.id }
            when (val r = request(SportsChannelMatch.encode(batch.map { it.second }))) {
                is SportsApiResult.Success -> {
                    if (r.value.size != batch.size) { fail(now); break }
                    failureStreak = 0
                    batch.forEachIndexed { i, (c, _) -> toLink(r.value[i])?.let { out[c.event.id] = it } }
                }
                is SportsApiResult.RateLimited -> {
                    block(now, (r.retryAfterSeconds * 1000).coerceIn(MIN_BACKOFF_MS, MAX_BACKOFF_MS)); break
                }
                is SportsApiResult.Rejected ->
                    if (r.code == 404) { featureOffUntilMs = now + FEATURE_OFF_MS; block(now, FEATURE_OFF_MS); break } else {
                        batch.forEach { out[it.first.event.id] = SportsLinkAnswer.Unresolvable }
                        // Soccer while SPORTS_API_MATCH_SOCCER is off, UFC until the backend accepts cards: that league
                        // is not asked again for [LEAGUE_OFF_MS]; other leagues carry on.
                        val league = batch.first().first.event.leagueId
                        if (leagueUnsupported(r.error) || (r.code == 400 && league == "ufc")) leagueOffUntil[league] = now + LEAGUE_OFF_MS
                    }
                is SportsApiResult.Unavailable -> { fail(now); break }
            }
        }
        return out
    }

    private fun block(now: Long, forMs: Long) {
        blockedUntilMs = now + forMs
    }

    /** Server / network failure: exponential back-off, bounded by [MAX_BACKOFF_MS]. */
    private fun fail(now: Long) {
        failureStreak++
        block(now, backoffMs(failureStreak))
    }

    private fun toLink(a: SportsChannelMatch.Answer): SportsLinkAnswer? = when (a) {
        is SportsChannelMatch.Answer.Matched -> SportsLinkAnswer.Channels(a.channels)
        is SportsChannelMatch.Answer.Stored -> SportsLinkAnswer.Stored(a.event)
        SportsChannelMatch.Answer.NoChannels -> SportsLinkAnswer.Channels(emptyList())
        SportsChannelMatch.Answer.Unresolvable -> SportsLinkAnswer.Unresolvable
        SportsChannelMatch.Answer.Unavailable -> null
    }

    companion object {
        /** 4.6.6: 5 (4.6.5: 4); background matching uses at most 3 ([SportsMatchQueue.BACKGROUND_PER_MINUTE]), so opened games get 2. */
        const val MAX_REQUESTS_PER_MINUTE = 5
        /** Shortest and longest wait after a refusal or failure (4.6.5: always at least 5 min). */
        const val MIN_BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 120_000L
        const val FIRST_BACKOFF_MS = 5_000L

        /** 5 s, 10 s, 20 s, 40 s, 80 s, then 120 s. */
        fun backoffMs(failures: Int): Long =
            (FIRST_BACKOFF_MS shl (failures - 1).coerceIn(0, 5)).coerceAtMost(MAX_BACKOFF_MS)
        const val FEATURE_OFF_MS = 30 * 60_000L
        /** A league the backend does not support is not asked about for this long. */
        const val LEAGUE_OFF_MS = 60 * 60_000L

        /** The backend's "league is not supported." refusal (match_route / parseCandidates). */
        fun leagueUnsupported(error: String?): Boolean = error?.contains("not supported", ignoreCase = true) == true
    }
}
