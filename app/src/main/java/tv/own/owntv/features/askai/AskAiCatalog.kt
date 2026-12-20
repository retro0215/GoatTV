package tv.own.owntv.features.askai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import tv.own.owntv.core.catalog.ProviderCatalogMetadataParser
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.dao.existingProfileIdOrNull
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.diagnostics.SafeLog
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.repository.activeSourceIds
import tv.own.owntv.features.home.HomeContentRules
import tv.own.owntv.features.home.HomeContentRulesReader
import tv.own.owntv.features.settings.data.SettingsRepository

/** The active profile's view of the catalog, as Ask AI may use it. */
data class AskAiScope(
    val profileId: Long,
    val isKids: Boolean,
    val hasMovies: Boolean,
    val hasSeries: Boolean,
    val hasLive: Boolean,
) {
    val hasAny: Boolean get() = hasMovies || hasSeries || hasLive
}

/**
 * What the question says about which copy of a title to show. Duplicates of a film (a "4K:" copy beside the standard
 * one) collapse into one card: the standard 1080p copy unless the customer asked for 4K. The details page still
 * offers every version (the version picker); this only decides which copy the card opens.
 */
data class AskAiTitlePrefs(
    /** The question asks for 4K / UHD. */
    val want4k: Boolean = false,
    /** The question asks for the new / latest one: among equally good matches the most recent release comes first. */
    val newest: Boolean = false,
    /** The question asks for Dolby Vision (a 4K picture format): the 4K copy for the card, the DV version highlighted. */
    val wantDolbyVision: Boolean = false,
    /** A release year the question gives ("DeLorean 1981 documentary"): among equally good matches, that year first. */
    val year: Int? = null,
) {
    /** Which version Watch now highlights in the version picker. */
    val wish: VersionWish get() = when {
        wantDolbyVision -> VersionWish.DOLBY_VISION
        want4k -> VersionWish.UHD
        else -> VersionWish.STANDARD
    }

    companion object {
        private val UHD = Regex("""(?i)(?<![\p{L}\p{N}])(?:4k|uhd|ultra\s*hd|2160p?)(?![\p{L}\p{N}])""")
        private val NEWEST = Regex(
            """(?i)(?<!\p{L})(?:new|newest|newer|latest|recent|most\s+recent|nuev[oa]s?|nouveaux?|nouvelles?|derni[e\u00e8]re?s?|[u\u00fa]ltim[oa]s?|reciente|recentes?|novos?|novas?|neue[nrs]?|neueste[nrs]?)(?!\p{L})""",
        )

        private val DOLBY_VISION = Regex("""(?i)(?<![\p{L}\p{N}])(?:dolby\s*vision|vision\s*dolby|dv|dovi)(?![\p{L}\p{N}])""")

        /** Release years a question can name. */
        val YEARS = 1900..2099
        private val YEAR = Regex("""(?<!\p{N})(?:19|20)\d\d(?!\p{N})""")

        fun from(question: String): AskAiTitlePrefs {
            val dv = DOLBY_VISION.containsMatchIn(question)
            return AskAiTitlePrefs(
                want4k = dv || UHD.containsMatchIn(question),
                newest = NEWEST.containsMatchIn(question),
                wantDolbyVision = dv,
                year = YEAR.findAll(question).map { it.value.toInt() }.singleOrNull(),
            )
        }
    }
}

/**
 * Where every Ask AI card comes from (D1: device-side discovery). Each method returns only titles of the active
 * profile's playlists that its rules allow; a failed read returns nothing (fail closed), never unchecked rows.
 */
interface AskAiCatalog {
    /** Null when there is no active profile or its rules cannot be read. */
    suspend fun scope(): AskAiScope?

    /** The assistant's proposals, kept only when this customer has them (exact title, year within one). */
    suspend fun findSuggested(
        suggested: List<SuggestedTitle>,
        types: Set<AskAiMediaType>,
        limit: Int,
        prefs: AskAiTitlePrefs = AskAiTitlePrefs(),
    ): List<AskAiCard>

    /** An ordinary title/channel search, exact title first; one card per film or series (see [AskAiTitlePrefs]). */
    suspend fun search(query: String, types: Set<AskAiMediaType>, limit: Int, prefs: AskAiTitlePrefs = AskAiTitlePrefs()): List<AskAiCard>

