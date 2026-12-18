package tv.own.owntv.features.askai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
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
 * Where every Ask AI card comes from (D1: device-side discovery). Each method returns only titles of the active
 * profile's playlists that its rules allow; a failed read returns nothing (fail closed), never unchecked rows.
 */
interface AskAiCatalog {
    /** Null when there is no active profile or its rules cannot be read. */
    suspend fun scope(): AskAiScope?

    /** The assistant's proposals, kept only when this customer has them (exact title, year within one). */
    suspend fun findSuggested(suggested: List<SuggestedTitle>, types: Set<AskAiMediaType>, limit: Int): List<AskAiCard>

    /** An ordinary title/channel search, exact title first. */
    suspend fun search(query: String, types: Set<AskAiMediaType>, limit: Int): List<AskAiCard>

    /** Titles added to the catalog within [window] (catalog-addition date, not release date). */
    suspend fun recentlyAdded(window: RecentWindow, types: Set<AskAiMediaType>, nowMs: Long, limit: Int): List<AskAiCard>
}

/** Title normalization shared with the catalog's `titleSignature` (letters and digits, lower case). */
internal object AskAiTitles {
    fun signature(title: String): String = title.filter(Char::isLetterOrDigit).lowercase()

    /** Provider tags in front of a name ("ARG: ", "24/7: ", "US | ") are not part of what the customer asks for. */
    private val PREFIX = Regex("^\\s*[\\p{Lu}0-9/+]{1,6}\\s*[:|]\\s*")
    fun withoutPrefix(title: String): String = title.replaceFirst(PREFIX, "")

    /** FTS4 prefix query from a title, or null when nothing searchable remains. */
    fun ftsQuery(text: String): String? {
        val tokens = text.split(Regex("\\s+")).map { t -> t.filter(Char::isLetterOrDigit) }.filter { it.isNotEmpty() }
        return if (tokens.isEmpty()) null else tokens.joinToString(" ") { "$it*" }
    }

    /** Years agree when either is unknown or they differ by at most one (provider years are often off by one). */
    fun yearsAgree(a: Int?, b: Int?): Boolean = a == null || b == null || kotlin.math.abs(a - b) <= 1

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
) : AskAiCatalog {

    private val rulesReader = HomeContentRulesReader(customize, profileDao, categoryDao, sourceDao)

    private data class Ctx(
        val profileId: Long,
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
        if (pid == null || rules == null) null
        else Ctx(
            profileId = pid,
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

    private fun Ctx.card(c: ChannelEntity) = AskAiCard(
        key = AskAiTitles.channelKey(c), type = AskAiMediaType.LIVE, id = c.id,
        title = liveNames[CustomizeKeys.channel(c)] ?: c.name, posterUrl = c.logoUrl,
    )

    private fun wants(types: Set<AskAiMediaType>, t: AskAiMediaType) = types.isEmpty() || t in types

    override suspend fun findSuggested(suggested: List<SuggestedTitle>, types: Set<AskAiMediaType>, limit: Int): List<AskAiCard> {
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
                    .maxByOrNull { it.qualityRank }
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
                    .maxByOrNull { it.qualityRank }
                    ?.let { sr -> out.putIfAbsent("series:$sig", c.card(sr)) }
            }
        }
        return out.values.take(limit)
    }

    override suspend fun search(query: String, types: Set<AskAiMediaType>, limit: Int): List<AskAiCard> {
        val c = ctx() ?: return emptyList()
        val fts = AskAiTitles.ftsQuery(query) ?: return emptyList()
        val sig = AskAiTitles.signature(query)
        val found = mutableListOf<Pair<Int, AskAiCard>>() // (match quality, card): 0 exact, 1 starts with, 2 other
        fun quality(candidate: String): Int = listOf(candidate, AskAiTitles.withoutPrefix(candidate)).minOf { name ->
            val s = AskAiTitles.signature(name)
            when {
                s == sig -> 0
                s.startsWith(sig) -> 1
                else -> 2
            }
        }
        if (wants(types, AskAiMediaType.LIVE) && c.liveIds.isNotEmpty()) {
            channelDao.searchListDetailedFts(fts, c.liveIds, SEARCH_ROWS).map { it.channel }
                .filter { c.rules.allowsChannel(it) }
                .forEach { ch -> found += quality(ch.name) to c.card(ch) }
        }
        if (wants(types, AskAiMediaType.MOVIE) && c.movieIds.isNotEmpty()) {
            movieDao.searchListFts(fts, c.movieIds, SEARCH_ROWS)
                .filter { c.rules.allowsMovie(it) }
                .distinctBy { it.titleSignature.ifBlank { AskAiTitles.signature(it.name) } to (it.parsedYear ?: it.year) }
                .forEach { m -> found += quality(m.canonicalTitle.ifBlank { m.name }) to c.card(m) }
        }
        if (wants(types, AskAiMediaType.SERIES) && c.seriesIds.isNotEmpty()) {
            seriesDao.searchListFts(fts, c.seriesIds, SEARCH_ROWS)
                .filter { c.rules.allowsSeries(it) }
                .distinctBy { it.titleSignature.ifBlank { AskAiTitles.signature(it.name) } to (it.parsedYear ?: it.year) }
                .forEach { s -> found += quality(s.canonicalTitle.ifBlank { s.name }) to c.card(s) }
        }
        // Equal matches: a live channel first (a short name like "ESPN" is usually the channel), then the shortest name.
        return found.sortedWith(
            compareBy<Pair<Int, AskAiCard>>({ it.first }, { it.second.type.ordinal.let { o -> if (it.second.type == AskAiMediaType.LIVE) -1 else o } })
                .thenBy { AskAiTitles.signature(AskAiTitles.withoutPrefix(it.second.title)).length },
        ).map { it.second }.distinctBy { it.key }.take(limit)
    }

    override suspend fun recentlyAdded(window: RecentWindow, types: Set<AskAiMediaType>, nowMs: Long, limit: Int): List<AskAiCard> {
        val c = ctx() ?: return emptyList()
        val since = nowMs - window.days * DAY_MS
        val movies = if (!wants(types, AskAiMediaType.MOVIE) || c.movieIds.isEmpty()) emptyList()
        else pageNewest(since, limit, { it.addedAt }, { n, off -> movieDao.recentlyAdded(c.movieIds, n, off) }) { m ->
            c.rules.allowsMovieInDiscovery(m)
        }.distinctBy { it.titleSignature.ifBlank { AskAiTitles.signature(it.name) } }.map { c.card(it) }
        val series = if (!wants(types, AskAiMediaType.SERIES) || c.seriesIds.isEmpty()) emptyList()
        else pageNewest(since, limit, { it.addedAt }, { n, off -> seriesDao.recentlyAdded(c.seriesIds, n, off) }) { s ->
            c.rules.allowsSeriesInDiscovery(s)
        }.distinctBy { it.titleSignature.ifBlank { AskAiTitles.signature(it.name) } }.map { c.card(it) }
        return (movies + series).sortedByDescending { it.addedAt ?: 0L }.take(limit)
    }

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
        const val PAGE = 100
        const val MAX_SCAN = 2_000
        const val DAY_MS = 86_400_000L
    }
}
