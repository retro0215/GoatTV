package tv.own.owntv.features.sports.live

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure parser for the Sports API JSON (org.json, like the other API parsers). Tolerant by design:
 * unknown fields are ignored, a malformed event is dropped on its own instead of failing the whole
 * payload, and a payload that isn't the expected JSON object yields null (→ "temporarily unavailable").
 */
internal object SportsApiParser {

    fun parseHome(body: String): SportsHomePayload? = runCatching {
        val root = JSONObject(body)
        val cursor = root.optStringOrNull("cursor") ?: return null
        val events = parseEvents(root.optJSONArray("events")) ?: return null
        SportsHomePayload(
            generatedAtMs = parseIsoUtcMs(root.optStringOrNull("generatedAt")) ?: 0L,
            cursor = cursor,
            leagues = parseLeagues(root.optJSONArray("leagues")),
            popular = root.optJSONArray("popular").strings(),
            events = events,
            deviceFeed = parseDeviceFeed(root),
        )
    }.getOrNull()

    /**
     * `deviceFeed` of /sports/home and /sports/events: a grant only for exactly
     * `{"enabled": true, "issuedAt": <ISO>, "expiresAt": <ISO>}` with a lifetime (expiresAt - issuedAt, both server
     * clock) in (0, [SportsDeviceFeedRemote.MAX_LIFETIME_MS]]. Anything else, including a missing field, a string
     * "true" or an expired grant, is OFF (null). An optional `config` object carries [SportsFeedConfig] (validated;
     * it can only reduce device traffic). 4.6.3 ignores `config`, so sending it keeps those devices working.
     */
    internal fun parseDeviceFeed(root: JSONObject): SportsDeviceFeedGrant? {
        val o = root.optJSONObject("deviceFeed") ?: return null
        if (o.opt("enabled") != true) return null
        val issued = parseIsoUtcMs(o.optStringOrNull("issuedAt")) ?: return null
        val expires = parseIsoUtcMs(o.optStringOrNull("expiresAt")) ?: return null
        val lifetime = expires - issued
        if (lifetime <= 0 || lifetime > SportsDeviceFeedRemote.MAX_LIFETIME_MS) return null
        // Optional scheduling settings: validated field by field; anything unusable keeps the local default.
        return SportsDeviceFeedGrant(lifetime, SportsFeedConfig.parse(o.optJSONObject("config")))
    }

    fun parseEventsPage(body: String): SportsEventsPayload? = runCatching {
        val root = JSONObject(body)
        val cursor = root.optStringOrNull("cursor") ?: return null
        val events = parseEvents(root.optJSONArray("events")) ?: return null
        SportsEventsPayload(cursor = cursor, events = events, deviceFeed = parseDeviceFeed(root))
    }.getOrNull()

    fun parseLeaguesPage(body: String): List<SportsLeague>? = runCatching {
        val arr = JSONObject(body).optJSONArray("leagues") ?: return null
        parseLeagues(arr)
    }.getOrNull()

    /** `{"error": "…"}` bodies the API sends with 4xx/5xx; null when absent or not JSON. */
    fun parseError(body: String): String? = runCatching { JSONObject(body).optStringOrNull("error") }.getOrNull()

