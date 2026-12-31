package tv.own.owntv.features.sports.live

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * ESPN scoreboard → [NativeSportsMatch] (pure, unit-tested on saved responses). The status rules are a
 * port of the GoatTV Sports backend's ESPN adapter (`mapStatus`): `status.type.name` first (ESPN reports
 * STATUS_POSTPONED with state "post"), the coarse `state` only as a fallback. Team events only: exactly
 * one competition with two team competitors on opposite sides; anything else (fight cards, races) is
 * skipped. Scores only for live / final / delayed games.
 *
 * The output never leaves the device: it feeds [withStatusOverlay] (display only).
 */
internal object EspnScoreboard {
    private const val MAX_BODY_CHARS = 4_000_000
    private const val MAX_EVENTS = 1_000
    private const val MAX_TEXT = 120

    /** ESPN site-API path segment and query extras for a GoatTV league id (team leagues the layer maps). */
    data class LeaguePath(val leagueSlug: String, val sportPath: String, val groups: String?)

    private val PATHS = mapOf(
        "ncaaf" to LeaguePath("college-football", "football/college-football", "80"), // FBS
        "ncaab" to LeaguePath("mens-college-basketball", "basketball/mens-college-basketball", "50"), // Division I
        "nfl" to LeaguePath("nfl", "football/nfl", null),
        "nba" to LeaguePath("nba", "basketball/nba", null),
        "wnba" to LeaguePath("wnba", "basketball/wnba", null),
        "nhl" to LeaguePath("nhl", "hockey/nhl", null),
        "mlb" to LeaguePath("mlb", "baseball/mlb", null),
        // ESPN parity (owner 14 Dec 2026): UFC fight cards and the soccer competitions, as the backend asked them.
        "ufc" to LeaguePath("ufc", "mma/ufc", null),
    ) + NativeLeagueMap.SOCCER.mapValues { (_, code) -> LeaguePath(code, "soccer/$code", null) }

    fun pathFor(goatLeagueId: String): LeaguePath? = PATHS[goatLeagueId]

    val supportedLeagueIds: Set<String> get() = PATHS.keys

    internal const val BASE = "https://site.api.espn.com/apis/site/v2/sports/"
    private val ESPN_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")
    private val ESPN_ZONE: ZoneId = ZoneId.of("America/New_York")

    /**
     * Scoreboard URL for one league and ONE ESPN (US/Eastern) day. ESPN answers HTTP 400 ("Failed to get events
     * endpoint.") to date ranges (`dates=YYYYMMDD-YYYYMMDD`), so like the backend's ESPN client this asks day by day,
     * with only `dates` and the league's `groups`. Nothing about the user, the device or GoatTV is ever added.
     */
    fun url(path: LeaguePath, day: LocalDate): String {
        val groups = path.groups?.let { "&groups=$it" }.orEmpty()
        return BASE + path.sportPath + "/scoreboard?dates=" + ESPN_DAY.format(day) + groups
    }

