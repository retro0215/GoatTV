package tv.own.owntv.features.sports

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import tv.own.owntv.core.content.LiveChannelAccess
import tv.own.owntv.core.content.LiveChannelAccessReader
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.repository.SourceRepository
import tv.own.owntv.features.settings.data.SettingsRepository

@OptIn(ExperimentalCoroutinesApi::class)
class SportsViewModel(
    private val categoryDao: CategoryDao,
    private val channelDao: ChannelDao,
    private val sourceRepository: SourceRepository,
    private val settings: SettingsRepository,
    accessReader: LiveChannelAccessReader,
) : ViewModel() {

    /**
     * BUG-025 (Phase 10M): the profile in use now. Nothing is loaded behind this value, so it changes as soon as the
     * profile does; everything loaded below counts only while it belongs to this profile.
     */
    val activeProfileId: StateFlow<Long?> = settings.activeProfileId.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val defaultSourceId = settings.defaultSourceId

    private class Playlists(val profileId: Long, val sourceIds: Set<Long>)

    /** The active profile's own playlists; null while they load and when they cannot be read. */
    private val playlists: StateFlow<Playlists?> = activeProfileId
        .flatMapLatest { pid ->
            if (pid == null || pid < 0) flowOf(null)
            else flow {
                emit(null)
                emitAll(sourceRepository.observeSources(pid).map { list -> Playlists(pid, list.mapTo(HashSet()) { it.id }) })
            }.catch { e ->
                if (e is CancellationException) throw e
                Log.w(TAG, "profile playlists unavailable — Sports channels stay hidden", e)
                emit(null)
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val sharedRules: StateFlow<LiveChannelAccess?> = accessReader.state

    /**
     * BUG-025: the active profile's Live TV rules (Kids adult filter, hidden groups and channels). Null
     * while they or its playlists load — including right after a profile switch — and when they cannot be read.
     */
    val access: StateFlow<LiveChannelAccess?> = combine(activeProfileId, sharedRules, playlists, ::rulesFor)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private fun rulesFor(profileId: Long?, rules: LiveChannelAccess?, own: Playlists?): LiveChannelAccess? =
        rules?.takeIf { it.profileId == profileId && own?.profileId == profileId }

    /**
     * Final check before any Sports playback (fullscreen, preview): false while the rules are unknown. Reads the
     * current values at that moment, and also requires a channel from one of the profile's own playlists.
     */
    fun mayPlay(channel: ChannelEntity): Boolean {
        val own = playlists.value
        val rules = rulesFor(activeProfileId.value, sharedRules.value, own) ?: return false
        return rules.allows(channel) && channel.sourceId in own!!.sourceIds
    }

    /** [sections] as they may be shown now. The screen can still hold rows from before a profile switch. */
    fun showable(sections: List<SportsSectionData>): List<SportsSectionData> = sections.filterChannels(::mayPlay)

    private fun List<SportsSectionData>.filterChannels(allowed: (ChannelEntity) -> Boolean): List<SportsSectionData> =
        mapNotNull { s -> s.channels.filter(allowed).takeIf { it.isNotEmpty() }?.let { s.copy(channels = it) } }

    /**
     * Where the rows are built (PERF-006): grouping thousands of league channels is CPU work, and without this it would
     * run on Main, the dispatcher of the stateIn below. Tests put it in virtual time.
     */
    internal var rowsDispatcher: CoroutineDispatcher = Dispatchers.Default

    /** The Sports channel rows the active profile may see; none until its rules are known. */
    val sportsSections: StateFlow<List<SportsSectionData>> by lazy {
        combine(profileSections().flowOn(rowsDispatcher), activeProfileId, sharedRules, playlists) { rows, pid, shared, own ->
            val rules = rulesFor(pid, shared, own)
            if (rules == null || own == null || rows.profileId != pid) emptyList()
            else rows.sections.filterChannels { rules.allows(it) && it.sourceId in own.sourceIds }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    }

    /** Rows before the rules are applied, with the profile they were built for. */
    private class ProfileSections(val profileId: Long, val sections: List<SportsSectionData>)

    private fun profileSections(): Flow<ProfileSections> = activeProfileId
        .flatMapLatest { pid ->
            val profileId = pid ?: -1L
            flow {
                emit(ProfileSections(profileId, emptyList()))
                if (profileId >= 0) emitAll(sectionsOf(profileId).map { ProfileSections(profileId, it) })
            }.catch { e ->
                if (e is CancellationException) throw e
                Log.w(TAG, "Sports rows unavailable", e)
                emit(ProfileSections(profileId, emptyList()))
            }
        }

    private fun sectionsOf(profileId: Long): Flow<List<SportsSectionData>> =
            sourceRepository.observeSources(profileId).flatMapLatest { sources ->
                defaultSourceId.flatMapLatest { defaultId ->
                    // BUG-023: the active-playlist key is global; a default that belongs to another profile is
                    // ignored here exactly as activeProfileSources ignores it (it emptied Sports on that profile).
                    val scopedSources = SportsSources.scoped(sources, defaultId)
                    val sourceIds = scopedSources.map { it.id }
                    if (sourceIds.isEmpty()) {
                        flow { emit(emptyList()) }
                    } else {
                        categoryDao.observe(sourceIds, MediaType.LIVE).map { categories ->
                            buildSportsSections(categories.map { it.id to it.name }) { id ->
                                channelDao.getChannelsByCategory(id, Int.MAX_VALUE)
                            }
                        }
                    }
                }
            }

    private companion object {
        const val TAG = "SportsChannels"
    }
}

/** BUG-023: the profile's sources narrowed to the active playlist only when that playlist is one of them. */
internal object SportsSources {
    fun <T> scoped(sources: List<T>, defaultId: Long, idOf: (T) -> Long): List<T> =
        if (defaultId > 0 && sources.any { idOf(it) == defaultId }) sources.filter { idOf(it) == defaultId } else sources

    fun scoped(sources: List<tv.own.owntv.core.database.entity.SourceEntity>, defaultId: Long) = scoped(sources, defaultId) { it.id }
}

/**
 * Groups the playlist's sports categories into Sports rows: each matching category's channels go into its
 * section, in category order, each channel once per section (the first occurrence wins), and the sections
 * come out in their display order. A category that names several leagues ([matchSportsSections]) is split by each
 * channel's own name.
 *
 * PERF-006: the dedupe used to scan the section's whole list for every channel added (`list.none { … }`),
 * which is quadratic in the section size; this keeps one id set per section, so it is linear.
 */
internal suspend fun buildSportsSections(
    categories: List<Pair<Long, String>>,
    channelsOf: suspend (categoryId: Long) -> List<ChannelEntity>,
): List<SportsSectionData> {
    val sectionMap = LinkedHashMap<SportsSection, LinkedHashMap<Long, ChannelEntity>>()
    for ((id, name) in categories) {
        val sections = matchSportsSections(name)
        if (sections.isEmpty()) continue
        val channels = channelsOf(id)
        if (channels.isEmpty()) continue
        if (sections.size == 1) {
            val byId = sectionMap.getOrPut(sections[0]) { LinkedHashMap() }
            for (ch in channels) byId.putIfAbsent(ch.id, ch)
            continue
        }
        // A category naming several leagues: each channel goes to the league its own name names (of those the category
        // names). A channel that names none of them is left out of the league shelves (still in Live TV): filing it
        // under the first league named is what put "NFL Multi Screen" channels on the NCAAF shelf.
        for (ch in channels) {
            val own = matchSportsSection(ch.name)?.takeIf { it in sections } ?: continue
            sectionMap.getOrPut(own) { LinkedHashMap() }.putIfAbsent(ch.id, ch)
        }
    }
    return SportsSection.entries.mapNotNull { sec ->
        sectionMap[sec]?.values?.toList()?.takeIf { it.isNotEmpty() }?.let { SportsSectionData(sec, it) }
    }.sortedBy { it.section.sortOrder }
}