    private fun parseLeagues(arr: JSONArray?): List<SportsLeague> {
        if (arr == null) return emptyList()
        val out = ArrayList<SportsLeague>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optStringOrNull("id") ?: continue
            val name = o.optStringOrNull("name") ?: id.uppercase()
            out += SportsLeague(
                id = id,
                name = name,
                shortName = o.optStringOrNull("shortName") ?: name,
                order = o.optInt("order", Int.MAX_VALUE),
                sport = o.optStringOrNull("sport"),
                participantKind = o.optStringOrNull("participantKind"),
                competitionType = o.optStringOrNull("competitionType"),
                region = o.optStringOrNull("region"),
                gender = o.optStringOrNull("gender"),
                logoUrl = o.optStringOrNull("logoUrl")?.takeIf { it.startsWith("https://") || it.startsWith("http://") },
                logoApproved = logoApproved(o),
                dataState = SportsLeagueDataState.parse(o.optStringOrNull("dataState")),
            )
        }
        return out.sortedWith(compareBy<SportsLeague> { it.order }.thenBy { it.id })
    }

    /** Null only when [arr] is missing (the payload is not what we expect). */
    private fun parseEvents(arr: JSONArray?): List<SportsEvent>? {
        if (arr == null) return null
        val out = ArrayList<SportsEvent>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            parseEvent(o)?.let { out += it }
        }
        return out
    }

    internal fun parseEvent(o: JSONObject): SportsEvent? {
        val id = o.optStringOrNull("id") ?: return null
        val leagueId = o.optStringOrNull("leagueId") ?: return null
        val start = parseIsoUtcMs(o.optStringOrNull("startTime")) ?: return null
        val home = o.optJSONObject("home")?.let(::parseTeam)
        val away = o.optJSONObject("away")?.let(::parseTeam)
        val title = o.optStringOrNull("title")
        // An event with neither participants nor a title has nothing to render.
        if (home == null && away == null && title == null) return null
        val source = o.optStringOrNull("source")?.lowercase()
        val listing = source == SportsEvent.SOURCE_CATALOG
        val status = SportsEventStatus.parse(o.optStringOrNull("status")).let {
            // A TV-listings game is never live or final (nothing confirms it started or ended): defensive, whatever
            // a future backend sends.
            if (listing && it != SportsEventStatus.SCHEDULED && it != SportsEventStatus.POSTPONED && it != SportsEventStatus.CANCELED) SportsEventStatus.UNKNOWN else it
        }
        return SportsEvent(
            id = id,
            leagueId = leagueId,
            title = title,
            away = if (listing) away?.copy(score = null) else away,
            home = if (listing) home?.copy(score = null) else home,
            startTimeMs = start,
            status = status,
            statusDetail = o.optStringOrNull("statusDetail"),
            venueName = o.optStringOrNull("venueName"),
            priority = o.optInt("priority", 0),
            broadcasts = parseBroadcasts(o.optJSONArray("broadcasts")),
            updatedAtMs = parseIsoUtcMs(o.optStringOrNull("updatedAt")) ?: 0L,
            channels = parseChannels(o.optJSONArray("channels")),
            fight = o.optJSONObject("fight")?.let(::parseFight),
            source = source,
            sourceNote = o.optStringOrNull("sourceNote")?.take(80),
            statusStale = o.optBoolean("statusStale", false),
            timeSource = o.optStringOrNull("timeSource")?.lowercase()?.take(MAX_TIME_SOURCE),
            // Only a real JSON true counts (the backend sends the field only when true).
            timeUncertain = o.opt("timeUncertain") == true,
            listedStartsMs = parseListedStarts(o.optJSONArray("listedStarts")),
            // Only an exact "kickoff" on a certain listing time counts; anything else keeps the "TV listing" label.
            kickoffVerified = o.optStringOrNull("startTimeKind") == SportsEvent.START_KIND_KICKOFF && o.opt("timeUncertain") != true,
        )
    }

    private const val MAX_TIME_SOURCE = 32
    private const val MAX_LISTED_STARTS = 8

    /** `listedStarts` (ISO instants): unparseable entries dropped; ascending, distinct, at most [MAX_LISTED_STARTS]. */
    internal fun parseListedStarts(arr: JSONArray?): List<Long> {
        if (arr == null) return emptyList()
        val out = java.util.TreeSet<Long>()
        for (i in 0 until minOf(arr.length(), MAX_LISTED_STARTS * 4)) {
            parseIsoUtcMs(arr.opt(i) as? String)?.let { out += it }
        }
        return out.take(MAX_LISTED_STARTS)
    }

    /** `fight: {bouts:[…]}` on fight cards. Malformed bouts are dropped individually; no bouts → null. */
    internal fun parseFight(o: JSONObject): SportsFight? {
        val arr = o.optJSONArray("bouts") ?: return null
        val bouts = ArrayList<SportsBout>(arr.length())
        for (i in 0 until arr.length()) {
            val b = arr.optJSONObject(i) ?: continue
            val fightersArr = b.optJSONArray("fighters") ?: continue
            val fighters = (0 until fightersArr.length()).mapNotNull { idx ->
                val f = fightersArr.optJSONObject(idx) ?: return@mapNotNull null
                val name = f.optStringOrNull("name") ?: return@mapNotNull null
                SportsFighter(
                    id = f.optStringOrNull("id"),
                    name = name,
                    shortName = f.optStringOrNull("shortName"),
                    record = f.optStringOrNull("record"),
                    country = f.optStringOrNull("country"),
                    flagUrl = f.optStringOrNull("flagUrl")?.takeIf { it.startsWith("https://") },
                )
            }
            if (fighters.size != 2) continue
            val winner = if (b.has("winner") && !b.isNull("winner")) b.optInt("winner", -1).takeIf { it == 0 || it == 1 } else null
            bouts += SportsBout(
                order = b.optInt("order", i + 1),
                weightClass = b.optStringOrNull("weightClass"),
                scheduledRounds = if (b.isNull("scheduledRounds")) null else b.optInt("scheduledRounds", 0).takeIf { it > 0 },
                startTimeMs = parseIsoUtcMs(b.optStringOrNull("startTime")),
                status = SportsEventStatus.parse(b.optStringOrNull("status")),
                round = if (b.isNull("round")) null else b.optInt("round", 0).takeIf { it > 0 },
                clock = b.optStringOrNull("clock"),
                mainEvent = b.optBoolean("mainEvent", false),
                fighters = fighters,
                winner = winner,
                method = b.optStringOrNull("method"),
            )
        }
        return if (bouts.isEmpty()) null else SportsFight(bouts.sortedBy { it.order })
    }

    internal fun parseTeam(o: JSONObject): SportsTeam? {
        val name = o.optStringOrNull("name") ?: o.optStringOrNull("shortName") ?: return null
        val art = o.optJSONObject("art")
        return SportsTeam(
            id = o.optStringOrNull("id"),
            name = name,
            shortName = o.optStringOrNull("shortName"),
            abbreviation = o.optStringOrNull("abbreviation"),
            logoUrl = o.optStringOrNull("logoUrl")?.takeIf { it.startsWith("https://") || it.startsWith("http://") },
            // Scores are strings; tolerate a numeric score from a future API version.
            score = when (val s = o.opt("score")) {
                null, JSONObject.NULL -> null
                is Number -> s.toString()
                else -> s.toString().trim().takeIf { it.isNotEmpty() && it != "null" }
            },
            // Optional fallback hints (artwork design 4.2; absent from today's backend): validated, else ignored.
            paletteIndex = art?.opt("palette")?.let { it as? Int }?.takeIf { it in 0 until SportsArtworkStyle.PALETTE_SIZE },
            artAbbreviation = art?.optStringOrNull("abbr")?.take(4),
            logoApproved = logoApproved(o),
        )
    }

    /**
     * The backend's artwork approval hint (planned; absent today → false → badge only): `logoApproved: true` (a real
     * JSON boolean, nothing else) or `art.source: "approved"`. Anything else (ESPN links, missing, malformed) is not.
     */
    internal fun logoApproved(o: JSONObject): Boolean =
        (o.opt("logoApproved") as? Boolean) == true ||
            o.optJSONObject("art")?.optStringOrNull("source")?.trim()?.equals(ART_SOURCE_APPROVED, ignoreCase = true) == true

    const val ART_SOURCE_APPROVED = "approved"

    /** `GET /sports/teams` → the team directory entries (league id required; logo URL exactly as served). */
    fun parseTeamsPage(body: String): List<SportsDirectoryTeam>? = runCatching {
        val arr = JSONObject(body).optJSONArray("teams") ?: return null
        val out = ArrayList<SportsDirectoryTeam>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val leagueId = o.optStringOrNull("leagueId") ?: continue
            val team = parseTeam(o) ?: continue
            out += SportsDirectoryTeam(leagueId, team.copy(score = null))
        }
        out
    }.getOrNull()

    private fun parseBroadcasts(arr: JSONArray?): List<SportsBroadcast> {
        if (arr == null) return emptyList()
        val out = ArrayList<SportsBroadcast>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optStringOrNull("name") ?: continue
            out += SportsBroadcast(
                name = name,
                type = o.optStringOrNull("type") ?: "TV",
                market = o.optStringOrNull("market") ?: "NATIONAL",
                networkKey = o.optStringOrNull("networkKey"),
            )
        }
        return out
    }

    /** Backend order is the ranking — preserved exactly (primary feeds first, 4K/UHD alternates after). */
    internal fun parseChannels(arr: JSONArray?): List<SportsChannelRef> {
        if (arr == null) return emptyList()
        val out = ArrayList<SportsChannelRef>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val channelId = o.optStringOrNull("channelId") ?: continue
            val remoteId = o.optStringOrNull("remoteId") ?: continue
            val name = o.optStringOrNull("name") ?: continue
            out += SportsChannelRef(
                channelId = channelId,
                remoteId = remoteId,
                epgChannelId = o.optStringOrNull("epgChannelId"),
                name = name,
                category = o.optStringOrNull("category"),
                logoUrl = o.optStringOrNull("logoUrl"),
                networkKey = o.optStringOrNull("networkKey"),
                confidence = o.optInt("confidence", 0),
                reason = o.optStringOrNull("reason") ?: "",
            )
        }
        return out
    }

    private fun JSONArray?.strings(): List<String> {
        if (this == null) return emptyList()
        val out = ArrayList<String>(length())
        for (i in 0 until length()) {
            val v = opt(i)
            if (v is String && v.isNotBlank()) out += v
        }
        return out
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }
    }

    private val ISO = Regex("""^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2})(?:\.(\d{1,9}))?)?(Z|[+-]\d{2}:?\d{2})$""")

    /**
     * ISO-8601 instant → epoch millis, without java.time (minSdk 24, no desugaring). Accepts the API's
     * `…Z` forms with or without milliseconds, plus explicit offsets. Null when unparseable.
     */
    fun parseIsoUtcMs(raw: String?): Long? {
        val m = ISO.matchEntire(raw?.trim() ?: return null) ?: return null
        val (y, mo, d, h, mi) = m.destructured.toList().take(5).map { it.toInt() }
        val s = m.groupValues[6].ifEmpty { "0" }.toInt()
        val frac = m.groupValues[7]
        val millis = if (frac.isEmpty()) 0 else frac.padEnd(3, '0').take(3).toInt()
        if (mo !in 1..12 || d !in 1..31 || h > 23 || mi > 59 || s > 60) return null
        val days = daysFromCivil(y, mo, d)
        var ms = (((days * 24 + h) * 60 + mi) * 60 + s) * 1000L + millis
        val zone = m.groupValues[8]
        if (zone != "Z") {
            val sign = if (zone.startsWith("-")) -1 else 1
            val digits = zone.drop(1).replace(":", "")
            val offsetMin = digits.take(2).toInt() * 60 + digits.drop(2).toInt()
            ms -= sign * offsetMin * 60_000L
        }
        return ms
    }

    /** Days since 1970-01-01 for a proleptic Gregorian date (Howard Hinnant's algorithm). */
    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = (if (month <= 2) year - 1 else year).toLong()
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val mp = (month + 9) % 12
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097 + doe - 719468
    }
}