    /** The ESPN (US/Eastern) calendar day containing [ms]. */
    fun espnDay(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(ESPN_ZONE).toLocalDate()

    /**
     * ESPN days the device asks for: yesterday, today and tomorrow (US/Eastern, DST-aware) that overlap
     * [fromMs, toMs], in request priority order: today first, then yesterday (late games / finals), then tomorrow; and
     * the day before yesterday last, only while [fromMs] reaches into it (completed games stay 24 h after they end, so a
     * late game two Eastern days ago is still listed for the first hours after midnight).
     */
    fun daysFor(fromMs: Long, toMs: Long, nowMs: Long): List<LocalDate> {
        val today = espnDay(nowMs)
        return listOf(today, today.minusDays(1), today.plusDays(1), today.minusDays(2)).filter { overlaps(it, fromMs, toMs) }
    }

    /** The ESPN (US/Eastern) day [d] overlaps [fromMs, toMs]. */
    fun overlaps(d: LocalDate, fromMs: Long, toMs: Long): Boolean {
        val start = d.atStartOfDay(ESPN_ZONE).toInstant().toEpochMilli()
        val end = d.plusDays(1).atStartOfDay(ESPN_ZONE).toInstant().toEpochMilli()
        return start <= toMs && end > fromMs
    }

    /**
     * One scoreboard answer: its games and, for a league that lists its events ([eventDaysOf]), the days of those events;
     * for a soccer competition, the match days of its day calendar ([matchDaysOf]; SOC-LOOKAHEAD-001).
     */
    data class Board(val matches: List<NativeSportsMatch>, val eventDays: List<LocalDate>? = null, val matchDays: List<LocalDate>? = null)

    /** Parses one scoreboard body; malformed input → empty list (never throws). */
    fun parse(body: String, path: LeaguePath, fetchedAtMs: Long): List<NativeSportsMatch> = parseBoard(body, path, fetchedAtMs).matches

    /** [parse], plus the league's event calendar when it has one (UFC cards). Never throws. */
    fun parseBoard(body: String, path: LeaguePath, fetchedAtMs: Long): Board {
        if (body.length > MAX_BODY_CHARS) return Board(emptyList())
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return Board(emptyList())
        runCatching { leagueLogoOf(root) }.getOrNull()?.let { url ->
            NativeLeagueMap.goatLeagueId(path.leagueSlug)?.let { SportsDeviceLeagueLogos.record(it, url) }
        }
        // Only a fight league lists its events as cards; every other calendar is ignored whatever its shape.
        val eventDays = if (path.sportPath.startsWith("mma/")) runCatching { eventDaysOf(root) }.getOrNull() else null
        // Only a soccer competition's day calendar is read as match days (upcoming fixtures, SOC-LOOKAHEAD-001).
        val matchDays = if (path.sportPath.startsWith("soccer/")) runCatching { matchDaysOf(root) }.getOrNull() else null
        val events = root.optJSONArray("events") ?: return Board(emptyList(), eventDays, matchDays)
        val out = ArrayList<NativeSportsMatch>()
        for (i in 0 until minOf(events.length(), MAX_EVENTS)) {
            val e = events.optJSONObject(i) ?: continue
            runCatching { match(e, path, fetchedAtMs) }.getOrNull()?.let(out::add)
        }
        return Board(out, eventDays, matchDays)
    }

    private const val MAX_CALENDAR = 400
    private const val MAX_EVENT_SPAN_MS = 2 * 24 * 3_600_000L

    /**
     * The ESPN days of a league's listed events: `leagues[0].calendar` when `calendarType` is "list" and every entry is
     * ONE event (`label`, `startDate`, `endDate` within two days, no nested `entries`), as ESPN's mma/ufc scoreboard
     * lists its cards ("UFC Fight Night: Rosas Jr. vs. Barcelos", startDate 2026-09-27T00:00Z -> 26 Sep US/Eastern).
     * Season / week calendars (NFL, college football, cups: entries with nested weeks or long spans) and day calendars
     * (plain dates) are not event lists: null. Sorted, distinct; null when there is no usable entry.
     */
    internal fun eventDaysOf(root: JSONObject): List<LocalDate>? {
        val league = root.optJSONArray("leagues")?.optJSONObject(0) ?: return null
        if (league.optString("calendarType") != "list") return null
        val calendar = league.optJSONArray("calendar") ?: return null
        val days = java.util.TreeSet<LocalDate>()
        for (i in 0 until minOf(calendar.length(), MAX_CALENDAR)) {
            // A season / week calendar (nested entries) is not a card list at all.
            val o = calendar.optJSONObject(i) ?: continue
            if (o.has("entries")) return null
            val start = parseTime(text(o, "startDate", 40)) ?: continue
            val end = parseTime(text(o, "endDate", 40)) ?: start
            // One odd entry (a multi-day series, a bad span) is skipped: it never costs the other cards their days.
            if (end - start !in 0..MAX_EVENT_SPAN_MS) continue
            days += espnDay(start)
        }
        return days.toList().takeIf { it.isNotEmpty() }
    }

    private const val MAX_MATCH_DAYS = 500
    private val CALENDAR_DAY = Regex("^\\d{4}-\\d{2}-\\d{2}T")

    /**
     * The match days of a soccer competition (SOC-LOOKAHEAD-001): `leagues[0].calendar` when `calendarType` is "day" and
     * the list names the days WITH matches (`calendarIsWhitelist` true; a missing flag counts as true, an explicit false
     * -- the days WITHOUT games, as MLB sends it -- is not a match-day list). Every entry is one ESPN day as an ISO
     * instant at that day's start ("2026-12-20T08:00Z", genuine eng.1 / por.1 / fifa.friendly captures in
     * sports/espn/backend): its date part is the `dates=` day ESPN answers for. Entries that are not such strings are
     * skipped. Season / stage calendars (`calendarType` "list": cups such as concacaf.champions) are not day lists: null.
     * Sorted, distinct; null when there is no usable entry.
     */
    internal fun matchDaysOf(root: JSONObject): List<LocalDate>? {
        val league = root.optJSONArray("leagues")?.optJSONObject(0) ?: return null
        if (league.optString("calendarType") != "day") return null
        if (league.opt("calendarIsWhitelist") == false) return null
        val calendar = league.optJSONArray("calendar") ?: return null
        val days = java.util.TreeSet<LocalDate>()
        for (i in 0 until minOf(calendar.length(), MAX_MATCH_DAYS)) {
            val raw = calendar.opt(i) as? String ?: continue
            if (raw.length > 40 || !CALENDAR_DAY.containsMatchIn(raw) || parseTime(raw) == null) continue
            runCatching { LocalDate.parse(raw.substring(0, 10)) }.getOrNull()?.let { days += it }
        }
        return days.toList().takeIf { it.isNotEmpty() }
    }

    /** Only ESPN's league-logo image host; anything else in `leagues[0].logos` is ignored. */
    internal const val LEAGUE_LOGO_HOST = "https://a.espncdn.com/"
    private const val MAX_LOGO_URL = 300

    /**
     * The league mark in the scoreboard's `leagues[0].logos[]` (`href`, `rel` ["full","default"] / ["full","dark"]): the
     * "dark" variant first (the Sports screen is dark), else "default", else the first one; only an https URL on
     * [LEAGUE_LOGO_HOST] (no whitespace / control characters). Null when there is none.
     */
    internal fun leagueLogoOf(root: JSONObject): String? {
        val logos = root.optJSONArray("leagues")?.optJSONObject(0)?.optJSONArray("logos") ?: return null
        val usable = (0 until minOf(logos.length(), 10)).mapNotNull { i ->
            val o = logos.optJSONObject(i) ?: return@mapNotNull null
            val href = text(o, "href", MAX_LOGO_URL)?.takeIf { it.startsWith(LEAGUE_LOGO_HOST) && it.none { c -> c.isWhitespace() || c.isISOControl() } }
                ?: return@mapNotNull null
            val rel = o.optJSONArray("rel")
            href to (0 until (rel?.length() ?: 0)).mapNotNull { rel!!.opt(it) as? String }
        }
        return (usable.firstOrNull { "dark" in it.second } ?: usable.firstOrNull { "default" in it.second } ?: usable.firstOrNull())?.first
    }

    private fun match(e: JSONObject, path: LeaguePath, fetchedAtMs: Long): NativeSportsMatch? {
        if (path.sportPath.startsWith("mma/")) return fightCard(e, path, fetchedAtMs)
        val id = text(e, "id", 64) ?: return null
        val competitions = e.optJSONArray("competitions") ?: return null
        if (competitions.length() != 1) return null
        val c = competitions.optJSONObject(0) ?: return null
        val start = parseTime(text(e, "date", 40)) ?: parseTime(text(c, "date", 40)) ?: return null
        val statusType = c.optJSONObject("status")?.optJSONObject("type") ?: e.optJSONObject("status")?.optJSONObject("type")
        val state = stateOf(statusType)
        val competitors = c.optJSONArray("competitors") ?: return null
        if (competitors.length() != 2) return null
        var home: Pair<String?, NativeCompetitor>? = null
        var away: Pair<String?, NativeCompetitor>? = null
        // A delay before the first play (STATUS_DELAYED / STATUS_RAIN_DELAY with ESPN state "pre") has no score yet: ESPN's
        // "0" placeholders are not shown as a 0-0 game.
        val scored = (state == NativeMatchState.IN || state == NativeMatchState.POST || state == NativeMatchState.DELAYED) &&
            statusType?.optString("state") != "pre"
        for (k in 0 until 2) {
            val o = competitors.optJSONObject(k) ?: return null
            val type = text(o, "type", 20)
            if (type != null && type != "team") return null
            val team = o.optJSONObject("team") ?: return null
            val name = text(team, "displayName", MAX_TEXT) ?: text(team, "name", MAX_TEXT) ?: return null
            val competitor = NativeCompetitor(
                displayName = name,
                shortDisplayName = text(team, "shortDisplayName", MAX_TEXT) ?: text(team, "name", MAX_TEXT),
                abbreviation = text(team, "abbreviation", 16),
                score = if (scored) text(o, "score", 12) else null,
                record = recordOf(o.optJSONArray("records")),
                lineScores = if (scored) lineScoresOf(o.optJSONArray("linescores")) else emptyList(),
                logoUrl = teamLogoOf(team),
                probables = probablesOf(o.optJSONArray("probables")),
            )
            val side = text(team, "id", 32) to competitor
            when (text(o, "homeAway", 8)) {
                "home" -> home = side
                "away" -> away = side
                else -> return null
            }
        }
        val h = home ?: return null
        val a = away ?: return null
        if (h.first != null && h.first == a.first) return null
        return NativeSportsMatch(
            providerEventId = id,
            leagueSlug = path.leagueSlug,
            startTimeMs = start,
            state = state,
            detail = detailOf(statusType, state),
            home = h.second,
            away = a.second,
            updatedAtMs = fetchedAtMs,
            broadcasts = broadcastsOf(c),
            venue = c.optJSONObject("venue")?.let { text(it, "fullName", MAX_TEXT) }?.takeIf { !CONTROL.containsMatchIn(it) },
            title = noteOf(c),
        )
    }

    /**
     * A UFC card (one competition per bout) → a match carrying [NativeSportsMatch.fight], a port of the backend's
     * `mapEvent` + `mapBouts` / `mapFighter` (sports-service espn.ts): the card's own status (event.status), the card name
     * as the title, bouts in provider order (placeholder "TBA" bouts skipped), weight class, scheduled rounds, round and
     * clock once started, main event (`status.featured`, else the last bout), winner and method once final, fighters with
     * record, country and flag (a.espncdn.com only; ESPN's blank stand-in flag means none). No bouts → null.
     */
    private fun fightCard(e: JSONObject, path: LeaguePath, fetchedAtMs: Long): NativeSportsMatch? {
        val id = text(e, "id", 64) ?: return null
        val competitions = e.optJSONArray("competitions") ?: return null
        val comps = (0 until minOf(competitions.length(), MAX_BOUTS)).mapNotNull { competitions.optJSONObject(it) }
        val start = parseTime(text(e, "date", 40)) ?: comps.firstOrNull()?.let { parseTime(text(it, "date", 40)) } ?: return null
        val statusType = e.optJSONObject("status")?.optJSONObject("type") ?: comps.firstOrNull()?.optJSONObject("status")?.optJSONObject("type")
        val state = stateOf(statusType)
        val bouts = ArrayList<SportsBout>()
        var lastKept = false
        comps.forEachIndexed { i, c ->
            val bout = boutOf(c, bouts.size + 1) ?: return@forEachIndexed
            if (i == comps.size - 1) lastKept = true
            bouts += bout
        }
        if (bouts.isEmpty()) return null
        val fight = if (lastKept && bouts.none { it.mainEvent }) SportsFight(bouts.dropLast(1) + bouts.last().copy(mainEvent = true)) else SportsFight(bouts)
        val blank = NativeCompetitor("", null, null, null)
        return NativeSportsMatch(
            providerEventId = id,
            leagueSlug = path.leagueSlug,
            startTimeMs = start,
            state = state,
            detail = detailOf(statusType, state),
            home = blank,
            away = blank,
            updatedAtMs = fetchedAtMs,
            broadcasts = comps.flatMap { broadcastsOf(it) }.distinctBy { it.name.lowercase() + "|" + it.market }.take(NativeSportsMatch.MAX_BROADCASTS),
            venue = comps.firstOrNull()?.optJSONObject("venue")?.let { text(it, "fullName", MAX_TEXT) },
            title = (text(e, "name", 160) ?: text(e, "shortName", 160))?.takeIf { !CONTROL.containsMatchIn(it) },
            fight = fight,
        )
    }

    private fun boutOf(c: JSONObject, order: Int): SportsBout? {
        val arr = c.optJSONArray("competitors") ?: return null
        if (arr.length() != 2) return null
        val competitors = (0 until 2).mapNotNull { arr.optJSONObject(it) }.sortedBy { it.optInt("order", 0) }
        if (competitors.size != 2) return null
        val fighters = competitors.map { fighterOf(it) ?: return null }
        if (competitors[0].optString("id") == competitors[1].optString("id")) return null // the same athlete twice
        if (fighters.any { isPlaceholderFighter(it.name) }) return null
        val st = c.optJSONObject("status")
        val boutState = SportsStatusOverlay.statusOf(stateOf(st?.optJSONObject("type")))
        val started = boutState == SportsEventStatus.LIVE || boutState == SportsEventStatus.FINAL || boutState == SportsEventStatus.DELAYED
        val round = st?.optInt("period", 0) ?: 0
        val winner = competitors.indexOfFirst { it.optBoolean("winner", false) }
        val periods = c.optJSONObject("format")?.optJSONObject("regulation")?.optInt("periods", 0) ?: 0
        val details = c.optJSONArray("details")
        val texts = (0 until (details?.length() ?: 0)).mapNotNull { details!!.optJSONObject(it)?.optJSONObject("type")?.let { t -> text(t, "text", 80) } }
        return SportsBout(
            order = order,
            weightClass = c.optJSONObject("type")?.let { text(it, "abbreviation", 40) },
            scheduledRounds = periods.takeIf { it > 0 },
            startTimeMs = parseTime(text(c, "date", 40)),
            status = boutState,
            round = if (started && round > 0) round else null,
            clock = if (started) st?.let { text(it, "displayClock", 8) } else null,
            mainEvent = st?.optBoolean("featured", false) == true,
            fighters = fighters,
            winner = if (boutState == SportsEventStatus.FINAL && (winner == 0 || winner == 1)) winner else null,
            method = if (boutState == SportsEventStatus.FINAL) fightMethod(texts) else null,
        )
    }

    private fun fighterOf(c: JSONObject): SportsFighter? {
        val athlete = c.optJSONObject("athlete") ?: return null
        val id = text(c, "id", 32)?.takeIf { ATHLETE_ID.matches(it) } ?: return null
        val name = text(athlete, "displayName", 80) ?: text(athlete, "fullName", 80) ?: return null
        val flag = athlete.optJSONObject("flag")
        val rel = flag?.optJSONArray("rel")
        val href = flag?.let { text(it, "href", MAX_LOGO_URL) }
        val blankFlag = (0 until (rel?.length() ?: 0)).any { rel!!.opt(it) == "default-flag" } || href?.endsWith("/blank.png", ignoreCase = true) == true
        val country = flag?.let { text(it, "alt", 40) }
        return SportsFighter(
            id = null, // GoatTV fighter ids come only from the backend; the badge colour falls back to the name
            name = name,
            shortName = text(athlete, "shortName", 60),
            record = recordOf(c.optJSONArray("records")),
            country = if (blankFlag || country.equals("default", ignoreCase = true)) null else country,
            flagUrl = if (blankFlag) null else href?.takeIf { it.startsWith(LEAGUE_LOGO_HOST) && it.none { ch -> ch.isWhitespace() || ch.isISOControl() } },
        )
    }

    /** Backend `fightMethod`: only the codes seen in real answers ("Unofficial Winner Kotko" → "KO/TKO"); never a guess. */
    internal fun fightMethod(texts: List<String>): String? {
        for (t in texts) {
            val m = UNOFFICIAL_WINNER.find(t.trim()) ?: continue
            val code = m.groupValues[1].trim().lowercase()
            return when {
                code == "kotko" -> "KO/TKO"
                code.startsWith("submission") -> "Submission"
                code.startsWith("decision") -> "Decision"
                else -> null
            }
        }
        return null
    }

    /** Backend `isPlaceholderFighterName`: "TBA", "Opponent TBA" … (whole name only). */
    internal fun isPlaceholderFighter(name: String): Boolean {
        val n = name.lowercase().replace(NON_ALNUM, " ").trim().removePrefix("opponent ").trim()
        return n in PLACEHOLDER_NAMES
    }

    private const val MAX_BOUTS = 30
    private val ATHLETE_ID = Regex("^\\d{1,20}$")
    private val UNOFFICIAL_WINNER = Regex("^Unofficial Winner\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val NON_ALNUM = Regex("[^a-z0-9]+")
    private val PLACEHOLDER_NAMES = setOf("tbd", "tba", "tbc", "to be determined", "to be announced", "to be confirmed")

    /** The first `notes[].headline` ("College Football Playoff Semifinal at the Orange Bowl", "NLWC - Game 2"). */
    internal fun noteOf(c: JSONObject): String? {
        val notes = c.optJSONArray("notes") ?: return null
        for (i in 0 until minOf(notes.length(), 5)) {
            val h = notes.optJSONObject(i)?.let { text(it, "headline", MAX_TEXT) } ?: continue
            if (!CONTROL.containsMatchIn(h)) return h
        }
        return null
    }

    /** ESPN's team logo: `team.logo`, else `team.logos[0].href`; https://a.espncdn.com/ only (like the league logo). */
    internal fun teamLogoOf(team: JSONObject): String? {
        val raw = text(team, "logo", MAX_LOGO_URL) ?: team.optJSONArray("logos")?.optJSONObject(0)?.let { text(it, "href", MAX_LOGO_URL) }
        return raw?.takeIf { it.startsWith(LEAGUE_LOGO_HOST) && it.none { c -> c.isWhitespace() || c.isISOControl() } }
    }

    /**
     * Same rule as the backend's ESPN adapter (`mapBroadcasts`): `geoBroadcasts` (media short name + market),
     * radio skipped; without geoBroadcasts the flat `broadcasts[].names` with their market. Deduplicated,
     * at most [NativeSportsMatch.MAX_BROADCASTS]. Empty is valid.
     */
    internal fun broadcastsOf(c: JSONObject): List<NativeBroadcast> {
        val out = ArrayList<NativeBroadcast>()
        fun add(name: String?, market: String?) {
            val n = name?.replace(WHITESPACE, " ")?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_BROADCAST_NAME } ?: return
            if (CONTROL.containsMatchIn(n)) return
            if (out.none { it.name.equals(n, ignoreCase = true) && it.market == market }) out += NativeBroadcast(n, market)
        }
        val geo = c.optJSONArray("geoBroadcasts")
        if (geo != null && geo.length() > 0) {
            for (i in 0 until geo.length()) {
                val g = geo.optJSONObject(i) ?: continue
                if (g.optJSONObject("type")?.let { text(it, "shortName", 20) }.equals("radio", ignoreCase = true)) continue
                add(g.optJSONObject("media")?.let { text(it, "shortName", MAX_BROADCAST_NAME) },
                    marketOf(g.optJSONObject("market")?.let { text(it, "type", 20) }))
            }
        } else {
            val flat = c.optJSONArray("broadcasts")
            for (i in 0 until (flat?.length() ?: 0)) {
                val b = flat!!.optJSONObject(i) ?: continue
                val market = marketOf(b.optJSONObject("market")?.let { text(it, "type", 20) } ?: text(b, "market", 20))
                val names = b.optJSONArray("names") ?: continue
                for (k in 0 until names.length()) add(names.opt(k) as? String, market)
            }
        }
        return out.take(NativeSportsMatch.MAX_BROADCASTS)
    }

    private fun marketOf(raw: String?): String? = when (raw?.lowercase()) {
        "national" -> "N"
        "home" -> "H"
        "away" -> "A"
        "regional" -> "R"
        else -> null
    }

    internal fun stateOf(t: JSONObject?): NativeMatchState {
        val name = t?.optString("name").orEmpty().uppercase()
        return when {
            name in POSTPONED -> NativeMatchState.POSTPONED
            name in CANCELED -> NativeMatchState.CANCELED
            name in DELAYED -> NativeMatchState.DELAYED
            name in FINAL -> NativeMatchState.POST
            name in LIVE -> NativeMatchState.IN
            name == "STATUS_SCHEDULED" -> NativeMatchState.PRE
            else -> when (t?.optString("state")) {
                "in" -> NativeMatchState.IN
                "post" -> if (t.has("completed") && !t.optBoolean("completed")) NativeMatchState.DELAYED else NativeMatchState.POST
                else -> NativeMatchState.PRE
            }
        }
    }

    /** Scheduled: only "TBD" (clients format times themselves); otherwise ESPN's short status ("Q3 4:12"). */
    private fun detailOf(t: JSONObject?, state: NativeMatchState): String? {
        if (t == null) return null
        if (state == NativeMatchState.PRE) {
            val both = text(t, "detail", MAX_TEXT).orEmpty() + " " + text(t, "shortDetail", MAX_TEXT).orEmpty()
            return if (TBD.containsMatchIn(both)) "TBD" else null
        }
        return text(t, "shortDetail", 60) ?: text(t, "detail", 60) ?: text(t, "description", 60)
    }

    private fun parseTime(raw: String?): Long? =
        raw?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }

