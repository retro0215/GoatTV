package tv.own.owntv.features.sports.live

import kotlinx.coroutines.flow.first
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.repository.SourceRepository
import tv.own.owntv.features.settings.data.SettingsRepository

/**
 * Resolves backend-matched Sports channels ([SportsChannelRef]) to the user's LOCAL channels.
 *
 * Contract (Phase C):
 *  1. Only the local ACTIVE source, and only if it is an Xtream source — M3U and Stalker sources are
 *     never eligible (their channel ids are not the provider stream ids the backend matched).
 *  2. Lookup is exactly `ChannelEntity(sourceId = active, remoteId = ref.remoteId)`.
 *  3. Identity is verified before acceptance: if the ref has an EPG id, the local EPG id must agree;
 *     otherwise the normalized channel names must agree. Any mismatch → the channel is rejected.
 *  4. There is NO fallback: no global name search, no other source, no backend URL. Playback keeps
 *     being built locally from the user's own authenticated source (the returned [ChannelEntity]).
 *
 * Backend ranking is preserved (primary feeds first, accepted 4K/UHD alternates after).
 */
class SportsChannelResolver(private val lookup: SportsChannelLookup) {

    suspend fun resolve(refs: List<SportsChannelRef>): SportsChannelResolution {
        if (refs.isEmpty()) return SportsChannelResolution(emptyList(), emptyList())
        // BUG-025: the active profile's Live TV rules (Kids adult filter, hidden groups and channels) gate
        // every event channel — Watch, Select Channel, preview, event video and Multiscreen all resolve here.
        // No rules (still loading, unreadable) means nothing is offered: fail closed, before any lookup.
        val access = lookup.channelAccess()
            ?: return SportsChannelResolution(emptyList(), refs.map { RejectedSportsChannel(it, RejectReason.RESTRICTED) })
        val source = lookup.activeSource()
        if (source == null || source.type != SourceType.XTREAM) {
            val reason = if (source == null && lookup.needsActivePlaylist()) RejectReason.NO_ACTIVE_PLAYLIST else RejectReason.NO_ELIGIBLE_SOURCE
            return SportsChannelResolution(emptyList(), refs.map { RejectedSportsChannel(it, reason) })
        }
        val accepted = ArrayList<ResolvedSportsChannel>()
        val rejected = ArrayList<RejectedSportsChannel>()
        val seenLocal = HashSet<Long>()
        for (ref in refs) {
            val remoteId = ref.remoteId.trim()
            if (remoteId.isEmpty()) { rejected += RejectedSportsChannel(ref, RejectReason.NOT_FOUND); continue }
            val local = lookup.findByRemote(source.id, remoteId)
            when {
                local == null -> rejected += RejectedSportsChannel(ref, RejectReason.NOT_FOUND)
                local.sourceId != source.id -> rejected += RejectedSportsChannel(ref, RejectReason.WRONG_SOURCE)
                !identityAgrees(ref, local) -> rejected += RejectedSportsChannel(ref, RejectReason.IDENTITY_MISMATCH)
                !access.allows(local) -> rejected += RejectedSportsChannel(ref, RejectReason.RESTRICTED)
                !seenLocal.add(local.id) -> Unit // the same local channel twice: keep the higher-ranked one
                else -> accepted += ResolvedSportsChannel(ref, local)
            }
        }
        // BUG-025 (Phase 10M): the profile may have changed while the channels were read. This match used the previous
        // profile's rules, so nothing in it is offered to the new one.
        if (!lookup.isActiveProfile(access.profileId)) {
            return SportsChannelResolution(emptyList(), refs.map { RejectedSportsChannel(it, RejectReason.RESTRICTED) })
        }
        return SportsChannelResolution(accepted, rejected)
    }

    companion object {
        /** EPG agreement when the backend knows the EPG id; otherwise normalized name agreement. */
        fun identityAgrees(ref: SportsChannelRef, local: ChannelEntity): Boolean {
            val refEpg = ref.epgChannelId?.trim()?.takeIf { it.isNotEmpty() }
            return if (refEpg != null) {
                val localEpg = local.epgChannelId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
                refEpg.equals(localEpg, ignoreCase = true)
            } else {
                val a = normalizeChannelName(ref.name)
                a.isNotEmpty() && a == normalizeChannelName(local.name)
            }
        }

        private val COUNTRY_PREFIX = Regex("""^\s*(?:\[\s*[a-z]{2,3}\s*]|\(\s*[a-z]{2,3}\s*\)|[a-z]{2,3})\s*[:|]\s*""", RegexOption.IGNORE_CASE)
        private val QUALITY = Regex("""\b(?:hd|fhd|sd|hevc|h26[45]|1080[pi]?|720p|60\s*fps|50\s*fps)\b""", RegexOption.IGNORE_CASE)

        /**
         * Conservative name normalization for the no-EPG case: case, punctuation, a leading country/
         * region tag ("US:", "USA |") and plain quality tags are ignored. 4K/UHD is kept, so a 4K feed
         * never "agrees" with the normal feed.
         */
        fun normalizeChannelName(raw: String): String {
            var s = raw
            repeat(2) { s = s.replace(COUNTRY_PREFIX, "") }
            return s.replace(QUALITY, " ")
                .lowercase()
                .replace("&", " and ")
                .replace("+", " plus ")
                .replace(Regex("[^a-z0-9]+"), " ")
                .trim()
        }
    }
}

