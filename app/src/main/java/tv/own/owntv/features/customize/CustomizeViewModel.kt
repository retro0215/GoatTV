@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package tv.own.owntv.features.customize

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.take
import tv.own.owntv.core.catalog.VodDatedContent
import tv.own.owntv.core.catalog.VodSortDefaults
import tv.own.owntv.core.profiles.sectionRules
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ContentOrderDao
import tv.own.owntv.core.database.dao.CustomCategoryDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.profiles.ProfileTransitions
import tv.own.owntv.core.profiles.currentOnly
import tv.own.owntv.core.profiles.orNone
import tv.own.owntv.core.profiles.whileProfileShown
import tv.own.owntv.core.repository.ActiveProfileSources
import tv.own.owntv.core.repository.currentProfileSources
import tv.own.owntv.features.settings.data.SettingsRepository

/** One category row in the Customize screen (hidden rows stay visible here, marked, for unhiding).
 *  [categoryId] is null for a user's custom combined category (issue #87) — there is no provider
 *  row behind it. [providerName] is null when only one source is in scope. */
data class CustomizeCatRow(
    val key: String,
    val categoryId: Long?,
    val originalName: String,
    val displayName: String,
    val hidden: Boolean,
    val renamed: Boolean,
    val providerName: String? = null,
    /** Phase 10O: whose row this is. Profiles share playlists, so the same [key] exists in several of them. */
    val profileId: Long = -1L,
)

/**
 * Drives Settings → Customize: per-profile hide / rename / reorder of categories (Live/Movies/Series)
 * and the unhide list for hidden Live channels. All edits live in [CustomizationStore] (DataStore),
 * so they survive re-syncs and never touch the DB schema.
 */
