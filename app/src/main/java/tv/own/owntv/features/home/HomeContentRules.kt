package tv.own.owntv.features.home

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import tv.own.owntv.core.content.AdultCategoryClassifier
import tv.own.owntv.core.content.AdultContentPolicy
import tv.own.owntv.core.content.LiveChannelAccess
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * BUG-018: what one profile may see on Home, for every rail, built in one place.
 *
 * Before, Home computed the profile's hidden titles and hidden categories (Kids-restricted categories
 * included) but applied them only to Continue Watching, the hero, Trending and the live rows; the Top 10
 * and Recently Added rails ignored them, so a hidden title, a hidden category — or, on a Kids profile, an
 * adult category — still showed there. Every rail now asks these rules.
 *
 * The rules are Live TV's ([LiveChannelAccess]) and Movies/Series' own: a title is refused when the profile
 * hid it, when it sits in a category the profile hid, or — on a Kids profile — when its category is adult
 * ([AdultCategoryClassifier]) or cannot be classified because it is not among the profile's playlists'
 * categories (fail closed, as Live TV does). A title with no category stays allowed, as in Movies and Series.
 * The discovery rails (Top 10, Recently Added, Trending) also leave out adult categories for every profile,
 * as they did before; the history rails keep a non-Kids profile's adult titles, which it may watch.
 *
 * Read-only: nothing here deletes or changes favorites, history or provider content.
 */
internal data class HomeContentRules(
    val profileId: Long,
    val isKids: Boolean,
    val live: LiveChannelAccess,
    val movie: Vod,
    val series: Vod,
) {
    internal data class Vod(
        val isKids: Boolean,
        val hiddenItemKeys: Set<String>,
        val hiddenCategoryIds: Set<Long>,
        val adultCategoryIds: Set<Long>,
        val knownCategoryIds: Set<Long>,
    ) {
        fun allows(itemKey: String, categoryId: Long?): Boolean {
            if (itemKey in hiddenItemKeys) return false
            val category = categoryId ?: return true
            if (category in hiddenCategoryIds) return false
            if (isKids && category !in knownCategoryIds) return false
            return true
        }

        fun allowsInDiscovery(itemKey: String, categoryId: Long?): Boolean =
            allows(itemKey, categoryId) && !AdultContentPolicy.isAdultContent(categoryId, adultCategoryIds)

        companion object {
            fun of(isKids: Boolean, categories: List<CategoryEntity>, customizations: SectionCustomizations) = Vod(
                isKids = isKids,
                hiddenItemKeys = customizations.hiddenItems.keys,
                hiddenCategoryIds = AdultCategoryClassifier.hiddenCategoryIds(categories, customizations.hiddenCategories, isKids),
                adultCategoryIds = AdultContentPolicy.adultCategoryIds(categories),
                knownCategoryIds = categories.mapTo(hashSetOf()) { it.id },
            )
        }
    }

    /** History rails, the hero, playback and details: hidden and Kids rules. */
    fun allowsMovie(movie: MovieEntity): Boolean = this.movie.allows(CustomizeKeys.movie(movie), movie.categoryId)
    fun allowsSeries(series: SeriesEntity): Boolean = this.series.allows(CustomizeKeys.series(series), series.categoryId)
    fun allowsChannel(channel: ChannelEntity): Boolean = live.allows(channel)

    /** The discovery rails: the same rules, and no adult categories for any profile. */
    fun allowsMovieInDiscovery(movie: MovieEntity): Boolean =
        this.movie.allowsInDiscovery(CustomizeKeys.movie(movie), movie.categoryId)
    fun allowsSeriesInDiscovery(series: SeriesEntity): Boolean =
        this.series.allowsInDiscovery(CustomizeKeys.series(series), series.categoryId)

    companion object {
        fun of(
            profileId: Long,
            isKids: Boolean,
            liveCategories: List<CategoryEntity>,
            movieCategories: List<CategoryEntity>,
            seriesCategories: List<CategoryEntity>,
            live: SectionCustomizations,
            movie: SectionCustomizations,
            series: SectionCustomizations,
        ) = HomeContentRules(
            profileId = profileId,
            isKids = isKids,
            live = LiveChannelAccess.of(profileId, isKids, liveCategories, live),
            movie = Vod.of(isKids, movieCategories, movie),
            series = Vod.of(isKids, seriesCategories, series),
        )
    }
}

/**
 * Reads a profile's [HomeContentRules] straight from the database at the moment they are needed — each Home
 * load, and again on every action (open, play, trailer, preview) — so a rule changed a moment ago already
 * counts; no cached or asynchronously observed copy is trusted for these decisions.
 *
 * Returns null when the rules cannot be established (the profile is gone, or a read failed): callers then
 * show and allow nothing (fail closed).
 */
internal class HomeContentRulesReader(
    private val customize: CustomizationStore,
    private val profileDao: ProfileDao,
    private val categoryDao: CategoryDao,
    private val sourceDao: SourceDao,
) {
    suspend fun forProfile(profileId: Long): HomeContentRules? {
        if (profileId < 0) return null
        return try {
            val profile = profileDao.getById(profileId) ?: return null
            val sourceIds = sourceDao.sourceIdsForProfile(profileId).ifEmpty { listOf(-1L) }
            HomeContentRules.of(
                profileId = profileId,
                isKids = profile.isKids,
                liveCategories = categoryDao.observe(sourceIds, MediaType.LIVE).first(),
                movieCategories = categoryDao.observe(sourceIds, MediaType.MOVIE).first(),
                seriesCategories = categoryDao.observe(sourceIds, MediaType.SERIES).first(),
                live = customize.observe(profileId, MediaType.LIVE).first(),
                movie = customize.observe(profileId, MediaType.MOVIE).first(),
                series = customize.observe(profileId, MediaType.SERIES).first(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLog.w(TAG, "home content rules unavailable; failing closed", e)
            null
        }
    }

    private companion object {
        const val TAG = "HomeContentRules"
    }
}