    private val RECORD = Regex("^\\d{1,3}(-\\d{1,3}){1,2}$")
    private val PERIOD_SCORE = Regex("^\\d{1,3}$")

    /** The overall ("total") record, e.g. "15-8" or "17-10-1"; anything else is not shown. */
    internal fun recordOf(records: JSONArray?): String? {
        if (records == null) return null
        val all = (0 until records.length()).mapNotNull { records.optJSONObject(it) }
        val total = all.firstOrNull { text(it, "type", 16) == "total" } ?: all.firstOrNull { text(it, "name", 16) == "overall" } ?: return null
        return text(total, "summary", 12)?.takeIf { RECORD.matches(it) }
    }

    /**
     * `competitors[].probables[]`: role (`displayName`), player (`athlete.displayName` / `fullName`) and the stated stat
     * line (`record`, "(0-0, 1.29)" shown without its brackets). At most [MAX_PROBABLES]; names only, never ids or URLs.
     */
    internal fun probablesOf(list: JSONArray?): List<NativeProbable> {
        if (list == null) return emptyList()
        return (0 until list.length()).mapNotNull { i ->
            val p = list.optJSONObject(i) ?: return@mapNotNull null
            val athlete = p.optJSONObject("athlete") ?: return@mapNotNull null
            val name = (text(athlete, "displayName", MAX_TEXT) ?: text(athlete, "fullName", MAX_TEXT))
                ?.takeIf { !CONTROL.containsMatchIn(it) } ?: return@mapNotNull null
            val label = text(p, "displayName", 40) ?: return@mapNotNull null
            val stat = text(p, "record", 24)?.removePrefix("(")?.removeSuffix(")")?.trim()?.takeIf { it.isNotEmpty() && !CONTROL.containsMatchIn(it) }
            NativeProbable(label, name, stat)
        }.take(MAX_PROBABLES)
    }

