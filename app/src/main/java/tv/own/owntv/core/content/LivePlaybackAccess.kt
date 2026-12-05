package tv.own.owntv.core.content

import kotlinx.coroutines.CancellationException
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.features.home.HomeContentRulesReader

/**
 * BUG-048 (Phase 10B follow-up): the last check before a live channel or a catch-up programme starts.
 *
 * The start of live playback asked only the Kids adult rule, so anything reaching Live TV's play path without a
 * filtered list in front of it (a launcher deep link, a Home or Search tune by id, a CH+/CH- list built before
 * something was hidden or the profile switched) could start a hidden channel, a channel in a hidden category, or on
 * a Kids profile one whose category cannot be classified.
 *
 * Now it is the shared [LiveChannelAccess] rule (hidden channels, hidden categories, Kids) — read fresh through the
 * Phase 10A [HomeContentRulesReader], so there is one policy — applied to the channel row as stored now, plus the
 * channel's playlist being one the profile owns. Any owned playlist counts, so "All Playlists" and a channel reached
 * from another of the profile's playlists keep working. Fails closed when the profile, its rules or the row cannot
 * be read. Read-only.
 */
internal class LivePlaybackAccess(
    private val activeProfileId: suspend () -> Long?,
    private val channelDao: ChannelDao,
    private val sourceDao: SourceDao,
    private val rules: HomeContentRulesReader,
) {
    /** The active profile's id when it may play [channel] right now, else null. */
    suspend fun authorize(channel: ChannelEntity): Long? = try {
        val pid = activeProfileId()
        val profileRules = pid?.let { rules.forProfile(it) }
        val stored = channelDao.getById(channel.id)
        when {
            pid == null || profileRules == null || stored == null -> null
            !profileRules.allowsChannel(stored) -> null
            stored.sourceId !in sourceDao.sourceIdsForProfile(pid) -> null
            else -> pid
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        tv.own.owntv.core.diagnostics.SafeLog.w(TAG, "live playback rules unavailable; failing closed", e)
        null
    }

    private companion object {
        const val TAG = "LivePlaybackAccess"
    }
}
