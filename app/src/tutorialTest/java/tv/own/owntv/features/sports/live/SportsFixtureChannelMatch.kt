package tv.own.owntv.features.sports.live

import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlin.math.abs

/**
 * GoatTV Test ONLY (src/tutorialTest). Mocked `GET /sports/channels/match`: decodes the REAL request the app built
 * ([SportsChannelMatch.item] / [SportsChannelMatch.encode]), answers each game per [SportsFixtureScript.scenarioFor],
 * and returns the body through the REAL parser ([SportsChannelMatch.parseResults]). Nothing leaves the device.
 *
 * Matched answers reuse channel refs the backend already gave this brand for OTHER games (≥ 3 h away, so the
 * concurrency guard keeps them), so Select Channel / Watch Now resolve and play the user's real channels.
 *
 * [Failure] selects a whole-request failure to exercise the linker's retry limits and cooldowns.
 */
internal class SportsFixtureChannelMatch(
    private val script: SportsFixtureScript,
    private val failure: () -> Failure,
    private val log: (String) -> Unit = {},
) {
    enum class Failure(val key: String) {
        NONE("ok"), NOT_FOUND("404"), BAD_REQUEST("400"), RATE_LIMITED("429"), SERVER("503"),
        TIMEOUT("timeout"), MALFORMED("malformed"), WRONG_COUNT("count");

        companion object {
            fun of(key: String?): Failure = entries.firstOrNull { it.key == key?.trim()?.lowercase() } ?: NONE
        }
    }

    var requests = 0
        private set

    suspend fun answer(q: String, backend: List<SportsEvent>): SportsApiResult<List<SportsChannelMatch.Answer>> {
        requests++
        val items = decode(q) ?: return SportsApiResult.Rejected(400, "q is not valid.")
        val f = failure()
        log("fixture channel match #$requests games=${items.length()} failure=${f.key}")
        return when (f) {
            Failure.NOT_FOUND -> SportsApiResult.Rejected(404, "Not found.")
            Failure.BAD_REQUEST -> SportsApiResult.Rejected(400, "q is not valid.")
            Failure.RATE_LIMITED -> SportsApiResult.RateLimited(60)
            Failure.SERVER -> SportsApiResult.Unavailable(SportsApiResult.Reason.SERVER)
            Failure.TIMEOUT -> { delay(TIMEOUT_DELAY_MS); SportsApiResult.Unavailable(SportsApiResult.Reason.NETWORK) }
            Failure.MALFORMED -> SportsChannelMatch.parseResults("<html>fixture</html>")
                ?.let { SportsApiResult.Success(it) } ?: SportsApiResult.Unavailable(SportsApiResult.Reason.MALFORMED)
            Failure.WRONG_COUNT, Failure.NONE -> {
                val body = body(items, backend)
                val parsed = SportsChannelMatch.parseResults(body)
                    ?: return SportsApiResult.Unavailable(SportsApiResult.Reason.MALFORMED)
                SportsApiResult.Success(if (f == Failure.WRONG_COUNT) parsed.drop(1) else parsed)
            }
        }
    }

    /** `{"results":[…]}` for [items], one result per game in order. */
    internal fun body(items: JSONArray, backend: List<SportsEvent>): String {
        val results = JSONArray()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: JSONObject()
            val home = item.optJSONArray("h")?.optString(0).orEmpty()
            val startMs = runCatching { Instant.parse(item.optString("s")).toEpochMilli() }.getOrDefault(0L)
            results.put(
                when (script.scenarioFor(home)) {
                    SportsFixtureScript.Scenario.MATCHED -> {
                        val refs = donorChannels(startMs, backend, script.matchedSlot(home))
                        if (refs.length() == 0) JSONObject().put("status", "no_channels")
                        else JSONObject().put("status", "matched").put("channels", refs)
                    }
                    SportsFixtureScript.Scenario.NO_CHANNELS -> JSONObject().put("status", "no_channels")
                    SportsFixtureScript.Scenario.UNRESOLVABLE -> JSONObject().put("status", "unknown_team")
                    SportsFixtureScript.Scenario.UNAVAILABLE -> JSONObject().put("status", "unavailable")
                    SportsFixtureScript.Scenario.STORED_MISMATCH -> JSONObject().put("status", "stored").put(
                        "event",
                        JSONObject().put("id", "evt_fixturemismatch01").put("leagueId", item.optString("l"))
                            .put("startTime", item.optString("s")).put("status", "SCHEDULED")
                            .put("home", JSONObject().put("name", "Fixture Other Home"))
                            .put("away", JSONObject().put("name", "Fixture Other Away")),
                    )
                },
            )
        }
        return JSONObject().put("results", results).toString()
    }

    /**
     * Real channel refs for a MATCHED fixture game, chosen so the app's own concurrency guard
     * ([SportsChannelMatch.withoutConflicts]) keeps them: refs from backend games >= [DONOR_MIN_GAP_MS] away,
     * none that any backend game within the guard window lists, unique by channel id AND remote id, and each
     * MATCHED fixture game gets its own disjoint slice ([slot]) so two matched games never share a channel.
     * Always-on broadcast channels come first (per-event channels are dark outside their own event, so they
     * cannot prove playback); the first matched game gets [SLOT_SIZES][0] refs (Select channel), the second one
     * ref (Watch with a single channel).
     */
    private fun donorChannels(startMs: Long, backend: List<SportsEvent>, slot: Int): JSONArray {
        val out = JSONArray()
        if (slot < 0) return out
        val near = backend.filter { abs(it.startTimeMs - startMs) < SportsChannelMatch.CONCURRENT_WINDOW_MS }
        val busyIds = near.flatMapTo(HashSet()) { e -> e.channels.map { it.channelId } }
        val busyRemotes = near.flatMapTo(HashSet()) { e -> e.channels.map { it.remoteId } }
        val ids = HashSet<String>()
        val remotes = HashSet<String>()
        val pool = ArrayList<SportsChannelRef>()
        for (e in backend.sortedWith(compareBy({ it.startTimeMs }, { it.id }))) {
            if (abs(e.startTimeMs - startMs) < DONOR_MIN_GAP_MS) continue
            for (c in e.channels) {
                if (c.remoteId.isBlank() || c.channelId in busyIds || c.remoteId in busyRemotes) continue
                if (!ids.add(c.channelId) || !remotes.add(c.remoteId)) continue
                pool += c
            }
        }
        val ordered = pool.filter { it.reason in SportsChannelMatch.BROADCAST_REASONS } +
            pool.filterNot { it.reason in SportsChannelMatch.BROADCAST_REASONS }
        val from = (0 until slot).sumOf { slotSize(it) }
        for (c in ordered.drop(from).take(slotSize(slot))) {
            out.put(
                JSONObject().put("channelId", c.channelId).put("remoteId", c.remoteId).put("name", c.name)
                    .put("epgChannelId", c.epgChannelId).put("category", c.category).put("logoUrl", c.logoUrl)
                    .put("networkKey", c.networkKey).put("confidence", maxOf(c.confidence, 80))
                    .put("reason", if (c.reason in SportsChannelMatch.ACCEPTED_REASONS) c.reason else "network_exact"),
            )
        }
        return out
    }

    companion object {
        const val DONOR_MIN_GAP_MS = 3 * 3_600_000L
        const val MAX_DONOR_CHANNELS = 2
        /** Refs per MATCHED game, in plan order: 2 (Select channel), then 1 (Watch, single channel). */
        val SLOT_SIZES = intArrayOf(2, 1)
        fun slotSize(slot: Int): Int = SLOT_SIZES.getOrElse(slot) { MAX_DONOR_CHANNELS }
        const val TIMEOUT_DELAY_MS = 3_000L

        /** base64url JSON array → items, or null when [q] is not the app's own encoding. */
        fun decode(q: String): JSONArray? = runCatching {
            JSONArray(String(base64UrlDecode(q), Charsets.UTF_8))
        }.getOrNull()

        private fun base64UrlDecode(s: String): ByteArray {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
            val out = java.io.ByteArrayOutputStream()
            var buffer = 0
            var bits = 0
            for (ch in s) {
                val v = alphabet.indexOf(ch)
                require(v >= 0) { "not base64url" }
                buffer = (buffer shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.write((buffer shr bits) and 0xff)
                }
            }
            return out.toByteArray()
        }
    }
}