    private const val MAX_PROBABLES = 2

    /** Period scores in order; a period without a plain number (not played yet, "X") is null. At most 12. */
    internal fun lineScoresOf(lines: JSONArray?): List<String?> {
        if (lines == null) return emptyList()
        return (0 until minOf(lines.length(), MAX_PERIODS)).map { i ->
            val l = lines.optJSONObject(i)
            l?.let { text(it, "displayValue", 4) ?: (it.opt("value") as? Number)?.toDouble()?.takeIf { v -> v >= 0 && v == Math.floor(v) }?.toLong()?.toString() }
                ?.takeIf { PERIOD_SCORE.matches(it) }
        }
    }

    private const val MAX_PERIODS = 12

    private fun text(o: JSONObject, key: String, max: Int): String? {
        if (!o.has(key) || o.isNull(key)) return null
        val v = o.opt(key)
        val s = when (v) {
            is String -> v
            is Number -> v.toString()
            else -> return null
        }.trim()
        return s.takeIf { it.isNotEmpty() && it.length <= max }
    }

    private val TBD = Regex("\\bTBD\\b", RegexOption.IGNORE_CASE)
    private const val MAX_BROADCAST_NAME = 64
    private val WHITESPACE = Regex("\\s+")
    private val CONTROL = Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u2028\\u2029]")
    private val LIVE = setOf(
        "STATUS_IN_PROGRESS", "STATUS_HALFTIME", "STATUS_END_PERIOD", "STATUS_FIRST_HALF", "STATUS_SECOND_HALF",
        "STATUS_OVERTIME", "STATUS_SHOOTOUT", "STATUS_END_OF_EXTRATIME", "STATUS_EXTRA_TIME_HALF_TIME",
        "STATUS_PENALTY_SHOOTOUT", "STATUS_END_OF_REGULATION", "STATUS_END_OF_ROUND",
    )
    private val FINAL = setOf(
        "STATUS_FINAL", "STATUS_FINAL_OT", "STATUS_FULL_TIME", "STATUS_FINAL_PEN", "STATUS_FINAL_AET",
        "STATUS_FORFEIT", "STATUS_RETIRED",
    )
    private val DELAYED = setOf("STATUS_DELAYED", "STATUS_RAIN_DELAY", "STATUS_SUSPENDED")
    private val POSTPONED = setOf("STATUS_POSTPONED")
    private val CANCELED = setOf("STATUS_CANCELED", "STATUS_CANCELLED", "STATUS_ABANDONED")

}
