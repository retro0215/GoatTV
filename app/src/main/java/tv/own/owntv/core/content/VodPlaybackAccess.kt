package tv.own.owntv.core.content

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.existingProfileIdOrNull
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.features.home.HomeContentRulesReader
import tv.own.owntv.features.settings.data.SettingsRepository

/**
 * BUG-047 (Phase 10B): the last check before a movie or an episode starts, on every Movies/Series playback path
 * (details, Continue Watching, Recently Watched, Favorites, Search, alternate versions, next episode / next season,
 * resume, the external player).
 *
 * Before, those paths asked only [AdultCategoryClassifier.allows] — the Kids/adult rule — and only when an active
 * profile had been resolved (`if (pid != null && !allows(...)) return`), so with no resolvable profile anything
 * played, and on any profile a title the profile had hidden, a title in a hidden category, or a title from a
 * playlist the profile does not own still played when reached through a stale or deep entry point.
 *
 * Now playback needs, read fresh at the moment of the press:
 *  - an active profile that exists (fail closed when it cannot be resolved);
 *  - the profile's own content rules — hidden titles, hidden categories, Kids restrictions including an
 *    unclassifiable category on a Kids profile — the same [HomeContentRulesReader] rules Home applies (Phase 10A),
 *    so there is one policy, not a second parental-control system;
 *  - the title's playlist assigned to that profile.
 *
 * Read-only: nothing here deletes or changes history, favorites or progress. An unrestricted profile keeps playing
 * whatever it is allowed to see, adult categories included, as before.
 */
internal class VodPlaybackAccess(
    private val settings: SettingsRepository,
    private val profileDao: ProfileDao,
    private val sourceDao: SourceDao,
    private val rules: HomeContentRulesReader,
) {
    /** The active profile, or null when none can be resolved. */
    suspend fun activeProfileId(): Long? = guarded {
        profileDao.existingProfileIdOrNull(settings.activeProfileId.first())
    }

    /** The active profile's id when it may play [movie] (pass the row as stored now), else null. */
    suspend fun authorizeMovie(movie: MovieEntity?): Long? {
        movie ?: return null
        return authorize(movie.sourceId) { it.allowsMovie(movie) }
    }

    /** The active profile's id when it may play episodes of [show] (pass the row as stored now), else null. */
    suspend fun authorizeSeries(show: SeriesEntity?): Long? {
        show ?: return null
        return authorize(show.sourceId) { it.allowsSeries(show) }
    }

    /** After asynchronous work (a portal link lookup): is [profileId] still the active profile? */
    suspend fun stillActive(profileId: Long): Boolean = activeProfileId() == profileId

    private suspend fun authorize(
        sourceId: Long,
        allowed: (tv.own.owntv.features.home.HomeContentRules) -> Boolean,
    ): Long? = guarded {
        val pid = activeProfileId() ?: return@guarded null
        val profileRules = rules.forProfile(pid) ?: return@guarded null
        if (!allowed(profileRules)) return@guarded null
        if (sourceId !in sourceDao.sourceIdsForProfile(pid)) return@guarded null
        pid
    }

    private suspend fun <T> guarded(block: suspend () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        tv.own.owntv.core.diagnostics.SafeLog.w(TAG, "playback access unavailable; failing closed", e)
        null
    }

    private companion object {
        const val TAG = "VodPlaybackAccess"
    }
}