class CustomizeViewModel(
    private val settings: SettingsRepository,
    private val sourceDao: SourceDao,
    private val categoryDao: CategoryDao,
    private val profileDao: tv.own.owntv.core.database.dao.ProfileDao,
    private val customCategoryDao: CustomCategoryDao,
    private val contentOrderDao: ContentOrderDao,
    private val customize: CustomizationStore,
    private val pinLimiter: tv.own.owntv.core.util.PinAttemptLimiter,
    private val transitions: ProfileTransitions,
    /** Default sort: the dated-title reads behind the Movies/Series sort pill (null = assume a dated catalogue). */
    private val datedContent: VodDatedContent? = null,
) : ViewModel() {

    private data class Ctx(val profileId: Long, val sources: List<tv.own.owntv.core.database.entity.SourceEntity>) {
        fun sourceIdsFor(type: MediaType): List<Long> = ActiveProfileSources(profileId, sources).sourceIdsFor(type)
    }

    // Observe the active profile's sources reactively so adding/removing a playlist refreshes the
    // customize lists immediately. Goes through currentProfileSources (like the Browse screens) so the
    // chosen "active playlist" filter also applies HERE: with playlist A selected you only see A's
    // categories, not B's. "All playlists" (default -1) still shows the merged set. Per-section Off
    // flags also hide that source's categories for the selected section.
    private val ctx: StateFlow<Ctx> = currentProfileSources(settings, sourceDao)
        .map { aps -> Ctx(aps.profileId, aps.sources) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, Ctx(-1L, emptyList()))

    /** The profile in use. Nothing is loaded behind this value, so it changes as soon as the profile does. */
    private val activeProfileId: StateFlow<Long?> = settings.activeProfileId.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** For values that belong to a profile: kept between visits, but never into the next profile. */
    private val whileShown = whileProfileShown(settings.activeProfileId)

    /** Phase 10O: the profile a change may be saved for: the one in use, once its playlists are known. */
    private fun editableProfile(): Long? = ctx.value.profileId.takeIf { it >= 0 && it == activeProfileId.value }

    /** The same, only when [row] is that profile's own. */
    private fun editableProfile(row: CustomizeCatRow): Long? = editableProfile()?.takeIf { it == row.profileId }

    /** Optional PIN lock on this screen (per profile). [loaded]=false while DataStore is still read,
     *  so the screen never flashes unlocked content before the lock state is known. */
    data class PinLock(val loaded: Boolean = false, val pin: String? = null, val profileId: Long = -1L)

    // Phase 10O: follows the profile itself. It used to follow its playlists: unlocked until they had loaded, then
    // with the previous profile's answer until the next profile's had.
    val pinLock: StateFlow<PinLock> = settings.activeProfileId.distinctUntilChanged()
        .currentOnly(owner = { it }, none = PinLock()) { pid ->
            if (pid < 0) flowOf(PinLock(loaded = true))
            else settings.customizePin(pid).map { PinLock(loaded = true, pin = it, profileId = pid) }
        }
        .stateIn(viewModelScope, whileShown, PinLock())

    /**
     * BUG-043: the Customize lock's PIN check, rate-limited per profile. Accepts the stored hash and, as
     * before, a lock saved by an older version in plain digits.
     */
    fun verifyPinLock(entered: String): tv.own.owntv.core.util.PinAttemptLimiter.Result {
        val lock = pinLock.value
        val stored = lock.pin
        return pinLimiter.verify(tv.own.owntv.core.util.PinAttemptLimiter.customizeKey(lock.profileId), entered) {
            it == stored || tv.own.owntv.core.util.Pin.verify(it, stored)
        }
    }

    /** How long the Customize lock still refuses guesses (0 = a PIN may be entered now). */
    fun pinLockCooldownMs(): Long =
        pinLimiter.remainingCooldownMs(tv.own.owntv.core.util.PinAttemptLimiter.customizeKey(pinLock.value.profileId))

    // --- Phase 10O Stage 6A (KIDS-SETTINGS-ACCESS-001): on a Kids profile the Customize lock is a parent's. ---
    private val parentAccess = tv.own.owntv.core.content.ParentAccessGuard(profileDao, settings.activeProfileId, pinLimiter)

    /** Whether setting/changing/removing the lock is open now, needs a parent's PIN first, or cannot be done here. */
    enum class PinLockAccess { OPEN, PARENT_PIN, NO_PARENT_PIN }

    suspend fun pinLockAccess(): PinLockAccess = when (val d = parentAccess.check(tv.own.owntv.core.content.ParentAccessGuard.Action.CUSTOMIZE_PIN)) {
        tv.own.owntv.core.content.ParentAccessGuard.Decision.Allowed -> PinLockAccess.OPEN
        is tv.own.owntv.core.content.ParentAccessGuard.Decision.Denied -> if (d.reason == tv.own.owntv.core.content.ParentAccessGuard.Denial.PARENT_PIN_REQUIRED) PinLockAccess.PARENT_PIN else PinLockAccess.NO_PARENT_PIN
    }

    /** A parent enters their profile PIN on a Kids profile: allows one change of this lock. */
    suspend fun unlockWithParentPin(pin: String): tv.own.owntv.core.util.PinAttemptLimiter.Result =
        when (val r = parentAccess.unlockWithParentPin(tv.own.owntv.core.content.ParentAccessGuard.Action.CUSTOMIZE_PIN, pin)) {
            tv.own.owntv.core.content.ParentAccessGuard.UnlockResult.Unlocked -> tv.own.owntv.core.util.PinAttemptLimiter.Result.Accepted
            is tv.own.owntv.core.content.ParentAccessGuard.UnlockResult.Refused -> r.pin
            is tv.own.owntv.core.content.ParentAccessGuard.UnlockResult.NotAvailable -> tv.own.owntv.core.util.PinAttemptLimiter.Result.Rejected(0L)
        }

    suspend fun parentPinCooldownMs(): Long = parentAccess.parentPinCooldownMs()

    /**
     * Set (or with null: remove) the PIN lock for this profile. On a Kids profile only right after a parent entered
     * their PIN ([unlockWithParentPin]); the check is made here, whatever the screen did.
     */
    fun setPin(pin: String?) {
        val pid = editableProfile() ?: return
        viewModelScope.launch {
            if (parentAccess.authorize(tv.own.owntv.core.content.ParentAccessGuard.Action.CUSTOMIZE_PIN) != tv.own.owntv.core.content.ParentAccessGuard.Decision.Allowed) return@launch
            settings.setCustomizePin(pid, pin)
        }
    }

    private val _section = MutableStateFlow(MediaType.LIVE)
    val section: StateFlow<MediaType> = _section.asStateFlow()

    // --- Span selection (shared machinery, see SpanSelector.kt) ---

    private val span = SpanSelector(
        getRows = { rows.value },
        getKey = { it.key },
        scope = viewModelScope,
    )
    val rangeAnchorKey: StateFlow<String?> = span.anchorKey
    val rangeMode: StateFlow<SpanSelector.Mode> = span.mode
    val rangeEndKey: StateFlow<String?> = span.endKey

    fun selectSection(type: MediaType) {
        _section.value = type
        // A pending range belongs to the section it was started in — switching sections cancels it.
        span.cancel()
    }

    /**
     * Categories of the selected section, in their customized order, including hidden ones. None until the profile's
     * own have loaded, and none for a profile that no longer exists: a deleted Kids profile was not treated as Kids.
     */
    val rows: StateFlow<List<CustomizeCatRow>> = combine(_section, ctx) { s, c -> s to c }
        .currentOnly(owner = { it.second.profileId }, none = emptyList()) { (type, c) ->
            if (c.profileId < 0) flowOf(emptyList())
            else {
                val sourceIds = c.sourceIdsFor(type)
                combine(
                    categoryDao.observe(sourceIds, type),
                    customize.observe(c.profileId, type),
                    sourceDao.observeForProfile(c.profileId),
                    profileDao.observeById(c.profileId),
                ) { cats, cust, sources, profile ->
                    if (profile == null) return@combine emptyList()
                    val providerNames = sources.associate { it.id to it.name }.takeIf { sourceIds.size > 1 }
                    val orderIndex = cust.categoryOrder.withIndex().associate { (i, k) -> k to i }
                    // Provider folders + the user's custom combined categories (#87) in ONE list, so
                    // hide/rename/reorder apply uniformly (their keys share the CustomizeKeys
                    // namespace). Custom rows carry categoryId = null and no provider name.
                    val visibleCustomCategories = if (profile.isKids) {
                        cust.customCategories.filterNot { tv.own.owntv.core.content.AdultCategoryClassifier.isAdult(it.name) }
                    } else cust.customCategories
                    val visibleProviderCategories = if (profile.isKids) {
                        cats.filterNot { tv.own.owntv.core.content.AdultCategoryClassifier.isAdult(it.name) }
                    } else cats
                    val entries = visibleCustomCategories.map { cc ->
                        CustomizeCatRow(
                            key = cc.id,
                            categoryId = null,
                            originalName = cc.name,
                            displayName = cust.categoryNames[cc.id] ?: cc.name,
                            hidden = cc.id in cust.hiddenCategories,
                            renamed = cc.id in cust.categoryNames,
                            providerName = "Custom",
                            profileId = c.profileId,
                        )
                    } + visibleProviderCategories.map { cat ->
                        val key = CustomizeKeys.category(cat)
                        CustomizeCatRow(
                            key = key,
                            categoryId = cat.id,
                            originalName = cat.name,
                            displayName = cust.categoryNames[key] ?: cat.name,
                            hidden = key in cust.hiddenCategories,
                            renamed = key in cust.categoryNames,
                            providerName = providerNames?.get(cat.sourceId),
                            profileId = c.profileId,
                        )
                    }
                    val (pinned, rest) = entries.partition { it.key in orderIndex }
                    pinned.sortedBy { orderIndex.getValue(it.key) } + rest
                }.orNone(emptyList())
            }
        }
        .stateIn(viewModelScope, whileShown, emptyList())

    /** Hidden items of the selected section (key → label) so they can be unhidden from here. */
    val hiddenChannels: StateFlow<Map<String, String>> = combine(ctx, _section) { c, s -> c to s }
        .currentOnly(owner = { it.first.profileId }, none = emptyMap()) { (c, s) ->
            if (c.profileId < 0) flowOf(emptyMap())
            else customize.observe(c.profileId, s).map { it.hiddenItems }.orNone(emptyMap())
        }
        .stateIn(viewModelScope, whileShown, emptyMap())

    /** Whether a category this provider adds on a future resync should be hidden automatically, for
     *  this profile — same across Live/Movies/Series, so it doesn't follow [_section]. */
    val hideNewCategories: StateFlow<Boolean> = ctx
        .currentOnly(owner = { it.profileId }, none = false) { c -> if (c.profileId < 0) flowOf(false) else settings.hideNewCategoriesDefault(c.profileId) }
        .stateIn(viewModelScope, whileShown, false)

    fun setHideNewCategories(hidden: Boolean) {
        val pid = editableProfile() ?: return
        viewModelScope.launch { settings.setHideNewCategoriesDefault(pid, hidden) }
    }

    // --- Sort (reuses SettingsRepository.SortMode — the same per-section value Browse uses) ---

    /** Current sort mode for the selected section, for the Sort pill in the header strip. */
    val currentSort: StateFlow<SettingsRepository.SortMode> = combine(ctx, _section) { c, s -> c to s }
        .flatMapLatest { (c, s) ->
            if (c.profileId < 0) flowOf(SettingsRepository.SortMode.PLAYLIST)
            else when (s) {
                MediaType.LIVE -> settings.sortLive
                // Default sort: the same choice-or-automatic order the Movies / Series screens list in.
                MediaType.MOVIE -> vodSort(c, MediaType.MOVIE, settings.savedSortMovies)
                MediaType.SERIES -> vodSort(c, MediaType.SERIES, settings.savedSortSeries)
                MediaType.EPISODE -> flowOf(SettingsRepository.SortMode.PLAYLIST)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsRepository.SortMode.PLAYLIST)

    /**
     * A section's saved sort, else its automatic default for this profile's playlists and rules — decided from the
     * first rules read, like the browse screens (see [VodSortDefaults]). Nothing is looked up with a saved choice.
     */
    private fun vodSort(c: Ctx, type: MediaType, saved: kotlinx.coroutines.flow.Flow<SettingsRepository.SortMode?>) =
        saved.flatMapLatest { choice ->
            if (choice != null) flowOf(choice)
            else sectionRules(flowOf(c.profileId to c.sourceIdsFor(type)), type, customize, categoryDao, profileDao)
                .filterNotNull()
                .take(1)
                .map { r ->
                    val reads = datedContent ?: return@map VodSortDefaults.WHEN_DATED
                    try {
                        VodSortDefaults.automatic(
                            VodSortDefaults.hasVisibleDatedTitle(
                                hiddenItemCount = r.customizations.hiddenItems.size,
                                rows = { limit -> reads.datedTitles(type, r.sourceIds, r.hiddenCategoryIds, limit) },
                                visible = r::shows,
                            ),
                        )
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        VodSortDefaults.WHEN_UNDATED
                    }
                }
        }

    fun setSort(mode: SettingsRepository.SortMode) {
        viewModelScope.launch {
            when (_section.value) {
                MediaType.LIVE -> settings.setSortLive(mode)
                MediaType.MOVIE -> settings.setSortMovies(mode)
                MediaType.SERIES -> settings.setSortSeries(mode)
                MediaType.EPISODE -> { } // not applicable
            }
        }
    }

    // --- Items screen navigation ---

    private val _selectedCategory = MutableStateFlow<CustomizeCatRow?>(null)
    val selectedCategory: StateFlow<CustomizeCatRow?> = _selectedCategory.asStateFlow()

    fun openItems(row: CustomizeCatRow) { _selectedCategory.value = row }
    fun closeItems() { _selectedCategory.value = null }

    /** Data the items ViewModel needs to page the selected category. [categoryId] is null for a
     *  custom combined category (issue #87) — the items screen then pages the membership join. */
    data class ItemsCtx(val categoryId: Long?, val mediaType: MediaType, val sourceIds: List<Long>, val profileId: Long)

    fun ctxForItems(): ItemsCtx? {
        val c = ctx.value
        if (c.profileId < 0) return null
        return ItemsCtx(
            categoryId = _selectedCategory.value?.categoryId,
            mediaType = _section.value,
            sourceIds = c.sourceIdsFor(_section.value),
            profileId = c.profileId,
        )
    }

    // --- custom combined categories (issue #87) ---

    /** Creates a custom category for the selected section — the "＋ New category" pill. */
    fun createCustomCategory(name: String) {
        val pid = editableProfile() ?: return
        viewModelScope.launch {
            customize.createCustomCategory(pid, _section.value, name)
        }
    }

    /**
     * Deletes a custom combined category (issue #87). Room rows are cleared FIRST (membership +
     * manual order inside it), then the DataStore definition — so the rail never shows a half-dead
     * category. The provider items themselves are never touched.
     */
    fun deleteCustomCategory(row: CustomizeCatRow) {
        val pid = editableProfile(row) ?: return
        if (!CustomizeKeys.isCustom(row.key)) return
        viewModelScope.launch {
            val type = _section.value
            // Capture stable member keys first so deleting a destination restores any provider
            // origins those items left when they were moved here.
            val formerMemberKeys = customCategoryDao.stableItemKeys(pid, row.key).toSet()
            // 1) Room: drop the category's membership + its content_order rows (the category's own
            //    rail-order rows ride the same contextKey as the browse screens' reorder).
            customCategoryDao.clearContext(pid, type, row.key)
            contentOrderDao.clearContext(pid, type, row.key)
            // 2) DataStore: remove the definition + any hide/rename pins on it.
            customize.deleteCustomCategory(pid, type, row.key, formerMemberKeys)
        }
    }

    fun setCategoryHidden(row: CustomizeCatRow, hidden: Boolean) {
        val pid = editableProfile(row) ?: return
        viewModelScope.launch {
            customize.setCategoryHidden(pid, _section.value, row.key, hidden)
        }
    }

    /** Blank name restores the provider's original. */
    fun renameCategory(row: CustomizeCatRow, name: String?) {
        val pid = editableProfile(row) ?: return
        viewModelScope.launch {
            customize.renameCategory(pid, _section.value, row.key, name)
        }
    }

    /** Moves a category one step up/down and persists the full resulting order. */
    fun move(row: CustomizeCatRow, up: Boolean) =
        moveSingle(row, if (up) MoveKind.UP else MoveKind.DOWN)

    /** Jumps a category straight to the top or bottom of the list and persists the new order. */
    fun moveToEdge(row: CustomizeCatRow, top: Boolean) =
        moveSingle(row, if (top) MoveKind.TOP else MoveKind.BOTTOM)

    private fun moveSingle(row: CustomizeCatRow, kind: MoveKind) {
        editableProfile(row) ?: return
        val index = rows.value.indexOfFirst { it.key == row.key }
        if (index < 0) return
        moveBlock(index, index, kind)
    }

    /**
     * Shifts the contiguous block of rows [lo]..[hi] as one unit and persists the resulting order.
     * The block keeps its internal order; a move that would run off either end is a no-op.
     */
    private fun moveBlock(lo: Int, hi: Int, kind: MoveKind) {
        val pid = editableProfile() ?: return
        val reordered = moveBlock(rows.value, lo, hi, kind) ?: return
        viewModelScope.launch {
            customize.setCategoryOrder(pid, _section.value, reordered.map { it.key })
        }
    }

    fun unhideChannel(key: String) {
        val pid = editableProfile() ?: return
        if (key !in hiddenChannels.value) return // not this profile's
        viewModelScope.launch {
            customize.setItemHidden(pid, _section.value, key, "", false)
        }
    }

    // --- range (span) select: delegated to SpanSelector; persistence stays here. ---

    fun beginRange(row: CustomizeCatRow) = span.beginRange(row.key)
    fun beginMoveRange(row: CustomizeCatRow) = span.beginMoveRange(row.key)
    fun cancelRange() = span.cancel()
    fun keysInRange(endRow: CustomizeCatRow): List<String>? = span.keysInRange(endRow)

    fun applyRange(endRow: CustomizeCatRow, hidden: Boolean) {
        val pid = editableProfile(endRow) ?: return
        val keys = span.keysInRange(endRow) ?: return
        viewModelScope.launch {
            customize.setCategoriesHidden(pid, _section.value, keys, hidden)
        }
        span.cancel()
    }

    fun moveRange(endRow: CustomizeCatRow, kind: MoveKind) {
        editableProfile(endRow) ?: return
        val anchorKey = span.anchorKey.value ?: return
        val endKey = span.endKey.value ?: endRow.key
        val current = rows.value
        val anchorIndex = current.indexOfFirst { it.key == anchorKey }
        val endIndex = current.indexOfFirst { it.key == endKey }
        if (anchorIndex < 0 || endIndex < 0) return
        span.setEndKey(endKey)
        moveBlock(minOf(anchorIndex, endIndex), maxOf(anchorIndex, endIndex), kind)
    }

    val rangeSelectedKeys: StateFlow<Set<String>> = span.selectedKeys

    // --- bulk rename (issue #86) ---

    /**
     * One-shot bulk-rename flow for the current section's category rows. Every accepted rename lands
     * in ONE [CustomizationStore] write; restore clears only the selected keys' entries.
     */
    val bulk = BulkRenameSession(
        scope = viewModelScope,
        persist = { pid, renames ->
            if (pid == editableProfile()) customize.applyBulkRenames(pid, _section.value, renames)
        },
        restore = { pid, keys ->
            if (pid == editableProfile()) customize.clearCategoryNames(pid, _section.value, keys)
        },
        existingNames = { selectedKeys ->
            val pid = ctx.value.profileId
            if (pid < 0) emptySet()
            else customize.observe(pid, _section.value).first().categoryNames
                .filterKeys { it !in selectedKeys }
                .values.toSet() + rows.value.filter { it.key !in selectedKeys }.map { it.originalName }
        },
    )

    fun beginRenameRange(row: CustomizeCatRow) = span.beginRenameRange(row.key)

    /**
     * Ends the RENAME span at [endRow] and opens the bulk flow over the spanned rows' ORIGINAL
     * names. Returns null when no span is active — the caller then opens the single-row rename.
     */
    fun finishRenameRange(endRow: CustomizeCatRow): List<String>? {
        val pid = editableProfile(endRow) ?: return null
        val keys = span.finishRenameRange(endRow.key) ?: return null
        val byKey = rows.value.associateBy { it.key }
        bulk.start(pid, keys.mapNotNull { byKey[it]?.let { row -> row.key to row.originalName } })
        return keys
    }

    /** Phase 10O: goes up on every profile change; the screen starts over, closing its dialogs and locking again. */
    private val _profileStops = MutableStateFlow(0)
    val profileStops: StateFlow<Int> = _profileStops.asStateFlow()

    init {
        transitions.onChange(viewModelScope) {
            span.cancel()
            bulk.endForProfileChange()
            _selectedCategory.value = null
            _profileStops.value++
        }
    }
}
