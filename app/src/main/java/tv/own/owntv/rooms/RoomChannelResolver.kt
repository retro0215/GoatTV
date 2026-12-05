package tv.own.owntv.rooms

import kotlinx.coroutines.flow.first
import tv.own.owntv.core.content.LiveChannelAccess
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.features.settings.data.SettingsRepository

sealed interface ChannelResolutionResult {
    data class Resolved(val channel: ChannelEntity) : ChannelResolutionResult
    object Unavailable : ChannelResolutionResult
    object Ambiguous : ChannelResolutionResult
    /** ROOMS-008: the room's channel exists but the active profile may not watch it (or its rules are unknown). */
    object Restricted : ChannelResolutionResult
}

/**
 * Finds the local channel a room plays. ROOMS-008: every candidate passes the active profile's Live TV
 * rules ([LiveChannelAccess]: Kids adult filter, hidden groups and channels) before it can be chosen, and
 * when those rules cannot be established nothing resolves (fail closed). Candidates the profile may not
 * watch are dropped before disambiguation, so a restricted match never decides the result.
 */
class RoomChannelResolver(
    private val channelDao: ChannelDao,
    private val sourceDao: SourceDao? = null,
    private val settingsRepository: SettingsRepository? = null,
    private val channelAccess: suspend () -> LiveChannelAccess?,
) {
    suspend fun resolve(channelRef: RoomChannelReference?): ChannelResolutionResult {
        if (channelRef == null) return ChannelResolutionResult.Unavailable
        val access = channelAccess() ?: return ChannelResolutionResult.Restricted

        suspend fun disambiguate(found: List<ChannelEntity>): ChannelResolutionResult {
            if (found.isEmpty()) return ChannelResolutionResult.Unavailable
            val matches = found.filter(access::allows)
            if (matches.isEmpty()) return ChannelResolutionResult.Restricted
            if (matches.size == 1) return ChannelResolutionResult.Resolved(matches.first())

            val activeSourceId = runCatching {
                settingsRepository?.defaultSourceId?.first()
            }.getOrNull()?.takeIf { it > 0 } ?: runCatching {
                val profileId = settingsRepository?.activeProfileIdNow() ?: -1L
                if (profileId >= 0 && sourceDao != null) {
                    sourceDao.observeForProfile(profileId).first().firstOrNull()?.id
                } else null
            }.getOrNull()

            if (activeSourceId != null) {
                val activeMatches = matches.filter { it.sourceId == activeSourceId }
                if (activeMatches.size == 1) {
                    return ChannelResolutionResult.Resolved(activeMatches.first())
                }
            }

            return ChannelResolutionResult.Ambiguous
        }

        // 1. remoteId exact match
        if (!channelRef.remoteId.isNullOrBlank()) {
            val matches = channelDao.findByRemoteId(channelRef.remoteId)
            if (matches.isNotEmpty()) {
                return disambiguate(matches)
            }
        }

        // 2. epgChannelId exact match
        if (!channelRef.epgChannelId.isNullOrBlank()) {
            val matches = channelDao.findByEpgChannelId(channelRef.epgChannelId)
            if (matches.isNotEmpty()) {
                return disambiguate(matches)
            }
        }

        // 3. streamUrl exact match
        if (!channelRef.streamUrl.isNullOrBlank()) {
            val matches = channelDao.findByStreamUrl(channelRef.streamUrl)
            if (matches.isNotEmpty()) {
                return disambiguate(matches)
            }
        }

        // 4. normalized channelName fallback
        if (!channelRef.channelName.isBlank()) {
            val matches = channelDao.findByNameCaseInsensitive(channelRef.channelName.trim())
            if (matches.isNotEmpty()) {
                return disambiguate(matches)
            }
        }

        return ChannelResolutionResult.Unavailable
    }
}