/** Where the resolver reads local state from (a seam for tests). */
interface SportsChannelLookup {
    /** The user's ACTIVE source for the active profile, or null when none/ambiguous. */
    suspend fun activeSource(): SourceEntity?

    suspend fun findByRemote(sourceId: Long, remoteId: String): ChannelEntity?

    /** The active profile's live-channel rules, or null when they cannot be established (nothing resolves). */
    suspend fun channelAccess(): tv.own.owntv.core.content.LiveChannelAccess?

    /** Whether [profileId] is still the profile in use. Checked after the lookups, which can outlast a profile switch. */
    suspend fun isActiveProfile(profileId: Long): Boolean

    /**
     * BUG-026: no active source only because the profile has several Xtream playlists and none is chosen as the
     * active one: Where to Watch then says to choose one (instead of silently offering nothing).
     */
    suspend fun needsActivePlaylist(): Boolean = false
}

/**
 * Production lookup: the profile's default source; when no default is set, the profile's only Xtream
 * source (several Xtream sources without a default is ambiguous → null, nothing resolves).
 */
class RoomSportsChannelLookup(
    private val sourceRepository: SourceRepository,
    private val settings: SettingsRepository,
    private val channelDao: ChannelDao,
    private val accessReader: tv.own.owntv.core.content.LiveChannelAccessReader,
) : SportsChannelLookup {
    override suspend fun channelAccess(): tv.own.owntv.core.content.LiveChannelAccess? = accessReader.current()

    override suspend fun isActiveProfile(profileId: Long): Boolean = settings.activeProfileId.first() == profileId

    override suspend fun activeSource(): SourceEntity? {
        val profileId = settings.activeProfileId.first()
        val sources = sourceRepository.observeSources(profileId).first()
        return SportsActiveSource.pick(sources, settings.defaultSourceId.first())
    }

    override suspend fun needsActivePlaylist(): Boolean {
        val profileId = settings.activeProfileId.first()
        val sources = sourceRepository.observeSources(profileId).first()
        return SportsActiveSource.needsChoice(sources, settings.defaultSourceId.first())
    }

    override suspend fun findByRemote(sourceId: Long, remoteId: String): ChannelEntity? =
        channelDao.findByRemote(sourceId, remoteId)
}

/**
 * Which of the profile's playlists Sports resolves event channels on. BUG-023: the active-playlist key is one global
 * setting; a default that is not one of THIS profile's playlists is ignored (as everywhere else), instead of leaving
 * the profile with no source at all. BUG-026: with several Xtream playlists and no active one there is still no
 * guess (the backend matched one provider's stream ids; another provider's ids could name other channels) — the
 * customer is told to choose one.
 */
internal object SportsActiveSource {
    fun pick(sources: List<SourceEntity>, defaultId: Long): SourceEntity? {
        if (defaultId > 0) sources.firstOrNull { it.id == defaultId }?.let { return it }
        return sources.filter { it.type == SourceType.XTREAM }.singleOrNull()
    }

    fun needsChoice(sources: List<SourceEntity>, defaultId: Long): Boolean =
        pick(sources, defaultId) == null && sources.count { it.type == SourceType.XTREAM } > 1
}

data class ResolvedSportsChannel(val ref: SportsChannelRef, val channel: ChannelEntity)

data class RejectedSportsChannel(val ref: SportsChannelRef, val reason: RejectReason)

/** [RESTRICTED]: the active profile may not watch it (Kids adult filter, hidden), or its rules are unknown. */
enum class RejectReason { NO_ELIGIBLE_SOURCE, NO_ACTIVE_PLAYLIST, NOT_FOUND, WRONG_SOURCE, IDENTITY_MISMATCH, RESTRICTED }

data class SportsChannelResolution(
    val accepted: List<ResolvedSportsChannel>,
    val rejected: List<RejectedSportsChannel>,
)

/** What OK on an event may do once channels are enabled (Phase C2). */
sealed interface SportsWatchAction {
    /** 0 playable channels: no Watch / Select Channel action at all. */
    data object None : SportsWatchAction

    /** Exactly 1: OK / Watch may tune it directly. */
    data class Direct(val channel: ResolvedSportsChannel) : SportsWatchAction

    /** 2+: open Select Channel, in backend rank order. */
    data class Select(val channels: List<ResolvedSportsChannel>) : SportsWatchAction

    companion object {
        fun of(resolved: List<ResolvedSportsChannel>, featureEnabled: Boolean = SportsChannelFeature.ENABLED): SportsWatchAction = when {
            !featureEnabled || resolved.isEmpty() -> None
            resolved.size == 1 -> Direct(resolved.single())
            else -> Select(resolved)
        }
    }
}
