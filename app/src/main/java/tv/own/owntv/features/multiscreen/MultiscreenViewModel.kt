package tv.own.owntv.features.multiscreen

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.repository.activeProfileSources
import tv.own.owntv.features.live.LiveKey
import tv.own.owntv.features.live.LiveRailItem
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.core.diagnostics.SafeLog

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.FlowPreview::class)
class MultiscreenViewModel(
    private val store: MultiscreenStore,
    private val channelDao: tv.own.owntv.core.database.dao.ChannelDao,
    private val sourceDao: tv.own.owntv.core.database.dao.SourceDao,
    private val categoryDao: tv.own.owntv.core.database.dao.CategoryDao,
    private val settings: tv.own.owntv.features.settings.data.SettingsRepository,
    private val favoriteDao: tv.own.owntv.core.database.dao.FavoriteDao,
    private val profileDao: tv.own.owntv.core.database.dao.ProfileDao,
    private val customize: tv.own.owntv.core.customize.CustomizationStore,
) : ViewModel() {
    /**
     * BUG-001: the profile in use now. Nothing is loaded behind this value, so it changes as soon as the profile does,
     * and it alone decides whose rules count (see [rules] and [rulesNow]).
     */
    val activeProfileId: StateFlow<Long?> = settings.activeProfileId
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** A profile and its active playlists; [sourceIds] is null until they are known, and if they cannot be read. */
    private data class Ctx(val profileId: Long, val sourceIds: List<Long>?)

    /**
     * BUG-001: started again for each profile, with no playlists at first. It used to keep the previous profile until
     * the new one's playlist query returned (for good, if that query failed), and the rules below followed it.
     */
    private val ctx: StateFlow<Ctx> = activeProfileId
        .flatMapLatest { pid ->
            if (pid == null || pid < 0) flowOf(Ctx(-1L, null))
            else flow {
                emit(Ctx(pid, null))
                emitAll(
                    activeProfileSources(settings, sourceDao)
                        .filter { it.profileId == pid }
                        .map { Ctx(pid, it.liveSourceIds) },
                )
            }.catch { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                SafeLog.w("Multiscreen", "profile playlists unavailable — Multiscreen stays empty", e)
                emit(Ctx(pid, null))
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, Ctx(-1L, null))

    /**
     * The active profile's access rules with the categories they were built from and the playlists assigned to
     * the profile; null until all are known.
     */
    private data class Policy(
        val access: MultiscreenAccess,
        val categories: List<CategoryEntity>,
        /** The profile's own playlists, by id (BUG-028: a tile's playlist comes from the same rules that admit it). */
        val profileSources: Map<Long, SourceEntity>,
    ) {
        val profileSourceIds: Set<Long> get() = profileSources.keys

        /**
         * BUG-029: a tile may stay only when the profile may watch it AND it comes from one of the profile's own
         * playlists — the store outlives a profile switch, so a non-Kids profile kept another profile's tiles.
         */
        fun keepsTile(channel: ChannelEntity): Boolean = access.allows(channel) && channel.sourceId in profileSourceIds
    }

    /**
     * BUG-001: the active profile's Live TV rules — Kids adult filter, hidden categories, hidden channels.
     * Null while a profile's rules are still loading, including right after a profile switch, so nothing
     * from the previous profile is shown or played under the new one in between — and null if they cannot
     * be read at all (fail closed: an empty Multiscreen, never the previous profile's rules).
     *
     * Never use this value directly; use [rules] or [rulesNow]. `flatMapLatest` waits for the previous profile's
     * queries to finish before it starts the new one, so a slow query can leave the previous rules here for a while.
     */
    private val policy: StateFlow<Policy?> = ctx
        .flatMapLatest { c ->
            val sourceIds = c.sourceIds
            if (c.profileId < 0 || sourceIds == null) flowOf(null)
            else flow {
                emit(null)
                emitAll(
                    combine(
                        categoryDao.observe(sourceIds.ifEmpty { listOf(-1L) }, MediaType.LIVE),
                        customize.observe(c.profileId, MediaType.LIVE),
                        profileDao.observeById(c.profileId),
                        sourceDao.observeForProfile(c.profileId),
                    ) { cats, cust, profile, sources ->
                        profile?.let {
                            Policy(MultiscreenAccess.of(c.profileId, it.isKids, cats, cust), cats, sources.associateBy { s -> s.id })
                        }
                    },
                )
            }.catch { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                SafeLog.w("Multiscreen", "profile rules unavailable — Multiscreen stays empty", e)
                emit(null)
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** BUG-001: the loaded rules, only while they belong to the profile in use now; null otherwise. For lists. */
    private val rules: Flow<Policy?> = combine(activeProfileId, policy) { profileId, p ->
        p?.takeIf { it.access.profileId == profileId }
    }.distinctUntilChanged()

    /** BUG-001: the same check as [rules], made at the moment of an action (add, replace, reorder). */
    private fun rulesNow(): Policy? = policy.value?.takeIf { it.access.profileId == activeProfileId.value }

    /**
     * The tiles to show and play: the stored channels the active profile may watch, and none until its
     * rules are known. Playback reads only this list, so a channel the profile may not watch never starts,
     * however it reached the store (Sports, a previous profile, a hide made since).
     */
    val channels: StateFlow<List<ChannelEntity>> = combine(store.channels, rules) { list, p ->
        if (p == null) emptyList() else list.filter(p::keepsTile)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val audioFocusIndex: StateFlow<Int> = store.audioFocusIndex
    internal val performance get() = store.performance

    /** The device's tile limit — the same value the store enforces, so the UI can never disagree. */
    val maxTiles: Int = store.maxTiles

    val favoriteIds: StateFlow<Set<Long>> = settings.activeProfileId
        .flatMapLatest { pid ->
            if (pid == null) flowOf(emptyList<Long>())
            else favoriteDao.observeFavoriteIds(pid, MediaType.LIVE)
        }
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /**
     * BUG-028: each tile's playlist (User-Agent, HLS preference, stream address), from the same profile rules that
     * decide which tiles are shown. It used to be loaded separately, after the first tile appeared, so that tile's
     * player was built with no playlist for its whole life.
     */
    val sources: StateFlow<Map<Long, SourceEntity>> = rules
        .map { it?.profileSources ?: emptyMap() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    init {
        // Drop the tiles the active profile may not watch from the store itself, so the grid, audio focus
        // and tile indexes all agree with what plays (profile switch, a hide, an add from Sports).
        combine(store.channels, rules.filterNotNull()) { list, p -> list.filterNot(p::keepsTile) }
            .onEach { refused -> refused.forEach { store.removeChannel(it.id) } }
            .launchIn(viewModelScope)

    }

    /**
     * Whether the active profile may put [channel] in Multiscreen (add, replace); false while its rules are still
     * loading. BUG-029: only from the active playlist selection — the same lists the picker offers (with All
     * Playlists, every playlist of the profile) — whatever path the channel came by.
     */
    fun mayShow(channel: ChannelEntity): Boolean {
        val p = rulesNow() ?: return false
        val c = ctx.value
        val sourceIds = c.sourceIds ?: return false
        return p.access.profileId == c.profileId && p.keepsTile(channel) && channel.sourceId in sourceIds
    }

    /**
     * BUG-019: the account's connection limit, read at sync (0 = unknown / unlimited). Multiscreen used to count
     * only its 4 tiles, so a 1- or 2-connection account had tiles failing or knocking each other off.
     */
    private fun connectionLimitOf(sourceId: Long): Int = rulesNow()?.profileSources?.get(sourceId)?.maxConnections ?: 0

    fun addChannel(channel: ChannelEntity): MultiscreenAddResult = when {
        !mayShow(channel) -> MultiscreenAddResult.NOT_ALLOWED
        store.isInMultiscreen(channel.id) -> MultiscreenAddResult.ADDED
        store.channels.value.size >= store.maxTiles -> MultiscreenAddResult.FULL
        MultiscreenConnections.wouldExceed(store.channels.value, channel, null, ::connectionLimitOf) -> MultiscreenAddResult.CONNECTION_LIMIT
        store.addChannel(channel) -> MultiscreenAddResult.ADDED
        else -> MultiscreenAddResult.FULL
    }

    /** Whether the tile at [index] may show [channel] instead: the profile's rules, then the playlist's limit. */
    fun replaceResult(index: Int, channel: ChannelEntity): MultiscreenAddResult {
        if (!mayShow(channel)) return MultiscreenAddResult.NOT_ALLOWED
        val tiles = store.channels.value
        val old = tiles.getOrNull(index) ?: return MultiscreenAddResult.NOT_ALLOWED
        return if (MultiscreenConnections.wouldExceed(tiles, channel, old, ::connectionLimitOf)) MultiscreenAddResult.CONNECTION_LIMIT
        else MultiscreenAddResult.ADDED
    }

    // ---- P2-E: Performance Mode ----

    val performanceMode: StateFlow<Boolean> = settings.multiscreenPerformance
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, false)

    fun setPerformanceMode(enabled: Boolean) {
        viewModelScope.launch { settings.setMultiscreenPerformance(enabled) }
    }

    /**
     * Other versions of [channel] this profile may show (see [PerformanceSiblings]); empty for a channel without a guide
     * id. Read from the database once per channel and app run.
     */
    suspend fun siblingsOf(channel: ChannelEntity): List<ChannelEntity> {
        siblingCache[channel.id]?.let { return it.filter(::mayShow) }
        val id = channel.epgChannelId?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val found = runCatching { PerformanceSiblings.of(channel, channelDao.findByEpgChannelId(id)) }.getOrDefault(emptyList())
        siblingCache[channel.id] = found
        return found.filter(::mayShow)
    }

    private val siblingCache = java.util.concurrent.ConcurrentHashMap<Long, List<ChannelEntity>>()

    fun removeChannel(channelId: Long) {
        store.removeChannel(channelId)
    }

    fun setAudioFocus(index: Int) {
        store.setAudioFocus(index)
    }

    fun clear() {
        store.clear()
    }

    fun isInMultiscreen(channelId: Long): Boolean {
        return store.isInMultiscreen(channelId)
    }

    fun moveChannel(fromIndex: Int, toIndex: Int) {
        store.moveChannel(fromIndex, toIndex)
    }

    fun swapChannels(a: Int, b: Int) {
        store.swapChannels(a, b)
    }

    fun replaceChannel(index: Int, channel: ChannelEntity): Boolean {
        if (replaceResult(index, channel) != MultiscreenAddResult.ADDED) return false
        return store.replaceChannel(index, channel)
    }

    /** Restores a tile order (Move Mode cancel). Channels the active profile may not watch are left out. */
    fun setChannels(list: List<ChannelEntity>) {
        // Fail closed (Phase 5 review of BUG-001): while the active profile's rules are not known yet, or are still
        // the previous profile's (just after a switch), a reorder is ignored instead of written unfiltered.
        val p = rulesNow() ?: return
        store.setChannels(list.filter(p::keepsTile))
    }

    fun toggleFavorite(channel: ChannelEntity) {
        viewModelScope.launch {
            val pid = settings.activeProfileId.first() ?: return@launch
            if (favoriteIds.value.contains(channel.id)) {
                favoriteDao.remove(pid, MediaType.LIVE, channel.id)
            } else {
                favoriteDao.add(tv.own.owntv.core.database.entity.FavoriteEntity(profileId = pid, mediaType = MediaType.LIVE, itemId = channel.id))
            }
        }
    }

    private val _pickerCategory = MutableStateFlow<LiveKey>(LiveKey.All)
    val pickerCategory: StateFlow<LiveKey> = _pickerCategory.asStateFlow()

    private val _pickerSearch = MutableStateFlow("")
    val pickerSearch: StateFlow<String> = _pickerSearch.asStateFlow()

    /** Categories available for the picker (including Favorites, History, All, and Folders). */
    val pickerCategories: StateFlow<List<LiveRailItem>> = rules
        .map { p ->
            if (p == null) emptyList()
            else buildList {
                add(LiveRailItem(LiveKey.Favorites, icon = OwnTVIcon.FAVORITE))
                add(LiveRailItem(LiveKey.History, icon = OwnTVIcon.HISTORY))
                add(LiveRailItem(LiveKey.All))
                // Hidden and (on a Kids profile) adult groups get no folder, as in Live TV.
                p.categories.filter(p.access::showsCategory).forEach { add(LiveRailItem(LiveKey.Folder(it.id), it.name)) }
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Paged channels for the currently selected picker category and search query. Every list — All,
     * folders, search, Favorites and History — passes the same access check, so a refused channel cannot
     * be reached by searching for it or through a favorite or a past watch.
     */
    val pickerChannels: Flow<PagingData<ChannelEntity>> = combine(
        ctx,
        rules,
        _pickerCategory,
        _pickerSearch.debounce(300).distinctUntilChanged()
    ) { c, p, key, query -> PickerArgs(c, p?.access, key, query) }
        .flatMapLatest { (c, access, key, query) ->
            val sourceIds = c.sourceIds
            if (c.profileId < 0 || sourceIds == null || access == null || access.profileId != c.profileId) return@flatMapLatest flowOf(PagingData.empty())
            // A new PagingSource per invalidation; reusing one crashed the app (see MultiscreenPickerPaging).
            // The filter runs on each fresh PagingData inside the chain, never on one already collected.
            // BUG-029: and only channels of the active playlists, whichever query produced them.
            val active = sourceIds.toHashSet()
            MultiscreenPickerPaging.pager(channelDao, c.profileId, sourceIds, key, query).flow
                .map { paging -> paging.filter { access.allows(it) && it.sourceId in active } }
        }
        .cachedIn(viewModelScope)

    private data class PickerArgs(val ctx: Ctx, val access: MultiscreenAccess?, val key: LiveKey, val query: String)

    fun setPickerCategory(key: LiveKey) {
        _pickerCategory.value = key
    }

    fun setPickerSearch(query: String) {
        _pickerSearch.value = query
    }
}
