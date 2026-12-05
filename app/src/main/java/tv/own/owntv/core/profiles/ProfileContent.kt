package tv.own.owntv.core.profiles

import androidx.paging.PagingData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingCommand
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tv.own.owntv.core.content.AdultCategoryClassifier
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.model.MediaType

/**
 * Phase 10N: `flatMapLatest` for content that belongs to a profile. When the [owner] of the input changes, [none] is
 * emitted at once, and whatever the previous owner's query still returns is dropped.
 *
 * `flatMapLatest` does neither: it keeps the last value until the new query answers, and it first waits for the old
 * query to finish, which a running database read does not do early. For the same owner it behaves as before (another
 * category keeps the old value until the new one arrives).
 */
internal fun <K, T> Flow<K>.currentOnly(owner: (K) -> Any?, none: T, load: (K) -> Flow<T>): Flow<T> = channelFlow {
    val lock = Mutex()
    var generation = 0
    var running: Job? = null
    var last: Any? = this // no owner yet
    this@currentOnly.collect { key ->
        running?.cancel()
        val mine = lock.withLock {
            if (last != owner(key)) send(none)
            last = owner(key)
            ++generation
        }
        running = launch {
            load(key).collect { value -> lock.withLock { if (mine == generation) send(value) } }
        }
    }
}

/** [currentOnly] for paged lists. Pages already handed to the screen are replaced, never transformed again. */
internal fun <K, T : Any> Flow<K>.currentPages(owner: (K) -> Any?, load: (K) -> Flow<PagingData<T>>): Flow<PagingData<T>> =
    currentOnly(owner, none = { PagingData.empty<T>() }) { key -> load(key).map { pages -> { pages } } }.map { it() }

/**
 * `WhileSubscribed` for a kept value that belongs to a profile: when the profile changes, the value goes back to its
 * initial one at once, also while no screen is showing it. Otherwise the next screen would start with the old one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun whileProfileShown(activeProfileId: Flow<Long>, stopTimeoutMillis: Long = 5_000) = SharingStarted { subscribers ->
    activeProfileId.map<Long, Long?> { it }
        .onStart { emit(null) }
        .distinctUntilChanged()
        .transformLatest { profileId ->
            if (profileId != null) emit(SharingCommand.STOP_AND_RESET_REPLAY_CACHE)
            SharingStarted.WhileSubscribed(stopTimeoutMillis).command(subscribers).collect { emit(it) }
        }
}

/** One section's rules for one profile's playlists: what a list may show. */
internal data class SectionRules(
    val profileId: Long,
    val sourceIds: List<Long>,
    val customizations: SectionCustomizations,
    val hiddenCategoryIds: Set<Long>,
    val isKids: Boolean,
    val knownCategoryIds: Set<Long>,
) {
    /** Whether an item with this hide key and category is neither hidden nor, for Kids, adult. */
    fun shows(itemKey: String, categoryId: Long?): Boolean =
        itemKey !in customizations.hiddenItems && (categoryId == null || categoryId !in hiddenCategoryIds)
}

/**
 * [section]'s rules for the profile and playlists in [scopes] (id to source ids). Null until they have loaded, and when
 * they cannot be read: nothing may be listed then. They used to start as "nothing is hidden", so a list could be shown
 * unfiltered until the real rules arrived.
 */
internal fun sectionRules(
    scopes: Flow<Pair<Long, List<Long>>>,
    section: MediaType,
    customize: CustomizationStore,
    categoryDao: CategoryDao,
    profileDao: ProfileDao,
): Flow<SectionRules?> = scopes.currentOnly(owner = { it }, none = null as SectionRules?) { (profileId, sourceIds) ->
    if (profileId < 0) flowOf(null)
    else combine(
        categoryDao.observe(sourceIds, section),
        customize.observe(profileId, section),
        profileDao.observeById(profileId),
    ) { categories, customizations, profile ->
        profile?.let {
            SectionRules(
                profileId = profileId,
                sourceIds = sourceIds,
                customizations = customizations,
                hiddenCategoryIds = AdultCategoryClassifier.hiddenCategoryIds(categories, customizations.hiddenCategories, it.isKids),
                isKids = it.isKids,
                knownCategoryIds = categories.mapTo(hashSetOf()) { c -> c.id },
            )
        }
    }.orNone(null)
}.distinctUntilChanged()

/** A failed read shows [none] instead of ending the app; the next profile or playlist change tries again. */
internal fun <T> Flow<T>.orNone(none: T): Flow<T> = catch { e ->
    if (e is CancellationException) throw e
    tv.own.owntv.core.diagnostics.SafeLog.w("ProfileContent", "profile content unavailable; failing closed", e)
    emit(none)
}