    /**
     * Live channels by name: the profile's preferred region first (United States unless changed), or the country the
     * customer named ("UK ESPN", "Canadian TSN"); see [AskAiChannelOrder].
     */
    suspend fun searchChannels(query: String, limit: Int): List<AskAiCard> =
        search(query, setOf(AskAiMediaType.LIVE), limit)

    /** Titles added to the catalog within [window] (catalog-addition date, not release date). */
    suspend fun recentlyAdded(window: RecentWindow, types: Set<AskAiMediaType>, nowMs: Long, limit: Int): List<AskAiCard>
}

/** Title normalization shared with the catalog's `titleSignature` (letters and digits, lower case). */
internal object AskAiTitles {
    fun signature(title: String): String = title.filter(Char::isLetterOrDigit).lowercase()

    /** Provider tags in front of a name ("ARG: ", "24/7: ", "US | ") are not part of what the customer asks for. */
    private val PREFIX = Regex("^\\s*[\\p{Lu}0-9/+]{1,6}\\s*[:|]\\s*")
    fun withoutPrefix(title: String): String = title.replaceFirst(PREFIX, "")

    // Words that describe a title rather than name it ("DeLorean 1981 documentary", "Dune movie in 4K"), and years.
    private val DESCRIPTIVE = Regex(
        """(?i)(?<![\p{L}\p{N}])(?:movies?|films?|documentar(?:y|ies)|docuseries|docs?|series|tv\s+shows?|shows?|miniseries|episodes?|seasons?|version|in\s+4k|4k|uhd|hd|1080p|(?:19|20)\d\d)(?![\p{L}\p{N}])""",
    )
    private val SPACES = Regex("""\s+""")

    /**
     * The query with descriptive words and years taken out, for a second search when the first finds nothing; null
     * when nothing is left or nothing was taken out.
     */
    fun bareTitle(query: String): String? {
        val bare = DESCRIPTIVE.replace(query, " ").replace(SPACES, " ").trim()
        return bare.takeIf { it.isNotEmpty() && it != query.trim() && ftsQuery(it) != null }
    }

    /** FTS4 prefix query from a title, or null when nothing searchable remains. */
    fun ftsQuery(text: String): String? {
        val tokens = text.split(Regex("\\s+")).map { t -> t.filter(Char::isLetterOrDigit) }.filter { it.isNotEmpty() }
        return if (tokens.isEmpty()) null else tokens.joinToString(" ") { "$it*" }
    }

    /** Years agree when either is unknown or they differ by at most one (provider years are often off by one). */
    fun yearsAgree(a: Int?, b: Int?): Boolean = a == null || b == null || kotlin.math.abs(a - b) <= 1

    /**
     * Order of preference among copies of one title by their quality rank (ProviderCatalogMetadataParser: 0 unknown,
     * 1 SD, 2 HD, 3 FHD/1080p, 4 4K/UHD, 5 8K); lower is preferred. Standard: 1080p, then an untagged copy (usually the
     * provider's standard one), 720p, SD, and 4K/8K last (they start slowly on low-end boxes). Asked for 4K: 4K first.
     */
    fun versionOrder(qualityRank: Int, want4k: Boolean): Int = if (want4k) {
        when (qualityRank) { 4 -> 0; 5 -> 1; 3 -> 2; 0 -> 3; 2 -> 4; else -> 5 }
    } else {
        when (qualityRank) { 3 -> 0; 0 -> 1; 2 -> 2; 1 -> 3; 4 -> 4; else -> 5 }
    }

    /**
     * Groups copies of the same title and release (same signature, years within one or unknown) and keeps the
     * preferred copy of each group, in the order the groups were first seen.
     */
    fun <T> preferredCopies(rows: List<T>, signature: (T) -> String, year: (T) -> Int?, rank: (T) -> Int, want4k: Boolean): List<T> {
        val groups = mutableListOf<MutableList<T>>()
        for (row in rows) {
            val sig = signature(row)
            val group = groups.firstOrNull { g ->
                signature(g[0]) == sig && g.all { yearsAgree(year(it), year(row)) }
            }
            if (group != null) group += row else groups += mutableListOf(row)
        }
        return groups.map { g -> g.minWith(compareBy<T> { versionOrder(rank(it), want4k) }) }
    }

