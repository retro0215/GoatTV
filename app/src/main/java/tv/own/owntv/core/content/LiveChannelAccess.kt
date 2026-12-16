package tv.own.owntv.core.content

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.repository.activeProfileSources
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * Which live channels the active profile may see and play — Live TV's rules, shared by every surface that
 * offers a live channel outside the Live TV list (Multiscreen, Sports, Rooms; BUG-001 / BUG-025 / ROOMS-008).
 *
 * A channel is refused when the profile hid it, when it sits in a category the profile hid, or — on a Kids
 * profile — when its category is classified adult by [AdultCategoryClassifier] (the classifier Live TV,
 * Search, Home and the Guide use). A Kids profile also refuses a channel whose category is not among the
 * active playlists' categories, because that category cannot be classified (fail closed); a channel with no
 * category at all stays allowed, as in Live TV. Other profiles keep every channel they could reach before.
 */
data class LiveChannelAccess(
    val profileId: Long,
    val isKids: Boolean,
    val hiddenItemKeys: Set<String>,
    val hiddenCategoryIds: Set<Long>,
    val knownCategoryIds: Set<Long>,
) {
    fun allows(channel: ChannelEntity): Boolean {
        if (CustomizeKeys.channel(channel) in hiddenItemKeys) return false
        val categoryId = channel.categoryId ?: return true
        if (categoryId in hiddenCategoryIds) return false
        if (isKids && categoryId !in knownCategoryIds) return false
        return true
    }

    /** Whether a provider category is offered as a folder. */
    fun showsCategory(category: CategoryEntity): Boolean = category.id !in hiddenCategoryIds

    companion object {
        fun of(
            profileId: Long,
            isKids: Boolean,
            categories: List<CategoryEntity>,
            customizations: SectionCustomizations,
        ) = LiveChannelAccess(
            profileId = profileId,
            isKids = isKids,
            hiddenItemKeys = customizations.hiddenItems.keys,
            hiddenCategoryIds = AdultCategoryClassifier.hiddenCategoryIds(categories, customizations.hiddenCategories, isKids),
            knownCategoryIds = categories.mapTo(hashSetOf()) { it.id },
        )
    }
}

/**
 * The active profile's [LiveChannelAccess], kept current from the database (profile, its playlists'
 * live categories, its Live TV customizations). App-scoped: one reader serves Sports and Rooms, and it
 * starts watching only when first used. Database reads only — it never touches the network.
 *
 * [state] is null while the active profile's rules are loading (also right after a profile switch) and
 * when they cannot be read; callers treat null as "nothing may play" (fail closed).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LiveChannelAccessReader(
    private val settings: SettingsRepository,
    private val sourceDao: SourceDao,
    private val categoryDao: CategoryDao,
    private val profileDao: ProfileDao,
    private val customize: CustomizationStore,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    /** The profile in use now. Nothing is loaded behind this value, so it changes as soon as the profile does. */
    private val activeProfileId: StateFlow<Long?> by lazy { settings.activeProfileId.stateIn(scope, SharingStarted.Eagerly, null) }

    /**
     * The rules for the active profile, recomputed whenever any input changes; null first on every switch.
     *
     * BUG-025 (Phase 10M): loaded for each profile on its own, and passed on only while they belong to the profile in
     * use now. They used to follow the profile's playlists, so the previous profile's rules stayed in force until the
     * new one's playlist query returned. The check at the end is needed as well: `flatMapLatest` waits for the previous
     * profile's queries to finish before it starts the new ones, so a slow one would keep the old rules here.
     */
    fun observe(): Flow<LiveChannelAccess?> = combine(
        activeProfileId,
        activeProfileId.flatMapLatest { profileId -> if (profileId == null || profileId < 0) flowOf(null) else rulesFor(profileId) },
    ) { profileId, rules -> rules?.takeIf { it.profileId == profileId } }
        .distinctUntilChanged()

    private fun rulesFor(profileId: Long): Flow<LiveChannelAccess?> = flow {
        emit(null)
        emitAll(
            activeProfileSources(settings, sourceDao)
                .filter { it.profileId == profileId }
                .map { it.liveSourceIds }
                .distinctUntilChanged()
                .flatMapLatest { sourceIds ->
                    flow {
                        emit(null)
                        emitAll(
                            combine(
                                categoryDao.observe(sourceIds.ifEmpty { listOf(-1L) }, MediaType.LIVE),
                                customize.observe(profileId, MediaType.LIVE),
                                profileDao.observeById(profileId),
                            ) { categories, customizations, profile ->
                                profile?.let { LiveChannelAccess.of(profileId, it.isKids, categories, customizations) }
                            },
                        )
                    }
                },
        )
    }.catch { e ->
        if (e is CancellationException) throw e
        SafeLog.w(TAG, "live channel rules unavailable — failing closed", e)
        emit(null)
    }

    val state: StateFlow<LiveChannelAccess?> by lazy { observe().stateIn(scope, SharingStarted.Eagerly, null) }

    /**
     * The rules for the profile that is active right now, for an action-time check (resolve, play).
     * Null when they cannot be established within [timeoutMs] — the caller must then refuse.
     */
    suspend fun current(timeoutMs: Long = CURRENT_TIMEOUT_MS): LiveChannelAccess? {
        val profileId = try {
            settings.activeProfileId.first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        if (profileId < 0) return null
        state.value?.takeIf { it.profileId == profileId }?.let { return it }
        return withTimeoutOrNull(timeoutMs) { state.filterNotNull().first { it.profileId == profileId } }
    }

    private companion object {
        const val TAG = "LiveChannelAccess"
        const val CURRENT_TIMEOUT_MS = 5_000L
    }
}