    /**
     * Search order: match quality (exact, starts with, other), then a live channel before titles (a short name like
     * "ESPN" is usually the channel) and the shortest name. For "the new …" the most recent release comes first among
     * the titles that are or start with the name ("the new Dune movie": Dune: Part Two 2024, then Dune 2021).
     */
    fun orderSearch(found: List<Pair<Int, AskAiCard>>, prefs: AskAiTitlePrefs, tieBreak: (AskAiCard) -> Int = { 0 }): List<AskAiCard> {
        var order = if (prefs.newest) {
            compareBy<Pair<Int, AskAiCard>> { if (it.first <= 1) 0 else 1 }
                .thenByDescending { it.second.year ?: Int.MIN_VALUE }
                .thenBy { it.first }
        } else {
            compareBy { it.first }
        }
        // A year the viewer gave: the title from that year (or one off, as providers list them) before the others.
        if (prefs.year != null) order = order.thenBy { if (it.second.year != null && yearsAgree(it.second.year, prefs.year)) 0 else 1 }
        order = order.thenBy { if (it.second.type == AskAiMediaType.LIVE) -1 else it.second.type.ordinal }
            .thenBy { tieBreak(it.second) }
            .thenBy { signature(withoutPrefix(it.second.title)).length }
        return found.sortedWith(order).map { it.second }
    }

    fun movieKey(m: MovieEntity) = "movie:${m.sourceId}:${m.remoteId ?: "id${m.id}"}"
    fun seriesKey(s: SeriesEntity) = "series:${s.sourceId}:${s.remoteId ?: "id${s.id}"}"
    fun channelKey(c: ChannelEntity) = "live:${c.sourceId}:${c.remoteId ?: "id${c.id}"}"
}

class RoomAskAiCatalog(
    private val settings: SettingsRepository,
    private val profileDao: ProfileDao,
    private val sourceDao: SourceDao,
    private val categoryDao: CategoryDao,
    private val movieDao: MovieDao,
    private val seriesDao: SeriesDao,
    private val channelDao: ChannelDao,
    private val customize: CustomizationStore,
    private val profiles: AskAiProfileStore = InMemoryAskAiProfileStore(),
) : AskAiCatalog {

    private val rulesReader = HomeContentRulesReader(customize, profileDao, categoryDao, sourceDao)

    private data class Ctx(
        val profileId: Long,
        val profile: AskAiProfileRef,
        val settings: AskAiProfileSettings,
        val rules: HomeContentRules,
        val movieIds: List<Long>,
        val seriesIds: List<Long>,
        val liveIds: List<Long>,
        val movieNames: Map<String, String>,
        val seriesNames: Map<String, String>,
        val liveNames: Map<String, String>,
    )

    /** Rules and playlists are re-read for every question, so a change a moment ago already counts. */
    private suspend fun ctx(): Ctx? = try {
        val pid = profileDao.existingProfileIdOrNull(settings.activeProfileId.first())
        val rules = pid?.let { rulesReader.forProfile(it) }
        val profile = pid?.let { profileDao.getById(it) }?.let { AskAiProfileRef(it.id, it.createdAt) }
        if (pid == null || rules == null || profile == null) null
        else Ctx(
            profileId = pid,
            profile = profile,
            settings = profiles.settings(profile),
            rules = rules,
            movieIds = activeSourceIds(settings, sourceDao, pid, MediaType.MOVIE),
            seriesIds = activeSourceIds(settings, sourceDao, pid, MediaType.SERIES),
            liveIds = activeSourceIds(settings, sourceDao, pid, MediaType.LIVE),
            movieNames = customize.observe(pid, MediaType.MOVIE).first().itemNames,
            seriesNames = customize.observe(pid, MediaType.SERIES).first().itemNames,
            liveNames = customize.observe(pid, MediaType.LIVE).first().itemNames,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SafeLog.w(TAG, "ask ai catalog scope unavailable; failing closed", e)
        null
    }

    override suspend fun scope(): AskAiScope? = ctx()?.let {
        AskAiScope(it.profileId, it.rules.isKids, it.movieIds.isNotEmpty(), it.seriesIds.isNotEmpty(), it.liveIds.isNotEmpty())
    }

    private fun Ctx.card(m: MovieEntity) = AskAiCard(
        key = AskAiTitles.movieKey(m), type = AskAiMediaType.MOVIE, id = m.id,
        title = movieNames[CustomizeKeys.movie(m)] ?: m.canonicalTitle.ifBlank { m.name },
        year = m.parsedYear ?: m.year, rating = m.rating?.takeIf { it > 0 }, posterUrl = m.posterUrl, addedAt = m.addedAt,
    )

    private fun Ctx.card(s: SeriesEntity) = AskAiCard(
        key = AskAiTitles.seriesKey(s), type = AskAiMediaType.SERIES, id = s.id,
        title = seriesNames[CustomizeKeys.series(s)] ?: s.canonicalTitle.ifBlank { s.name },
        year = s.parsedYear ?: s.year, rating = s.rating?.takeIf { it > 0 }, posterUrl = s.posterUrl, addedAt = s.addedAt,
        // XtreamSyncer stores `last_modified ?: added` for series (plan §9.1, milestone R separates them).
        addedIsUpdate = true,
    )

    private fun Ctx.card(c: ChannelEntity, region: String? = null, quality: String? = null) = AskAiCard(
        key = AskAiTitles.channelKey(c), type = AskAiMediaType.LIVE, id = c.id,
        title = liveNames[CustomizeKeys.channel(c)] ?: c.name, posterUrl = c.logoUrl, number = c.number?.takeIf { it > 0 },
        region = region, quality = quality,
    )

    /** Channels matching [query] that this profile may watch, with what [AskAiChannelOrder] sorts by. */
    private suspend fun liveRows(c: Ctx, query: String): List<AskAiChannelOrder.Row> {
        val fts = AskAiTitles.ftsQuery(query) ?: return emptyList()
        val sig = AskAiTitles.signature(query)
        if (sig.isEmpty() || c.liveIds.isEmpty()) return emptyList()
        return channelDao.searchListDetailedFts(fts, c.liveIds, LIVE_SEARCH_ROWS)
            .filter { c.rules.allowsChannel(it.channel) }
            .map { r ->
                val ch = r.channel
                val spoken = AskAiTitles.signature(AskAiChannelRegion.spokenName(c.liveNames[CustomizeKeys.channel(ch)] ?: ch.name))
                val match = listOf(spoken, AskAiTitles.signature(AskAiTitles.withoutPrefix(ch.name))).minOf { n ->
                    when {
                        n == sig -> 0
                        n.startsWith(sig) -> 1
                        else -> 2
                    }
                }
                val region = AskAiChannelRegion.of(ch.name, r.categoryName)
                val quality = AskAiChannelRegion.quality(ch.name, r.categoryName)
                AskAiChannelOrder.Row(c.card(ch, region, quality), match, region, quality, AskAiChannelRegion.kind(ch.name), spoken.length)
            }
    }

    override suspend fun searchChannels(query: String, limit: Int): List<AskAiCard> {
        val c = ctx() ?: return emptyList()
        val asked = AskAiChannelRegion.asked(query.trim())
        val whole = liveRows(c, query)
        // "France 24", "ESPN UK": a channel whose name is (or starts with) all of it wins over reading a country out of it.
        if (asked.region == null || asked.name == query.trim() || whole.any { it.match <= 1 }) {
            return AskAiChannelOrder.pick(whole, c.settings.region, limit)
        }
        val named = liveRows(c, asked.name)
        return if (named.isEmpty()) AskAiChannelOrder.pick(whole, c.settings.region, limit)
        else AskAiChannelOrder.pick(named, asked.region, limit)
    }

    private fun wants(types: Set<AskAiMediaType>, t: AskAiMediaType) = types.isEmpty() || t in types

    /**
     * Quality as the version picker labels it (VersionLabels): the stronger of the title's tag and its category's. A
     * "4KDV: …" copy in "4K Movies Dolby Vision" has no 4K tag the title parser knows, but its category says 4K.
     */
    private class Ranks(private val byCategory: Map<Long, Int>) {
        fun of(stored: Int, categoryId: Long?): Int = maxOf(stored, categoryId?.let { byCategory[it] } ?: 0)
    }

    private suspend fun ranks(categoryIds: Collection<Long?>): Ranks = Ranks(
        categoryIds.filterNotNull().distinct().associateWith { id ->
            categoryDao.getById(id)?.name?.takeIf { it.isNotBlank() }?.let(ProviderCatalogMetadataParser::extractQualityRank) ?: 0
        },
    )

    override suspend fun findSuggested(
        suggested: List<SuggestedTitle>,
        types: Set<AskAiMediaType>,
        limit: Int,
        prefs: AskAiTitlePrefs,
    ): List<AskAiCard> {
        val c = ctx() ?: return emptyList()
        val out = LinkedHashMap<String, AskAiCard>()
        for (s in suggested) {
            if (out.size >= limit) break
            val sig = AskAiTitles.signature(s.title)
            val fts = AskAiTitles.ftsQuery(s.title) ?: continue
            if (sig.isEmpty()) continue
            if (wants(types, AskAiMediaType.MOVIE) && c.movieIds.isNotEmpty()) {
                movieDao.searchListFts(fts, c.movieIds, SUGGEST_ROWS)
                    .filter { m ->
                        m.titleSignature.ifBlank { AskAiTitles.signature(m.name) } == sig &&
                            AskAiTitles.yearsAgree(s.year, m.parsedYear ?: m.year) &&
                            c.rules.allowsMovieInDiscovery(m)
                    }
                    .let { rows -> ranks(rows.map { it.categoryId }).let { r -> rows.minByOrNull { AskAiTitles.versionOrder(r.of(it.qualityRank, it.categoryId), prefs.want4k) } } }
                    ?.let { m -> out.putIfAbsent("movie:$sig", c.card(m)) }
            }
            if (out.size >= limit) break
            if (wants(types, AskAiMediaType.SERIES) && c.seriesIds.isNotEmpty()) {
                seriesDao.searchListFts(fts, c.seriesIds, SUGGEST_ROWS)
                    .filter { sr ->
                        sr.titleSignature.ifBlank { AskAiTitles.signature(sr.name) } == sig &&
                            AskAiTitles.yearsAgree(s.year, sr.parsedYear ?: sr.year) &&
                            c.rules.allowsSeriesInDiscovery(sr)
                    }
                    .let { rows -> ranks(rows.map { it.categoryId }).let { r -> rows.minByOrNull { AskAiTitles.versionOrder(r.of(it.qualityRank, it.categoryId), prefs.want4k) } } }
                    ?.let { sr -> out.putIfAbsent("series:$sig", c.card(sr)) }
            }
        }
        return out.values.take(limit)
    }

    override suspend fun search(query: String, types: Set<AskAiMediaType>, limit: Int, prefs: AskAiTitlePrefs): List<AskAiCard> {
        val c = ctx() ?: return emptyList()
        val fts = AskAiTitles.ftsQuery(query) ?: return emptyList()
        val sig = AskAiTitles.signature(query)
        val found = mutableListOf<Pair<Int, AskAiCard>>() // (match quality, card): 0 exact, 1 starts with, 2 other
        val movieSig = { m: MovieEntity -> m.titleSignature.ifBlank { AskAiTitles.signature(m.name) } }
        val seriesSig = { s: SeriesEntity -> s.titleSignature.ifBlank { AskAiTitles.signature(s.name) } }
        fun quality(candidate: String): Int = listOf(candidate, AskAiTitles.withoutPrefix(candidate)).minOf { name ->
            val s = AskAiTitles.signature(name)
            when {
                s == sig -> 0
                s.startsWith(sig) -> 1
                else -> 2
            }
        }
        val liveOrder = HashMap<String, Int>()
        if (wants(types, AskAiMediaType.LIVE) && c.liveIds.isNotEmpty()) {
            val rows = AskAiChannelOrder.sort(liveRows(c, query), c.settings.region)
            rows.forEachIndexed { i, r -> liveOrder[r.card.key] = i }
            rows.forEach { r -> found += r.match to r.card }
        }
        if (wants(types, AskAiMediaType.MOVIE) && c.movieIds.isNotEmpty()) {
            movieDao.searchListFts(fts, c.movieIds, SEARCH_ROWS)
                .filter { c.rules.allowsMovie(it) }
                .let { rows ->
                    val r = ranks(rows.map { it.categoryId })
                    AskAiTitles.preferredCopies(rows, movieSig, { it.parsedYear ?: it.year }, { r.of(it.qualityRank, it.categoryId) }, prefs.want4k)
                }
                .forEach { m -> found += quality(m.canonicalTitle.ifBlank { m.name }) to c.card(m) }
        }
        if (wants(types, AskAiMediaType.SERIES) && c.seriesIds.isNotEmpty()) {
            seriesDao.searchListFts(fts, c.seriesIds, SEARCH_ROWS)
                .filter { c.rules.allowsSeries(it) }
                .let { rows ->
                    val r = ranks(rows.map { it.categoryId })
                    AskAiTitles.preferredCopies(rows, seriesSig, { it.parsedYear ?: it.year }, { r.of(it.qualityRank, it.categoryId) }, prefs.want4k)
                }
                .forEach { s -> found += quality(s.canonicalTitle.ifBlank { s.name }) to c.card(s) }
        }
        return AskAiTitles.orderSearch(found, prefs) { liveOrder[it.key] ?: 0 }.distinctBy { it.key }.take(limit)
    }

    override suspend fun recentlyAdded(window: RecentWindow, types: Set<AskAiMediaType>, nowMs: Long, limit: Int): List<AskAiCard> {
        val c = ctx() ?: return emptyList()
        val since = nowMs - window.days * DAY_MS
        val movies = if (!wants(types, AskAiMediaType.MOVIE) || c.movieIds.isEmpty()) emptyList()
        else pageNewest(since, limit, { it.addedAt }, { n, off -> movieDao.recentlyAdded(c.movieIds, n, off) }) { m ->
            c.rules.allowsMovieInDiscovery(m)
        }.let { rows ->
            val r = ranks(rows.map { it.categoryId })
            standardCopies(rows, { it.titleSignature.ifBlank { AskAiTitles.signature(it.name) } }, { r.of(it.qualityRank, it.categoryId) })
        }.map { c.card(it) }
        val series = if (!wants(types, AskAiMediaType.SERIES) || c.seriesIds.isEmpty()) emptyList()
        else pageNewest(since, limit, { it.addedAt }, { n, off -> seriesDao.recentlyAdded(c.seriesIds, n, off) }) { s ->
            c.rules.allowsSeriesInDiscovery(s)
        }.let { rows ->
            val r = ranks(rows.map { it.categoryId })
            standardCopies(rows, { it.titleSignature.ifBlank { AskAiTitles.signature(it.name) } }, { r.of(it.qualityRank, it.categoryId) })
        }.map { c.card(it) }
        return (movies + series).sortedByDescending { it.addedAt ?: 0L }.take(limit)
    }

    /** One card per title among recent additions (newest first): its standard copy, as for any other answer. */
    private fun <T> standardCopies(rows: List<T>, signature: (T) -> String, rank: (T) -> Int): List<T> =
        rows.groupBy(signature).values.map { g -> g.minWith(compareBy<T> { AskAiTitles.versionOrder(rank(it), want4k = false) }) }

    /** Pages newest-first rows until they are older than [since] or [limit] allowed rows were found. */
    private suspend fun <T> pageNewest(
        since: Long,
        limit: Int,
        addedAt: (T) -> Long?,
        page: suspend (Int, Int) -> List<T>,
        allowed: (T) -> Boolean,
    ): List<T> {
        val out = mutableListOf<T>()
        var offset = 0
        while (out.size < limit && offset < MAX_SCAN) {
            val rows = page(PAGE, offset)
            if (rows.isEmpty()) break
            for (row in rows) {
                val t = addedAt(row) ?: return out // undated rows sort last: nothing newer follows
                if (t < since) return out
                if (allowed(row)) out += row
                if (out.size >= limit) return out
            }
            offset += rows.size
        }
        return out
    }

    private companion object {
        const val TAG = "AskAi"
        const val SUGGEST_ROWS = 50
        const val SEARCH_ROWS = 40
        // Channel names repeat across countries and event slots ("ESPN+ 1" … "ESPN+ 400"): read enough to reach the
        // preferred region's copy, which the name order alone may put far down.
        const val LIVE_SEARCH_ROWS = 600
        const val PAGE = 100
        const val MAX_SCAN = 2_000
        const val DAY_MS = 86_400_000L
    }
}
