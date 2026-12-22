@file:OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)

package tv.own.owntv.features.live

import tv.own.owntv.core.epg.displayLogoUrl
import androidx.compose.runtime.Immutable
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.cachedIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.paging.filter
import androidx.paging.map
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.features.customize.MoveTarget
import tv.own.owntv.core.epg.CatchupUrl
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.customize.applyCustomizations
import tv.own.owntv.core.customize.applyCustomizationsWithCustoms
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.ContentOrderDao
import tv.own.owntv.core.database.dao.CustomCategoryDao
import tv.own.owntv.core.database.dao.FavoriteDao
import tv.own.owntv.core.database.dao.HistoryDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.dao.existingProfileIdOrNull
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.database.entity.playStreamUrl
import tv.own.owntv.core.database.entity.resolveStreamUrl
import tv.own.owntv.core.launcher.LauncherIntegrationRepository
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.util.throttleLatest
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.parser.XtEpgEntry
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.profiles.ProfileTransitions
import tv.own.owntv.core.profiles.SectionRules
import tv.own.owntv.core.profiles.currentOnly
import tv.own.owntv.core.profiles.currentPages
import tv.own.owntv.core.profiles.sectionRules
import tv.own.owntv.core.profiles.whileProfileShown
import tv.own.owntv.core.repository.currentProfileSources
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.player.LiveLadder
import tv.own.owntv.player.LiveStreamQuirks
import tv.own.owntv.player.LiveDiagnosticsLog
import tv.own.owntv.player.OwnTVPlayer
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.core.diagnostics.SafeLog

/** Layer-2 rail selection for Live TV. */
sealed interface LiveKey {
    data object Favorites : LiveKey
    data object History : LiveKey
    /** Every channel the provider says keeps an archive. A filter over ALL, not a stored category —
     *  and independent of the guide, so it works for users with no EPG. */
    data object Catchup : LiveKey
    data object All : LiveKey
    data class Folder(val id: Long) : LiveKey
    /** A user-created combined category (issue #87); [id] is its "custom:<uuid>" customization key. */
    data class Custom(val id: String) : LiveKey
}

// Persistence for the "remember last category" toggles. The same rail model backs Live TV, Movies and
// Series, so all three view models share one encoding (stored per section in SettingsRepository).
fun LiveKey.serialize(): String = when (this) {
    LiveKey.Favorites -> "FAV"
    LiveKey.History -> "HIST"
    LiveKey.Catchup -> "CATCHUP"
    LiveKey.All -> "ALL"
    is LiveKey.Folder -> "FOLDER:$id"
    is LiveKey.Custom -> "CUSTOM:$id"
}

fun parseLiveKey(s: String): LiveKey? = when {
    s == "FAV" -> LiveKey.Favorites
    s == "HIST" -> LiveKey.History
    s == "CATCHUP" -> LiveKey.Catchup
    s == "ALL" -> LiveKey.All
    s.startsWith("FOLDER:") -> s.removePrefix("FOLDER:").toLongOrNull()?.let { LiveKey.Folder(it) }
    s.startsWith("CUSTOM:") -> LiveKey.Custom(s.removePrefix("CUSTOM:"))
    else -> null
}

/** A rail entry. Favorites/History carry an [icon] rendered inline before the title. */
@Immutable
data class LiveRailItem(val key: LiveKey, val title: String? = null, val icon: OwnTVIcon? = null)

/** Now-playing + up-next EPG for the focused channel (null entries when the guide is unavailable). */
@Immutable
data class EpgNowNext(
    val now: XtEpgEntry?,
    val next: XtEpgEntry?,
    val upcoming: List<XtEpgEntry> = emptyList(),
    val previous: XtEpgEntry? = null,
    /** Whole days of stored guide coverage for this channel (latest stop − earliest start).
     *  Null when unknown/short-EPG only. Drives the "EPG · Nd" hint in the preview metadata. */
    val coverageDays: Int? = null,
)

/**
 * PLAYER-RETRY-OVERLAY-STUCK-001: suspends until [evidence] reports playback that began after this call. A value
 * already true on arrival is the failed attempt's (an older load) and must first go false (the engine reset it for
 * a new load) before a later true counts.
 */
internal suspend fun awaitFreshPlaybackEvidence(evidence: Flow<Boolean>) {
    var reset = false
    evidence.first { now ->
        if (!now) reset = true
        now && reset
    }
}

class LiveViewModel(
    private val appContext: Context,
    private val channelDao: ChannelDao,
    private val categoryDao: CategoryDao,
    private val favoriteDao: FavoriteDao,
    private val historyDao: HistoryDao,
    private val profileDao: ProfileDao,
    private val sourceDao: SourceDao,
    private val settings: SettingsRepository,
    private val xtreamClient: XtreamClient,
    private val customize: CustomizationStore,
    private val launcherIntegrationRepository: LauncherIntegrationRepository,
    private val epgDao: tv.own.owntv.core.database.dao.EpgDao,
    private val epgSourceStore: tv.own.owntv.core.epg.EpgSourceStore,
    val player: OwnTVPlayer,
    val previewEngine: tv.own.owntv.player.LivePreviewEngine,
    private val forceMpvStore: tv.own.owntv.core.player.ForceMpvStore,
    private val contentOrderDao: ContentOrderDao,
    private val customCategoryDao: CustomCategoryDao,
    private val streamUrlResolver: tv.own.owntv.core.stalker.StreamUrlResolver,
    private val epgRepository: tv.own.owntv.core.repository.EpgRepository,
    private val externalPlayerLauncher: tv.own.owntv.core.player.ExternalPlayerLauncher,
    private val transitions: ProfileTransitions = ProfileTransitions(),
    /** PLAY-KEEPAWAKE-001: told when the fallback ladder hands a channel to its next rung, or runs out. */
    private val keepAwake: tv.own.owntv.player.PlaybackKeepAwake? = null,
) : ViewModel() {

    data class ChannelMoveState(val items: List<ChannelEntity>, val activeIndex: Int, val contextKey: String)
    private val _moveState = MutableStateFlow<ChannelMoveState?>(null)
    val moveState: StateFlow<ChannelMoveState?> = _moveState.asStateFlow()

    val livePreviewEnabled: StateFlow<Boolean> = settings.livePreviewEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** Channels pinned to mpv ("compatibility mode") — opened straight on mpv, bypassing ExoPlayer. Eagerly
     *  collected so the routing decision in [ensurePlaying] always sees the current set. Keyed by
     *  [enginePinKey], with legacy stream-URL entries still honoured (P6). */
    val forceMpvUrls: StateFlow<Set<String>> = forceMpvStore.urls
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Channels pinned the other way — to ExoPlayer — by the same toggle. Only reachable once the global
     *  setting starts channels on mpv, which is why this list did not exist before it. */
    private val forceExoUrls: StateFlow<Set<String>> = forceMpvStore.exoUrls
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Live TV's global engine order. Eagerly collected for the same reason as the pins: the routing
     *  decision in [playChannel] is synchronous and must never read a stale default. */
    val liveEnginePreference: StateFlow<tv.own.owntv.player.EnginePreference> = settings.liveEnginePreference
        .stateIn(viewModelScope, SharingStarted.Eagerly, tv.own.owntv.player.EnginePreference.EXO_FIRST)

    /** List ordering for this section (Playlist order vs A–Z), persisted in DataStore. */
    val sortMode: StateFlow<SettingsRepository.SortMode> = settings.sortLive
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsRepository.SortMode.PLAYLIST)

    fun toggleSort() {
        viewModelScope.launch {
            settings.setSortLive(
                if (sortMode.value == SettingsRepository.SortMode.PLAYLIST) SettingsRepository.SortMode.ALPHA
                else SettingsRepository.SortMode.PLAYLIST,
            )
        }
    }

    private val livePreviewAudio: StateFlow<Boolean> = settings.livePreviewAudio
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Settings → "Channel numbers": shows the provider number in the lists and the player, and enables
     *  typing one to tune. Off hides every number without touching the stored data. Eager so a playback
     *  path can read [StateFlow.value] synchronously when building its [tv.own.owntv.player.MediaMeta]. */
    val showChannelNumbers: StateFlow<Boolean> = settings.directTune
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** The "#123" the player shows under the channel name, in the top bar and on the channel card.
     *  Gating it here rather than at each call site means every playback path — Exo, mpv, Stalker —
     *  is covered by the one check, and a null simply omits the line as it did before numbers existed. */
    private fun channelNumberLabel(channel: ChannelEntity): String? =
        channel.number?.takeIf { showChannelNumbers.value }?.let { "#$it" }

    private data class Ctx(val profileId: Long, val sourceIds: List<Long>)

    // Observe the active profile's sources REACTIVELY so adding/removing a playlist refreshes Live TV
    // immediately (it used to be read once at startup, so a new playlist showed nothing until restart).
    // sourceUaMap is a lightweight side-product: sourceId → userAgent, used for synchronous play() calls
    // (playPreview, ensurePlaying) that can't do a DB lookup on the call site.
    private var sourceUaMap: Map<Long, String?> = emptyMap()
    // Full sources by id — lets the synchronous play() paths tell a Stalker source (needs play-time
    // create_link resolution) from M3U/Xtream (final URL already stored) without a DB round-trip.
    private var sourceById: Map<Long, tv.own.owntv.core.database.entity.SourceEntity> = emptyMap()

    /** This playlist's "Pre-buffer" override in seconds, or null to follow the global
     *  setting. Per-playlist because the periodic-rebuffer problem it solves belongs to a provider. */
    private fun prerollFor(sourceId: Long?): Int? =
        sourceId?.let { sourceById[it]?.livePrerollSecs }?.takeIf { it >= 0 }
    private val ctx: StateFlow<Ctx> = currentProfileSources(settings, sourceDao)
        .map { aps ->
            sourceUaMap = aps.sources.associate { it.id to it.userAgent }
            sourceById = aps.sources.associateBy { it.id }
            Ctx(aps.profileId, aps.liveSourceIds)
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, Ctx(-1L, emptyList()))

    private val folderContextKeys: StateFlow<Map<Long, String>> = ctx
        .flatMapLatest { c ->
            if (c.profileId < 0) flowOf(emptyMap())
            else categoryDao.observe(c.sourceIds, MediaType.LIVE).map { cats ->
                cats.associateBy({ it.id }, { CustomizeKeys.category(it) })
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Contexts that actually have manual-order rows (C3): only those folders pay the
     *  unindexable content_order join-sort; everything else stays on the plain indexed query. */
    private val orderedContexts: StateFlow<Set<String>> = ctx
        .flatMapLatest { c ->
            if (c.profileId < 0) flowOf(emptySet())
            else contentOrderDao.observeContextKeys(c.profileId, MediaType.LIVE).map { it.toSet() }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    private val _selected = MutableStateFlow<LiveKey>(LiveKey.All)

    /** Phase 10O Stage 6A: per-profile save/restore of the selection (created in the init after [railItems]). */
    private lateinit var selection: SectionSelection

    private val _search = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _search.asStateFlow()

    private val _previewChannel = MutableStateFlow<ChannelEntity?>(null)
    val previewChannel: StateFlow<ChannelEntity?> = _previewChannel.asStateFlow()

    /** Every guide read this screen makes, and the now/next cache that used to live here — see
     *  [LiveEpgReader]. The shift it applies is passed in at each call, so this view model stays the
     *  single place that knows a customization changed. */
    private val epgReader = LiveEpgReader(epgDao, epgSourceStore, sourceDao, xtreamClient, streamUrlResolver)

    /** Catch-up and live-rewind archive URL construction — see [LiveArchiveUrls]. */
    private val archiveUrls = LiveArchiveUrls(sourceDao, xtreamClient, streamUrlResolver, settings)

    /** Bumped when a channel's EPG mapping changes so [nowNext] reloads for the same focused channel. */
    private val epgRefresh = MutableStateFlow(0)

    // ---- "Watching" clock: the wall-clock instant actually on screen -------------------------------
    // During archive playback the HUD clock alone is misleading — it reads 10:00 while the picture is
    // yesterday at 13:00. This is that second time: the archive's own clock, advancing with playback.
    // Null whenever the picture IS the present (live edge, or a movie/episode).
    private val _watchingWallMs = MutableStateFlow<Long?>(null)
    val watchingWallMs: StateFlow<Long?> = _watchingWallMs.asStateFlow()


    /** Now/next for the focused channel — fetched (debounced) from the Xtream `get_short_epg` API.
     *  Re-read once at each programme boundary (see [NowNextClock]) so Now / Next / Later move on when a
     *  programme ends; between boundaries nothing runs. */
    val nowNext: StateFlow<EpgNowNext?> = combine(_previewChannel, epgRefresh) { ch, tick -> ch to tick }
        .debounce(350)
        .distinctUntilChanged { a, b -> a.first?.id == b.first?.id && a.second == b.second }
        .transformLatest { (ch, _) ->
            if (ch == null) {
                emit(null)
                return@transformLatest
            }
            while (true) {
                val data = epgReader.nowNext(ch, custom.value, epgOffset.value)
                emit(data)
                val changeAt = NowNextClock.nextChangeAt(data, System.currentTimeMillis()) ?: break
                delay(NowNextClock.delayUntil(changeAt, System.currentTimeMillis()))
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * "PLAYING / THEN" — what was on air at the moment being replayed. Null unless an archive is on
     * screen, so the HUD simply omits the card the rest of the time.
     *
     * Keyed on the watched instant rounded to the minute, not the raw value: [watchingWallMs] ticks
     * every second, and the answer can only change when a programme boundary is crossed. Without that
     * rounding this would hit the guide database once a second for the whole of a replay.
     */
    val archiveNowNext: StateFlow<EpgNowNext?> = combine(
        _previewChannel,
        _watchingWallMs.map { ms -> ms?.let { it / 60_000L } }.distinctUntilChanged(),
        epgRefresh,
    ) { ch, minute, _ -> Triple(ch, minute, Unit) }
        .mapLatest { (ch, minute, _) ->
            if (ch == null || minute == null) null
            else epgReader.nowNextAt(ch, minute * 60_000L, custom.value, epgOffset.value)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * The focused channel's REAL category name — resolved from its `categoryId`, NOT from whatever rail
     * item the user is currently browsing (Favorites / History / All are browse contexts, not the
     * channel's actual category). Null when the channel has no category or it can't be resolved.
     * Drives the category chip + genre-dot in the preview pane's metadata row.
     */
    val previewCategoryName: StateFlow<String?> = _previewChannel
        .mapLatest { ch -> ch?.categoryId?.let { id -> categoryDao.getById(id)?.name } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    /** This profile's hide/rename/reorder customizations for Live TV. */
    private val custom: StateFlow<SectionCustomizations> = ctx
        .currentOnly(owner = { it.profileId }, none = SectionCustomizations()) { c ->
            if (c.profileId < 0) flowOf(SectionCustomizations())
            else customize.observe(c.profileId, MediaType.LIVE)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, SectionCustomizations())

    /** Global guide shift (minutes); a per-channel override in [custom] wins over it. Changing it
     *  drops the now/next cache so the details pane reflects the new offset straight away. */
    private val epgOffset: StateFlow<Int> = settings.epgOffsetMinutes
        .onEach { epgReader.clearCache(); epgRefresh.value++ }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    /** The user's custom combined categories with live member counts — the "Move to…" dialog's list. */
    val moveTargets: StateFlow<List<MoveTarget>> = combine(ctx, custom) { c, cust -> c to cust }
        .flatMapLatest { (c, cust) ->
            if (c.profileId < 0 || cust.customCategories.isEmpty()) flowOf(emptyList())
            else customCategoryDao.observeCountsByContexts(
                c.profileId,
                MediaType.LIVE,
                cust.customCategories.map { it.id },
                c.sourceIds.ifEmpty { listOf(-1L) },
            ).map { counts ->
                cust.customCategories.map { cc ->
                    MoveTarget(
                        id = cc.id,
                        displayName = cust.categoryNames[cc.id] ?: cc.name,
                        count = counts.firstOrNull { it.contextKey == cc.id }?.count ?: 0,
                    )
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The stable key of a provider folder ([null] when the folder vanished) — the Move dialog's origin. */
    fun folderKey(id: Long): String? = folderContextKeys.value[id]

    /** Creates a custom category (issue #87) — the Move dialog's "＋ New category…" flow. */
    fun createCustomCategory(name: String) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customize.createCustomCategory(pid, MediaType.LIVE, name)
        }
    }

    /**
     * Moves (or copies, [keepInOrigin]) one channel into a custom category (issue #87). The item is
     * appended at the category's tail (maxPosition + 1). Without [keepInOrigin] the item leaves its
     * origin: a favorite row is deleted, a custom-category membership row is deleted, and a provider
     * folder is marked in movedFromOrigin — the pager chain then drops it from that folder while
     * keeping it in All / search / recent.
     */
    fun moveToCategory(itemKey: String, itemId: Long, originKey: String, targetId: String, keepInOrigin: Boolean) {
        if (targetId == originKey) return
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customCategoryDao.appendItem(pid, MediaType.LIVE, targetId, itemId)
            if (!keepInOrigin) {
                when {
                    originKey == ContentOrderEntity.FAV_CONTEXT -> favoriteDao.remove(pid, MediaType.LIVE, itemId)
                    CustomizeKeys.isCustom(originKey) -> customCategoryDao.deleteItem(pid, MediaType.LIVE, originKey, itemId)
                    else -> customize.setItemMovedFromOrigin(pid, MediaType.LIVE, itemKey, originKey, moved = true)
                }
            }
        }
    }

    /**
     * Category DB ids of the profile's hidden categories. Hiding a category used to only drop its rail
     * folder — its channels still showed in "All Channels", search and recently-watched (so hiding the
     * adult groups left them all visible under ALL). Resolving the hidden category keys to ids here lets
     * those lists filter the channels out, so hiding a group hides its channels everywhere.
     */
    // Phase 10N: null until the profile's own rules have loaded, and then nothing is listed or previewed. Always
    // collected, because the Guide and Sports start previews here while no Live TV list is showing.
    private val rules: StateFlow<SectionRules?> = sectionRules(
        ctx.map { it.profileId to it.sourceIds }, MediaType.LIVE, customize, categoryDao, profileDao,
    ).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The profile in use. Nothing is loaded behind this value, so it changes as soon as the profile does. */
    private val activeProfileId: StateFlow<Long?> = settings.activeProfileId.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The rules of the profile in use, or null while they are not known. */
    private fun rulesNow(): SectionRules? = rules.value?.takeIf { it.profileId == activeProfileId.value }

    /** Whether previews can be checked yet. A screen asks for its preview again when this becomes true. */
    val previewReady: StateFlow<Boolean> = rules.map { it != null }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * Whether the profile in use may see [channel] now: its own playlists, hidden channels and categories, and for
     * Kids no adult category and none that cannot be classified. Checked in memory, so it can be asked right before
     * a preview starts. Full-screen playback also reads the stored rules again (see [liveAccessFor]).
     */
    private fun mayShow(channel: ChannelEntity): Boolean {
        val r = rulesNow() ?: return false
        if (channel.sourceId !in r.sourceIds || !r.shows(CustomizeKeys.channel(channel), channel.categoryId)) return false
        return !r.isKids || channel.categoryId == null || channel.categoryId in r.knownCategoryIds
    }

    /** For values that belong to a profile: kept between screens, but never into the next profile. */
    private val whileShown = whileProfileShown(settings.activeProfileId)

    val railItems: StateFlow<List<LiveRailItem>> = ctx
        .currentOnly(owner = { it.profileId }, none = defaultRail) { c ->
            if (c.profileId < 0) flowOf(defaultRail)
            else combine(
                categoryDao.observe(c.sourceIds, MediaType.LIVE),
                custom,
                sortMode,
                // Catch-up sits between History and All, but ONLY when the provider actually advertises
                // an archive — otherwise every user without catch-up gets a folder that can never fill.
                channelDao.observeCatchupCount(c.sourceIds.ifEmpty { listOf(-1L) }).distinctUntilChanged(),
                profileDao.observeById(c.profileId),
            ) { cats, cust, sort, catchupCount, profile ->
                // A–Z also sorts the category folders (custom categories included); manually moved
                // categories stay pinned first. Custom categories ride the SAME customization keys,
                // so renames/hides/reorders apply to them with no extra code (#87).
                val kids = profile?.isKids != false
                val visibleCats = if (kids) cats.filterNot { tv.own.owntv.core.content.AdultCategoryClassifier.isAdult(it.name) } else cats
                val visibleCustoms = if (kids) cust.customCategories.filterNot { tv.own.owntv.core.content.AdultCategoryClassifier.isAdult(it.name) } else cust.customCategories
                val folders = visibleCats.applyCustomizationsWithCustoms(cust, visibleCustoms, alphaRest = sort == SettingsRepository.SortMode.ALPHA)
                railWithCatchup(catchupCount > 0) + folders.map { e ->
                    LiveRailItem(
                        key = e.categoryId?.let { LiveKey.Folder(it) } ?: LiveKey.Custom(e.customId!!),
                        title = e.displayName,
                    )
                }
            }
        }
        .stateIn(viewModelScope, whileShown, defaultRail)


    /**
     * Phase 10O Stage 6A (CHILD-FOLDER-COUNT-001): the key the screen shows, lists and counts — the selection only
     * while the active profile may open it (see [effectiveKey]) and its rail lists it, else All. Label, list and count
     * therefore always describe the same, authorized category.
     */
    val selectedKey: StateFlow<LiveKey> = combine(_selected, rules, railItems) { key, r, rail ->
        effectiveKey(key, r).let { e -> if ((e is LiveKey.Folder || e is LiveKey.Custom) && rail.none { it.key == e }) LiveKey.All else e }
    }.stateIn(viewModelScope, whileShown, LiveKey.All)

    val channels: Flow<PagingData<ChannelEntity>> = combine(
        _selected,
        rules,
        _search.map { it.trim() }.debounce(300).distinctUntilChanged(),
        sortMode,
    ) { key, rules, query, sort -> Args(key, rules, query, sort) }
        // Rebuild the pager when a folder gains/loses manual order (C3): the fast-path plain
        // PagingSource doesn't observe content_order, so the switch must recreate it.
        .combine(orderedContexts) { args, _ -> args }
        .currentPages(owner = { it.rules?.profileId }) { (chosenKey, rules, query, sort) ->
            if (rules == null) return@currentPages flowOf()
            val c = Ctx(rules.profileId, rules.sourceIds)
            // Phase 10O Stage 6A: a folder or custom category the active profile may not open is never queried.
            val key = effectiveKey(chosenKey, rules)
            // Customizations are applied to each fresh PagingData inside the pager chain — a PagingData
            // that the UI already collected must never be re-transformed (Paging forbids re-collection,
            // which is why hiding a channel used to crash). A customization change re-creates the pager.
            Pager(PagingConfig(pageSize = 80, prefetchDistance = 40, initialLoadSize = 120, maxSize = 400)) {
                pagingSource(key, c, query, sort)
            }.flow.map { paging ->
                val cust = rules.customizations
                val hiddenCats = rules.hiddenCategoryIds
                val movedFrom = cust.movedFromOrigin
                if (cust.hiddenItems.isEmpty() && cust.itemNames.isEmpty() && hiddenCats.isEmpty() && movedFrom.isEmpty()) paging
                else paging
                    .filter { ch ->
                        CustomizeKeys.channel(ch) !in cust.hiddenItems &&
                        (ch.categoryId == null || ch.categoryId !in hiddenCats) &&
                            // Moved-out items leave ONLY their origin folder (they stay in All/search).
                            (movedFrom[CustomizeKeys.channel(ch)]?.let { origin ->
                                key !is LiveKey.Folder || origin != folderContextKeys.value[key.id]
                            } ?: true)
                    }
                    .map { ch -> cust.itemNames[CustomizeKeys.channel(ch)]?.let { ch.copy(name = it) } ?: ch }
            }
        }
        .cachedIn(viewModelScope)

    private data class Args(val key: LiveKey, val rules: SectionRules?, val query: String, val sort: SettingsRepository.SortMode)

    /** Hide the focused channel from all lists (undo via Settings → Customize → Hidden channels). */
    fun hideChannel(channel: ChannelEntity) {
        if (_previewChannel.value?.id == channel.id) stopPreview()
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customize.setItemHidden(pid, MediaType.LIVE, CustomizeKeys.channel(channel), channel.name, true)
        }
    }

    /** Rename the channel for this profile (blank restores the provider's name). */
    fun renameChannel(channel: ChannelEntity, newName: String?) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customize.renameItem(pid, MediaType.LIVE, CustomizeKeys.channel(channel), newName)
        }
    }

    /** Manually map a channel to an EPG channel id (null clears the override → auto-match). */
    fun setEpgMatch(channel: ChannelEntity, epgChannelId: String?) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customize.setEpgMatch(pid, MediaType.LIVE, CustomizeKeys.channel(channel), epgChannelId)
            // The matched id may have no stored programmes yet (bulk sync only keeps ids in use) —
            // top it up from the cached XMLTV, then drop the channel's stale now/next and re-fetch,
            // so the details pane reflects the new match immediately instead of after a restart.
            val id = epgChannelId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (id != null) runCatching { epgRepository.storeProgrammesForIdsFromCache(setOf(id)) }
            epgReader.invalidate(channel.id)
            epgRefresh.value++
        }
    }

    /** The current manual EPG id for a channel, or null if auto-matched. */
    fun currentEpgMatch(channel: ChannelEntity): String? = custom.value.epgMatches[CustomizeKeys.channel(channel)]

    /** Shift this channel's guide by [minutes] (null → follow the global EPG offset). */
    fun setEpgShift(channel: ChannelEntity, minutes: Int?) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            val key = CustomizeKeys.channel(channel)
            customize.setEpgShift(pid, MediaType.LIVE, key, minutes)
            // The guide read takes the shift off `custom` — let the DataStore edit reach it before refreshing.
            kotlinx.coroutines.withTimeoutOrNull(1_000) { custom.first { it.epgShifts[key]?.toIntOrNull() == minutes } }
            epgReader.invalidate(channel.id) // the cached now/next was built on the old shift
            epgRefresh.value++
        }
    }

    /** The channel's own guide shift in minutes, or null when it follows the global offset. */
    fun currentEpgShift(channel: ChannelEntity): Int? =
        tv.own.owntv.core.epg.EpgShift.overrideFor(custom.value, channel)

    /** The global guide shift, shown as the per-channel dialog's "follow global" default. */
    fun globalEpgShift(): Int = epgOffset.value

    /** Distinct EPG channels for the "Match EPG" picker (across the profile's playlists + EPG feeds),
     *  ranked so guide channels resembling [channelName] come first instead of a plain A-Z list. */
    suspend fun availableEpgChannels(channelName: String, query: String): List<tv.own.owntv.core.database.entity.EpgChannelEntity> {
        if (currentProfileId() == null) return emptyList()
        return epgReader.availableEpgChannels(channelName, query, ctx.value.sourceIds)
    }

    val count: StateFlow<Int> = combine(selectedKey, rules) { key, rules -> key to rules }
        .currentOnly(owner = { it.second?.profileId }, none = 0) { (key, rules) ->
            if (rules == null) flowOf(0)
            // C2: cap live COUNT re-runs during bulk sync
            else countFlow(effectiveKey(key, rules), rules).throttleLatest()
        }
        .stateIn(viewModelScope, whileShown, 0)

    val favoriteIds: StateFlow<Set<Long>> = ctx
        .currentOnly(owner = { it.profileId }, none = emptyList()) { favoriteDao.observeFavoriteIds(it.profileId, MediaType.LIVE) }
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    val recentlyWatched: StateFlow<List<ChannelEntity>> = rules
        .currentOnly(owner = { it?.profileId }, none = emptyList()) { rules ->
            if (rules == null) flowOf(emptyList())
            else channelDao.recentlyWatched(rules.profileId, 20).map { list -> list.visibleBy(rules) }
        }
        .stateIn(viewModelScope, whileShown, emptyList())

    /** The channels these rules show, under the profile's own names for them. */
    private fun List<ChannelEntity>.visibleBy(rules: SectionRules): List<ChannelEntity> =
        filter { rules.shows(CustomizeKeys.channel(it), it.categoryId) }
            .map { ch -> rules.customizations.itemNames[CustomizeKeys.channel(ch)]?.let { ch.copy(name = it) } ?: ch }

    fun select(key: LiveKey) {
        if (::selection.isInitialized) selection.choose(key) else _selected.value = key
    }

    fun selectCategory(categoryId: Long) {
        select(LiveKey.Folder(categoryId))
    }

    init {
        // Remember the selected category per profile (Phase 10O Stage 6A, see SectionSelection). Gated by
        // "Remember last category — Live TV" (Settings → Browsing & lists), on by default.
        selection = SectionSelection(
            scope = viewModelScope,
            section = MediaType.LIVE,
            selected = _selected,
            settings = settings,
            transitions = transitions,
            rules = rules,
            railItems = { railItems },
            remember = settings.rememberCategoryLive,
        )
        selection.start()
        // Persist the last focused/interacted channel (debounced), and restore it once at startup so opening
        // Live TV lands focus back on it. Restore leaves the preview disarmed (no auto-preview on launch).
        // The restore is gated by the "Remember last item — Live TV" setting so users who want each category
        // to start at the top don't also get yanked to a saved channel on re-entry. The category restore
        // above is a separate toggle ("Remember last category — Live TV").
        // Phase 10O Stage 6A (PROFILE-BROWSE-ISOLATION-001): per profile, and the profile is taken with the channel —
        // before the debounce — so a channel focused just before a switch is never remembered for the next profile.
        viewModelScope.launch {
            _previewChannel.drop(1).filterNotNull().mapNotNull { ch -> rules.value?.profileId?.let { it to ch.id } }
                .debounce(800).distinctUntilChanged()
                .collect { (pid, id) -> settings.setLastLiveChannel(pid, id) }
        }
        viewModelScope.launch {
            if (!settings.rememberLastLive.first()) return@launch
            val epoch = transitions.epoch
            val pid = settings.activeProfileId.first()
            if (pid < 0) return@launch
            val own = kotlinx.coroutines.withTimeoutOrNull(15_000) { rules.first { it?.profileId == pid } } ?: return@launch
            val savedId = settings.lastLiveChannel(pid, adoptLegacy = !own.isKids)
            if (savedId > 0 && _previewChannel.value == null) {
                // Shown only if this profile may still see it (playlists, hidden items/categories, Kids rules).
                channelDao.getById(savedId)?.let {
                    if (epoch == transitions.epoch && _previewChannel.value == null && mayShow(it)) _previewChannel.value = it
                }
            }
        }
    }

    fun setSearchQuery(query: String) {
        _search.value = query
    }

    fun onChannelFocused(channel: ChannelEntity) {
        _previewArmed.value = true // a real user focus — the in-pane preview may now play
        _previewChannel.value = channel
    }

    // The in-pane preview only plays once the user has actually focused a channel — so restoring the last
    // focused channel on startup positions focus & the details pane WITHOUT auto-previewing on launch (#6).
    private val _previewArmed = MutableStateFlow(false)
    val previewArmed: StateFlow<Boolean> = _previewArmed.asStateFlow()


    /** In-pane preview playback (no history) — triggered by the UI after the focus settles. Runs on the
     *  lightweight ExoPlayer engine (fast HLS start), not mpv; the full/fullscreen player stays on mpv. */
    // The Stalker `cmd` whose (freshly-resolved) URL is currently loaded in previewEngine. Stalker
    // resolves cmd→URL per play, so the engine's currentUrl is the resolved link, not the cmd — this
    // tracks the cmd identity so re-focus/promote can tell "same channel" without re-resolving.
    private var stalkerPreviewCmd: String? = null

    /** Phase 8A: every delayed / in-flight live tune, so each exit cancels all of it (see [LiveTuneJobs]). */
    private val tuneJobs = LiveTuneJobs<ChannelEntity>()

    private var stalkerPreviewJob: Job?
        get() = tuneJobs.stalkerPreview
        set(value) { tuneJobs.stalkerPreview = value }

    // ---- PERF-007 / BUG-010: what the full-screen player says while a channel connects or fails ----------

    private val tuneFeedback = tv.own.owntv.player.LiveTuneFeedback()
    private val _tuneStatus = MutableStateFlow(tv.own.owntv.player.LiveTuneStatus())
    /** Progressive connecting/recovering text and Stalker link failures for the full-screen HUD. */
    val tuneStatus: StateFlow<tv.own.owntv.player.LiveTuneStatus> = _tuneStatus.asStateFlow()
    private var tuneStatusJob: Job? = null

    private fun feedbackNow(): Long = android.os.SystemClock.elapsedRealtime()

    /** Whether the engine on screen is buffering (after the first frame that means re-buffering or reconnecting). */
    private fun engineBuffering(): Boolean =
        if (_liveOnExo.value) previewEngine.state.value == tv.own.owntv.player.LivePreviewEngine.State.LOADING
        else player.buffering.value

    private fun publishTuneStatus() {
        val next = tuneFeedback.status(feedbackNow(), engineBuffering())
        if (_tuneStatus.value != next) _tuneStatus.value = next
    }

    /** A new full-screen tune: the previous channel's words and failure go, and the ticker runs. */
    private fun beginTuneFeedback(): Int {
        cancelLateOpen() // PLAYER-RETRY-OVERLAY-STUCK-001: the previous tune's late-open wait ends with it
        val token = tuneFeedback.begin(feedbackNow())
        publishTuneStatus()
        if (tuneStatusJob?.isActive != true) {
            tuneStatusJob = viewModelScope.launch {
                while (true) {
                    delay(tv.own.owntv.player.LiveTuneFeedback.TICK_MS)
                    publishTuneStatus()
                }
            }
        }
        return token
    }

    /** Leaving full-screen playback: no outstanding lookup or watcher may report into the HUD any more. */
    private fun endTuneFeedback() {
        cancelLateOpen() // PLAYER-RETRY-OVERLAY-STUCK-001: nothing on screen is left to clear
        tuneFeedback.end()
        tuneStatusJob?.cancel()
        tuneStatusJob = null
        _tuneStatus.value = tv.own.owntv.player.LiveTuneStatus()
        player.liveNoVideoHandoff = null // BUG-008: mpv's no-video check is mpv's own again
    }

    /**
     * BUG-010: a Stalker link lookup failed for the channel being tuned (token [token]). The engine never got a URL,
     * so it cannot report anything itself: stop whatever is still playing (the previous channel must not keep
     * playing under this channel's name) and show the portal error with Retry. Ignored when the customer has moved
     * on, so an old channel's failure never lands on the new one.
     */
    private fun onStalkerLinkFailed(channel: ChannelEntity, token: Int, error: Throwable, onExo: Boolean) {
        if (_previewChannel.value?.streamUrl != channel.streamUrl || _liveOnExo.value != onExo) return
        val failure = tv.own.owntv.player.StalkerLinkFailures.classify(error)
        if (!tuneFeedback.onFailed(token, failure)) return
        val cause = failure.reason?.name ?: "unknown"
        engineLog("'${channel.name}' - no stream link from the portal ($cause)")
        recordLadderEvent(tv.own.owntv.player.PlayerFailureReason.LIVE_NO_FALLBACK, channel, "stream link failed: $cause")
        if (onExo) {
            exoOutcomeJob?.cancel()
            previewEngine.releaseDecoderForUhd()
            previewEngine.stop()
        } else {
            mpvOutcomeJob?.cancel()
            player.stop()
        }
        publishTuneStatus()
    }

    /** BUG-010: Retry on a link failure, a fresh tune of the channel on screen (a new lookup) the customer asked for. */
    fun retryTune() {
        val channel = _previewChannel.value ?: return
        ensurePlaying(channel)
    }

    // C-3 (§5.4.1): the live-reconnect URL provider installed on both engines while a Stalker live
    // channel plays, so a mid-session stream-death re-resolves a fresh create_link instead of looping
    // on the expired URL. Null for M3U/Xtream (their URLs are stable). The cmd it resolves is tracked
    // here so the provider always re-resolves the CURRENT channel even after a zap.
    @Volatile private var stalkerReconnectCmd: String? = null
    private val stalkerReconnectProvider = tv.own.owntv.core.stalker.ReconnectUrlProvider {
        val cmd = stalkerReconnectCmd ?: return@ReconnectUrlProvider null
        val channel = _previewChannel.value ?: return@ReconnectUrlProvider null
        val source = sourceById[channel.sourceId] ?: sourceDao.getById(channel.sourceId)
        if (!streamUrlResolver.needsResolve(source)) return@ReconnectUrlProvider null
        runCatching { streamUrlResolver.resolve(source!!, cmd) }
            .onFailure { tv.own.owntv.core.diagnostics.SafeLog.w(ENGINE_TAG, "stalker reconnect re-resolve failed '${channel.name}'", it) }
            .getOrNull()
    }

    /** Install the reconnect provider on both engines for a Stalker [cmd], or clear it (null). */
    private fun setStalkerReconnect(cmd: String?) {
        stalkerReconnectCmd = cmd
        val provider = if (cmd != null) stalkerReconnectProvider else null
        previewEngine.reconnectUrlProvider = provider
        player.reconnectUrlProvider = provider
    }

    // True while the in-pane preview is suppressed because the provider allows one stream at a time and
    // that stream is already in use (full-screen playback). The pane says so instead of sitting silently
    // dead — otherwise "no preview" looks like a broken channel (F31).
    private val _previewBlockedSingleSession = MutableStateFlow(false)
    val previewBlockedSingleSession: StateFlow<Boolean> = _previewBlockedSingleSession.asStateFlow()

    /**
     * BUG-032: the address [playPreview] tunes for [channel], to tell the engine's own stream from an earlier one; null
     * for a Stalker channel (its address is minted at tune time) or an unknown playlist.
     */
    /**
     * Phase 10H review of BUG-032: whether the preview engine is on [channel] now. Every preview tune records the
     * channel's content key in the engine's meta (Stalker included), so this needs no address; a channel without a
     * key falls back to the address, and when neither is known the answer is "no" (an unrelated stream must never
     * count as this tune's start).
     */
    fun previewIsOn(channel: ChannelEntity): Boolean {
        val key = mpvPinKey(channel)
        if (key != null) return previewEngine.currentMeta.value.contentKey == key
        val url = previewTargetUrl(channel) ?: return false
        return previewEngine.currentUrl == url
    }

    fun previewTargetUrl(channel: ChannelEntity): String? {
        val source = sourceById[channel.sourceId] ?: return null
        if (streamUrlResolver.needsResolve(source)) return null
        return tuneUrl(channel, source)
    }

    /**
     * The profile's own rules ([mayShow]) and [mayStart] (Sports' rules, BUG-025) are asked now and again after a
     * Stalker link lookup, right before the stream starts: the profile can change during the lookup.
     */
    fun playPreview(channel: ChannelEntity, mayStart: () -> Boolean = { true }) {
        if (!mayStart() || !mayShow(channel)) return
        // Don't touch the engine while it's promoted to full-screen. Clicking OK before the in-pane preview's
        // focus-delay fires would otherwise let this late preview call re-mute the now-full-screen stream
        // (preview audio is off) — so full-screen would play with no sound. ensurePlaying() sets liveOnExo
        // the instant OK is pressed, before this can run.
        if (_liveOnExo.value) return
        // BUG-006: this request supersedes any Stalker link lookup still running for an earlier focus.
        val request = tuneJobs.previewRequest()
        stalkerPreviewJob?.cancel()
        val source = sourceById[channel.sourceId]
        if (streamUrlResolver.needsResolve(source)) { playPreviewStalker(channel, source!!, request, mayStart); return }
        val targetUrl = tuneUrl(channel, source)
        // A one-session panel counts the muted preview as the account's single stream, so previewing while
        // mpv is playing full-screen locks the user's own playback out. Browsing stays silent there.
        if (player.hasActiveStream && LiveStreamQuirks.isSingleSession(targetUrl)) {
            _previewBlockedSingleSession.value = true
            return
        }
        _previewBlockedSingleSession.value = false
        // Already previewing this channel (e.g. re-focus)? Just re-apply the preview mute, no reload.
        if (previewEngine.currentUrl == targetUrl &&
            previewEngine.state.value != tv.own.owntv.player.LivePreviewEngine.State.ERROR
        ) {
            previewEngine.setMuted(!livePreviewAudio.value)
            return
        }
        stalkerPreviewCmd = null
        setStalkerReconnect(null) // non-Stalker: URLs are stable, replay on reconnect
        previewEngine.play(
            targetUrl, muted = !livePreviewAudio.value,
            meta = tv.own.owntv.player.MediaMeta(title = channel.name, subtitle = channelNumberLabel(channel), logoUrl = channel.displayLogoUrl, contentKey = mpvPinKey(channel)),
            userAgent = sourceUaMap[channel.sourceId],
            prerollSecsOverride = prerollFor(channel.sourceId),
            httpHeaders = channel.httpHeaders,
            drmConfig = channel.drmConfig,
        )
    }

    /** Stalker preview: same "already-previewing → just re-mute" shortcut keyed by the cmd, else
     *  resolve the cmd to a real URL (create_link) and load it. Async because resolution is a network call. */
    private fun playPreviewStalker(channel: ChannelEntity, source: tv.own.owntv.core.database.entity.SourceEntity, request: Int, mayStart: () -> Boolean) {
        // BUG-005: "already previewing" only while the engine still holds a stream — after a stop the cmd is stale.
        if (stalkerPreviewCmd == channel.streamUrl && previewEngine.currentUrl != null &&
            previewEngine.state.value != tv.own.owntv.player.LivePreviewEngine.State.ERROR
        ) {
            previewEngine.setMuted(!livePreviewAudio.value)
            return
        }
        stalkerPreviewJob?.cancel()
        val epoch = transitions.epoch
        stalkerPreviewJob = viewModelScope.launch {
            val url = runCatching { streamUrlResolver.resolve(source, channel.streamUrl) }
                .onFailure { tv.own.owntv.core.diagnostics.SafeLog.w(ENGINE_TAG, "stalker preview resolve failed '${channel.name}'", it) }
                .getOrNull() ?: return@launch
            if (_liveOnExo.value) return@launch // promoted to fullscreen while resolving
            if (!tuneJobs.isCurrentPreview(request)) return@launch // BUG-006: focus moved on (or stopped) meanwhile
            // BUG-025: the profile or its rules changed during the lookup.
            if (epoch != transitions.epoch || !mayStart() || !mayShow(channel)) return@launch
            if (player.hasActiveStream && LiveStreamQuirks.isSingleSession(url)) { // see playPreview
                _previewBlockedSingleSession.value = true
                return@launch
            }
            _previewBlockedSingleSession.value = false
            stalkerPreviewCmd = channel.streamUrl
            setStalkerReconnect(channel.streamUrl) // C-3: re-resolve on reconnect if the URL expires
            previewEngine.play(
                url, muted = !livePreviewAudio.value,
                meta = tv.own.owntv.player.MediaMeta(title = channel.name, subtitle = channelNumberLabel(channel), logoUrl = channel.displayLogoUrl, contentKey = mpvPinKey(channel)),
                userAgent = source.userAgent,
                prerollSecsOverride = prerollFor(channel.sourceId),
                httpHeaders = channel.httpHeaders,
                drmConfig = channel.drmConfig,
            )
        }
    }

    // The ordered channel list the player zaps within (CH+/CH-, D-pad up/down) and shows in the
    // left-hand overlay. This is playback CONTEXT: the Favorites/History/All/folder/custom rail that
    // launched the channel, or a provider category explicitly selected in the in-player browser.
    // `channel.categoryId` remains metadata and is used only when a caller has no browse context.
    private var zapList: List<ChannelEntity> = emptyList()
    private val _canZap = MutableStateFlow(false)
    val canZap: StateFlow<Boolean> = _canZap.asStateFlow()
    // The opened channel list, exposed so the in-player channel-list overlay can show & jump within it.
    private val _zapChannels = MutableStateFlow<List<ChannelEntity>>(emptyList())
    val zapChannels: StateFlow<List<ChannelEntity>> = _zapChannels.asStateFlow()
    /** Heading for the left overlay — the name of the active playback browse context. */
    private val _zapListTitle = MutableStateFlow<String?>(null)
    val zapListTitle: StateFlow<String?> = _zapListTitle.asStateFlow()
    /** The rail the zap list came from, for the built-in ones (Favorites / History / All) whose names are
     *  UI strings rather than provider data and so can never appear in [zapListTitle]. */
    private val _zapListKey = MutableStateFlow<LiveKey?>(null)
    val zapListKey: StateFlow<LiveKey?> = _zapListKey.asStateFlow()
    /** Provider category selected in the in-player browser, or null for a synthetic/caller-owned rail. */
    private var zapCategoryId: Long? = null
    private var zapArmed = false

    // --- Category browser (second Left press shows all categories) ---
    private val _showCategoryBrowser = MutableStateFlow(false)
    val showCategoryBrowser: StateFlow<Boolean> = _showCategoryBrowser.asStateFlow()

    /** Categories for the category browser (with customizations applied). */
    val browserCategories: StateFlow<List<Pair<CategoryEntity, String>>> = rules
        .currentOnly(owner = { it?.profileId }, none = emptyList()) { rules ->
            if (rules == null) flowOf(emptyList())
            // Phase 10N: without adult categories for Kids, as in the Live TV category list.
            else categoryDao.observe(rules.sourceIds, MediaType.LIVE).map { cats ->
                cats.filter { it.id !in rules.hiddenCategoryIds }.applyCustomizations(rules.customizations)
            }
        }
        .stateIn(viewModelScope, whileShown, emptyList())

    fun showCategories() { _showCategoryBrowser.value = true }
    fun hideCategoryBrowser() { _showCategoryBrowser.value = false }

    /** Load channels for an arbitrary category into the zap list. */
    fun loadChannelsForCategory(categoryId: Long) {
        zapListJob?.cancel()
        zapListJob = viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            val ctxKey = folderContextKeys.value[categoryId] ?: ""
            val epoch = transitions.epoch
            val raw = channelDao.snapshotByCategoryManual(categoryId, pid, ctxKey, ZAP_LIST_LIMIT)
            val rules = rulesNow()
            if (epoch != transitions.epoch || rules == null) return@launch
            val list = raw.filter { rules.shows(CustomizeKeys.channel(it), it.categoryId) }
            // An empty category would leave the user on a blank overlay with nothing focusable, so
            // keep the browser open and let them pick another one instead.
            if (list.isEmpty()) return@launch
            zapCategoryId = categoryId
            zapArmed = true
            zapList = list
            _zapChannels.value = list
            // CH+/- and the channel-list button read this; without it they keep acting on the
            // previously loaded category.
            _canZap.value = list.size > 1
            _zapListTitle.value = categoryDao.getById(categoryId)?.name
            _zapListKey.value = null
            _showCategoryBrowser.value = false
        }
    }
    private var zapListJob: Job? = null

    /** Rebuild [zapList] from [channel]'s own provider category. No-op while zapping inside the same
     *  category (the list is already right), so CH+/CH- stays a pure in-memory step. */
    private fun armZapList(channel: ChannelEntity) {
        if (zapArmed && channel.categoryId == zapCategoryId && zapList.any { it.id == channel.id }) return
        zapListJob?.cancel()
        val epoch = transitions.epoch
        zapListJob = viewModelScope.launch {
            val catId = channel.categoryId
            val pid = currentProfileId()
            val raw = withContext(Dispatchers.IO) {
                if (catId != null && pid != null) {
                    channelDao.snapshotByCategoryManual(catId, pid, folderContextKeys.value[catId] ?: "", ZAP_LIST_LIMIT)
                } else {
                    // No category on this row (hand-made M3U entries) — fall back to All Channels.
                    channelDao.snapshotAll(ctx.value.sourceIds.ifEmpty { listOf(-1L) }, ZAP_LIST_LIMIT)
                }
            }
            // Same hide/rename treatment the browsing lists get, so the overlay matches what the user sees.
            rules.first { it != null } // a channel started right after launch: its list waits for the rules
            val rules = rulesNow()
            if (epoch != transitions.epoch || rules == null) return@launch
            val list = raw.visibleBy(rules)
            zapCategoryId = catId
            zapArmed = true
            zapList = list
            _zapChannels.value = list
            _canZap.value = list.size > 1
            _zapListTitle.value = (catId?.let { categoryDao.getById(it)?.name })?.takeIf { it.isNotBlank() }
            _zapListKey.value = null
        }
    }

    /** The profile's recently-watched channels, for the right-hand in-player history overlay. */
    suspend fun historyChannels(limit: Int = HISTORY_LIST_LIMIT): List<ChannelEntity> {
        val pid = currentProfileId() ?: return emptyList()
        val watched = channelDao.recentlyWatched(pid, limit).first()
        val rules = rulesNow()?.takeIf { it.profileId == pid } ?: return emptyList()
        return watched.visibleBy(rules)
    }

    /** Bumped every time we start a new rebuild OR cancel one. The background rebuild coroutine
     *  captures this at start; before publishing its result it verifies the captured generation
     *  still equals [zapRebuildGeneration]. Older builds therefore cannot overwrite the live
     *  fields after a newer navigation, a newer numeric tune, or a CH+/- fallback. */
    private var zapRebuildGeneration: Long = 0L
    private var zapRebuildJob: Job? = null

    /** Fallback CH+/CH- anchor for the window during which the tuned channel is NOT yet in
     *  [zapList]. Set right before [playChannel] for a numeric tune so the user can still navigate
     *  via CH+/- while the bounded window rebuilds in the background. Cleared when:
     *   - the rebuild publishes successfully (the new list contains the tuned channel),
     *   - normal navigation replaces the playing channel (via [cancelPendingZapRebuild]),
     *   - CH+/- resolves through the saved anchor (fallback consumption).
     *  The list reference + index pair is stored together so a concurrent `zapList` replacement
     *  can't silently redirect CH+/- to an unrelated channel. */
    private data class PendingDirectTuneZapContext(
        val targetChannelId: Long,
        val previousList: List<ChannelEntity>,
        val previousIndex: Int,
    )
    private var pendingDirectTuneZapContext: PendingDirectTuneZapContext? = null

    /** True when full-screen is running on the **ExoPlayer** engine (a promoted preview) rather than mpv.
     *  The shell renders the ExoPlayer surface instead of mpv's when this is set. */
    private val _liveOnExo = MutableStateFlow(false)
    val liveOnExo: StateFlow<Boolean> = _liveOnExo.asStateFlow()

    // Apply the "Preview audio" toggle to a preview that is ALREADY playing — it used to take effect only
    // on the next tune, so turning it off left the current channel audible until focus moved. Never while
    // promoted to full-screen (_liveOnExo): that stream is meant to be heard.
    // Declared HERE, below _liveOnExo/previewEngine: viewModelScope is Main.immediate, so this collector
    // starts inline during construction and must not touch a property initialized further down the class.
    init {
        viewModelScope.launch {
            livePreviewAudio.collect { on ->
                if (!_liveOnExo.value && previewEngine.currentUrl != null) previewEngine.setMuted(!on)
            }
        }
    }

    /** Called when anything OTHER than a promoted live channel takes over full-screen (a movie/episode,
     *  catch-up, an EPG/search channel — all play on mpv). Clears the ExoPlayer flag so the shell renders
     *  mpv's surface (not the leftover live channel) and stops the preview so it doesn't hold a connection. */
    /** Back out of full-screen to the Live screen: we're no longer full-screen on ExoPlayer, so the preview
     *  pane may re-take the engine (and re-apply the preview mute) on the next focus. Keeps the stream
     *  playing (no stop) — just clears the flag so [playPreview] works again. */
    fun onFullscreenExited() {
        // BUG-002/004: no CH+/CH− tune still waiting out its delay, and no mpv handoff, may land after leaving.
        tuneJobs.onFullscreenExit()
        endTuneFeedback() // PERF-007: no connecting text or link failure outlives full screen
        _liveOnExo.value = false
        // Leaving the player ends its playback session, and with it any one-tap stereo recovery.
        previewEngine.endStereoRecoverySession()
        // Leaving full-screen ends the rewind: the archive stream is torn down with the player, and the
        // 1 Hz "behind live" ticker would otherwise keep running against nothing for the rest of the session.
        clearTimeshift()
        // With the in-pane preview enabled, the preview pane re-takes the ExoPlayer engine on the next
        // focus and re-applies the preview mute — so we can leave it running here. But when live preview
        // is OFF, nothing ever re-takes it, and the engine would keep decoding the (unmuted) channel's
        // audio in the background after exit. Stop it so leaving fullscreen actually silences the stream.
        if (!livePreviewEnabled.value) {
            exoOutcomeJob?.cancel()
            stalkerPreviewJob?.cancel()
            stalkerPreviewCmd = null
            setStalkerReconnect(null)
            previewEngine.stop()
        }
    }

    fun clearLiveOnExo() {
        previewEngine.endStereoRecoverySession() // another item takes over full-screen: session over
        tuneJobs.onStop() // Phase 8A: every pending live tune, watcher and handoff ends with live playback
        endTuneFeedback()
        exoOutcomeJob?.cancel()
        stalkerPreviewJob?.cancel()
        stalkerPreviewCmd = null
        setStalkerReconnect(null) // catch-up/VOD-style mpv takes over — no live-reconnect re-resolve
        _liveOnExo.value = false
        previewEngine.stop()
    }

    /** The most-recently-watched live channel for the active profile (for "resume last channel"). Waits
     *  for the profile to be known, then reads the newest watch-history row. Null if there is none. */
    suspend fun lastWatchedLiveChannel(): ChannelEntity? {
        val pid = ctx.first { it.profileId >= 0 }.profileId
        return channelDao.recentlyWatched(pid, 1).first().firstOrNull()
    }

    /** Final startup/deep-entry visibility check, including profile source and Customize policy. */
    suspend fun isVisibleToActiveProfile(channel: ChannelEntity): Boolean {
        val current = ctx.first { it.profileId >= 0L }
        if (channel.sourceId !in current.sourceIds) return false
        if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(current.profileId, channel.categoryId, profileDao, categoryDao)) return false
        val customizations = customize.observe(current.profileId, MediaType.LIVE).first()
        if (CustomizeKeys.channel(channel) in customizations.hiddenItems) return false
        val category = channel.categoryId?.let { categoryDao.getById(it) }
        return category == null || CustomizeKeys.category(category) !in customizations.hiddenCategories
    }

    /** Open a channel fullscreen, preserving the browse context it was launched from. The channel's
     *  provider category is metadata (used by [previewCategoryName]); it must not replace Favorites,
     *  History, All, a custom category, or the provider folder the user is actually browsing. */
    fun watchFullscreen(channel: ChannelEntity, list: List<ChannelEntity>) {
        // Opened with no browse list behind it — the catch-up programme dialog does exactly this. Without
        // a zap list, CH+/CH− and the channel-list button are dead for the rest of the session, so rebuild
        // the channel's own category the way the Guide/Search path does.
        if (list.none { it.id == channel.id }) {
            armZapList(channel)
            _zapListKey.value = null
            ensurePlaying(channel)
            return
        }
        zapListJob?.cancel()
        zapList = list
        _zapChannels.value = list
        _canZap.value = list.size > 1
        val key = effectiveKey(_selected.value, rules.value)
        zapCategoryId = (key as? LiveKey.Folder)?.id
        zapArmed = true
        _zapListTitle.value = railItems.value.firstOrNull { it.key == key }?.title
        // Built-in rails (Favorites / History / All) carry no title — their labels are UI strings. Hand the
        // key out so the overlay can name them properly instead of falling back to "All channels".
        _zapListKey.value = key
        ensurePlaying(channel)
    }

    /** Tune a channel picked outside the Live TV list — the Guide, or a Search result (F05). Same as
     *  [ensurePlaying] except history is written straight away: this is a deliberate one-shot pick (you
     *  chose a channel, or "Watch channel" in a programme dialog), not the zap-through-a-category flow
     *  the history debounce exists to filter, and such a channel was not reliably landing in History.
     *
     *  Every live entry point funnels through here into [playChannel], so Prefer HLS, the
     *  ExoPlayer→mpv ladder, compatibility-mode pins, learned stream quirks, the per-playlist
     *  pre-buffer and the external-player toggle apply however the channel was found. */
    fun watchFromGuide(channel: ChannelEntity) {
        armZapList(channel)
        ensurePlaying(channel)
        recordLiveHistory(channel, immediate = true)
    }

    /** 4.6.0: the Guide's first OK — [channel] plays in the Guide's preview. The same tune as [watchFromGuide]
     *  (zap list, engine ladder, pins, fallbacks), but History keeps its usual delay, so channels only glanced
     *  at in the preview don't each land in Recently watched. */
    fun previewFromGuide(channel: ChannelEntity) {
        armZapList(channel)
        ensurePlaying(channel)
    }

    /** Zap to the neighbouring channel ([delta] = +1 down / -1 up). Two-axis resolution:
     *
     *  1. If the currently playing channel is in the live [zapList], apply the existing wrapped
     *     delta on that list (normal navigation). [ensurePlaying] cancels any pending rebuild.
     *  2. Otherwise (the common case right after an out-of-window numeric tune, before its
     *     bounded zap list has finished rebuilding), fall back to [pendingDirectTuneZapContext]'s
     *     saved list + index so CH+/- is responsive while the rebuild is still running. The saved
     *     list is paired with its index so a concurrent `zapList` replacement can't redirect the
     *     delta to an unrelated channel. [ensurePlaying] handles cancellation of the rebuild.
     */
    fun zap(delta: Int) {
        val list = zapList
        val currentId = _previewChannel.value?.id
        val i = if (currentId != null) list.indexOfFirst { it.id == currentId } else -1
        if (i >= 0) {
            // Path 1: normal navigation on the live list.
            val nextIdx = tv.own.owntv.player.wrappedZapIndex(i, delta, list.size) ?: return
            zapTo(list[nextIdx])
            return
        }
        // Path 2: fallback via the saved pending context. The context's targetChannelId is the
        // channel we tuned to; if that no longer matches the playing channel (e.g. a newer numeric
        // tune or CH+/- already moved us), the anchor is stale — drop it and no-op.
        val ctx = pendingDirectTuneZapContext ?: return
        if (ctx.targetChannelId != currentId) {
            pendingDirectTuneZapContext = null
            return
        }
        val prev = ctx.previousList
        val nextIdx = tv.own.owntv.player.wrappedZapIndex(ctx.previousIndex, delta, prev.size) ?: run {
            pendingDirectTuneZapContext = null
            return
        }
        val next = prev[nextIdx]
        // Keep the anchor pointing at where the user now is, so a held CH+/- still chains while the
        // tune is deferred — [zapTo] moves the shown channel immediately, which would otherwise make
        // the very next press read this context as stale and stop dead.
        pendingDirectTuneZapContext = ctx.copy(targetChannelId = next.id, previousIndex = nextIdx)
        zapTo(next)
    }

    /**
     * CH+/- step: show the channel at once, open the stream once the user stops moving.
     *
     * Holding the channel key steps roughly every 170 ms, and every step used to open a stream —
     * thirteen opens in 3.6 s on a real remote. Providers answer that as abuse: a one-session Xtream
     * panel locks the account for ~2 minutes (HTTP 458, every channel refused until it clears), and a
     * Stalker portal returns 429 for the duration of the burst. Neither is a playback problem, and no
     * fallback ladder can help, because the stream the user actually wants is refused too.
     *
     * So the *decision* stays instant — the channel changes on screen, history and the zap anchor move,
     * and the next press steps from here — while the network work waits [ZAP_TUNE_DELAY_MS] and is
     * cancelled by the next press. Ten channels passed at speed cost one stream open instead of ten.
     *
     * Deliberately NOT applied to deliberate picks ([ensurePlaying] from the channel list, Guide, Home
     * or a deep link): those are a single considered choice and must open immediately.
     */
    private fun zapTo(channel: ChannelEntity) {
        _previewChannel.value = channel
        pendingZapTuneJob?.cancel()
        tuneJobs.pendingZapChannel = channel
        pendingZapTuneJob = viewModelScope.launch {
            delay(ZAP_TUNE_DELAY_MS)
            // Cleared before handing over, so this tune's own [ensurePlaying] doesn't cancel the job
            // it is running inside.
            pendingZapTuneJob = null
            tuneJobs.pendingZapChannel = null
            ensurePlaying(channel)
        }
    }

    private var pendingZapTuneJob: Job?
        get() = tuneJobs.pendingZap
        set(value) { tuneJobs.pendingZap = value }

    /**
     * Direct-tune: resolve a provider channel number to a channel and tune it.
     *
     * Two-stage lookup: the playing channel's source first, then other active Live sources only when
     * the current source has zero visible matches. Duplicate numbers are resolved via zap-context
     * tiebreaker. Hidden channels/categories are excluded.
     *
     * After resolution, playback starts IMMEDIATELY (no awaiting the bounded zap-list rebuild).
     * The rebuild runs in [viewModelScope] on [Dispatchers.IO]; publication is guarded by both
     * the captured generation and the currently playing channel, so a stale or cancelled rebuild
     * can never overwrite [zapList], [_zapChannels], or [_canZap]. Until the rebuild publishes,
     * CH+/- falls back to the saved previous-list index recorded at tune time.
     */
    suspend fun tuneByNumber(number: Int): tv.own.owntv.player.DirectTuneResult {
        try {
            val currentChannel = _previewChannel.value ?: return tv.own.owntv.player.DirectTuneResult.NotFound(number)
            val snapshotSourceIds = ctx.value.sourceIds
            // Snapshot the zap list at lookup START so the resolver's zap-context tiebreaker is
            // stable for the duration of the IO query. After the lookup completes and context
            // validity is verified we re-read zapList: a previous background rebuild may have
            // published during the IO window, and the new tune must use the freshest view of the
            // list for anchor selection and the "already present, skip rebuild" check. Using the
            // stale snapshot there would lose the fallback anchor or incorrectly skip rebuilding.
            val snapshotZapList = zapList

            // DB queries on IO; playback on Main (ExoPlayer/mpv require main thread).
            val resolved = withContext(Dispatchers.IO) {
                val rules = rulesNow() ?: return@withContext ChannelNumberLookupResult.NotFound
                // Resolve hidden categories for sources not in the active set (source may have been removed).
                val activeHiddenCats = rules.hiddenCategoryIds.toMutableSet()
                if (currentChannel.sourceId !in snapshotSourceIds) {
                    val cats = categoryDao.observe(listOf(currentChannel.sourceId), MediaType.LIVE).first()
                    val cust = rules.customizations
                    if (cust.hiddenCategories.isNotEmpty()) {
                        cats.filter { CustomizeKeys.category(it) in cust.hiddenCategories }.forEach { activeHiddenCats += it.id }
                    }
                }
                val currentCustom = rules.customizations

                // Stage 1: query the currently playing source.
                val currentSourceCandidates = channelDao.findByNumber(
                    listOf(currentChannel.sourceId), number,
                ).filter { isChannelVisible(it, currentCustom, activeHiddenCats) }

                if (currentSourceCandidates.isNotEmpty()) {
                    val resolvedId = tv.own.owntv.player.resolveDirectTuneCandidate(
                        currentSourceCandidates.map { it.id },
                        snapshotZapList.map { it.id }.toSet(),
                    )
                    val r = resolvedId?.let { id -> currentSourceCandidates.first { it.id == id } }
                        ?: return@withContext ChannelNumberLookupResult.Ambiguous(currentSourceCandidates.size)
                    val customName = currentCustom.itemNames[CustomizeKeys.channel(r)]
                    return@withContext ChannelNumberLookupResult.Found(customName?.let { r.copy(name = it) } ?: r)
                }

                // Stage 2: fallback to other active Live sources.
                val fallbackSourceIds = snapshotSourceIds.filter { it != currentChannel.sourceId }
                if (fallbackSourceIds.isEmpty()) return@withContext ChannelNumberLookupResult.NotFound

                val fallbackCandidates = channelDao.findByNumber(fallbackSourceIds, number)
                    .filter { isChannelVisible(it, currentCustom, activeHiddenCats) }
                if (fallbackCandidates.isEmpty()) return@withContext ChannelNumberLookupResult.NotFound

                val r = tv.own.owntv.player.resolveDirectTuneCandidate(
                    fallbackCandidates.map { it.id },
                    snapshotZapList.map { it.id }.toSet(),
                )?.let { id -> fallbackCandidates.first { it.id == id } }
                    ?: return@withContext ChannelNumberLookupResult.Ambiguous(fallbackCandidates.size)
                val customName = currentCustom.itemNames[CustomizeKeys.channel(r)]
                ChannelNumberLookupResult.Found(customName?.let { r.copy(name = it) } ?: r)
            }

            // Dispatch the lookup outcome.
            val tuned = when (val lookup = resolved) {
                is ChannelNumberLookupResult.Found -> lookup.channel
                is ChannelNumberLookupResult.Ambiguous ->
                    return tv.own.owntv.player.DirectTuneResult.Ambiguous(number, lookup.matchCount)
                ChannelNumberLookupResult.NotFound ->
                    return tv.own.owntv.player.DirectTuneResult.NotFound(number)
            }

            // Verify context hasn't changed during lookup. If the playing channel or active source
            // set moved, the resolved channel is stale — return Cancelled and do nothing.
            if (_previewChannel.value?.id != currentChannel.id ||
                ctx.value.sourceIds != snapshotSourceIds
            ) return tv.own.owntv.player.DirectTuneResult.Cancelled

            // If the tuned channel is already playing, skip playback + rebuild to avoid a stream
            // restart. Still return Found so the HUD shows normal success feedback.
            if (tuned.id == currentChannel.id) {
                return tv.own.owntv.player.DirectTuneResult.Found(
                    tv.own.owntv.player.DirectTuneChannelInfo(
                        tuned.number, tuned.name, tuned.logoUrl, restarted = false,
                    ),
                )
            }

            // Re-read zapList NOW: a previous background rebuild may have published during the IO
            // window above. Compute anchor data before any state mutation.
            val currentZapList = zapList

            val alreadyInLiveList = currentZapList.any { it.id == tuned.id }

            val inherited = pendingDirectTuneZapContext
                ?.takeIf { it.targetChannelId == currentChannel.id }

            val anchorList = inherited?.previousList ?: currentZapList
            val anchorIndex = inherited?.previousIndex
                ?: currentZapList.indexOfFirst { it.id == currentChannel.id }

            val hasValidAnchor =
                anchorList.size >= 2 &&
                    anchorIndex in anchorList.indices

            if (alreadyInLiveList) {
                zapRebuildJob?.cancel()
                zapRebuildJob = null
                zapRebuildGeneration++
                pendingDirectTuneZapContext = null
            }

            // Playback starts IMMEDIATELY — do not await the rebuild.
            playChannel(tuned)

            // Launch the background rebuild only when the target is outside the current list.
            if (!alreadyInLiveList) {
                zapRebuildJob?.cancel()
                zapRebuildGeneration++
                val myGeneration = zapRebuildGeneration

                if (hasValidAnchor) {
                    pendingDirectTuneZapContext = PendingDirectTuneZapContext(
                        targetChannelId = tuned.id,
                        previousList = anchorList,
                        previousIndex = anchorIndex,
                    )
                } else {
                    pendingDirectTuneZapContext = null
                }

                zapRebuildJob = viewModelScope.launch {
                    try {
                        val rebuilt = try {
                            buildZapList(tuned)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            SafeLog.w(TAG, "tuneByNumber: zap rebuild failed", e)
                            return@launch
                        }
                        if (myGeneration != zapRebuildGeneration) return@launch
                        if (_previewChannel.value?.id != tuned.id) return@launch
                        replaceZapList(rebuilt)
                        pendingDirectTuneZapContext = null
                    } finally {
                        if (myGeneration == zapRebuildGeneration) {
                            zapRebuildJob = null
                        }
                    }
                }
            }

            return tv.own.owntv.player.DirectTuneResult.Found(
                tv.own.owntv.player.DirectTuneChannelInfo(
                    tuned.number, tuned.name, tuned.logoUrl, restarted = true,
                ),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            tv.own.owntv.core.diagnostics.SafeLog.w(TAG, "tuneByNumber($number) failed", e)
            return tv.own.owntv.player.DirectTuneResult.Failed(number)
        }
    }

    /** Leaf outcome of the IO database lookup inside [tuneByNumber]. */
    private sealed interface ChannelNumberLookupResult {
        data class Found(val channel: ChannelEntity) : ChannelNumberLookupResult
        data class Ambiguous(val matchCount: Int) : ChannelNumberLookupResult
        data object NotFound : ChannelNumberLookupResult
    }

    /** Rebuild the zap list so CH+/- and the channel-list overlay work after jumping outside the
     *  original list window. Loads a bounded provider-order window centred on the tuned channel
     *  (half before, half after), applying hidden-channel/category filtering and custom names.
     *  Pure builder: returns the local list without mutating any shared state, so the caller can
     *  guard publication by generation/target and discard stale or cancelled results. */
    private suspend fun buildZapList(channel: ChannelEntity): List<ChannelEntity> = withContext(Dispatchers.IO) {
        val rules = rulesNow() ?: return@withContext emptyList()
        val cust = rules.customizations
        val hiddenCats = rules.hiddenCategoryIds
        val half = ZAP_WINDOW_HALF
        val afterRaw: List<ChannelEntity>
        val beforeRaw: List<ChannelEntity>
        if (channel.categoryId != null) {
            afterRaw = channelDao.channelsAfterCategory(channel.categoryId, channel.sortOrder, channel.id, half)
            beforeRaw = channelDao.channelsBeforeCategory(channel.categoryId, channel.sortOrder, channel.id, half)
        } else {
            afterRaw = channelDao.channelsAfterSource(channel.sourceId, channel.sortOrder, channel.id, half)
            beforeRaw = channelDao.channelsBeforeSource(channel.sourceId, channel.sortOrder, channel.id, half)
        }
        // beforeRaw is in reverse order; combine: before(reversed) + tuned + after
        val raw = beforeRaw.asReversed() + channel + afterRaw
        raw
            .filter { isChannelVisible(it, cust, hiddenCats) }
            .map { ch -> cust.itemNames[CustomizeKeys.channel(ch)]?.let { ch.copy(name = it) } ?: ch }
    }

    /** Single main-thread publication point for the three shared zap-list fields. Caller must have
     *  already verified generation + target before calling. */
    private fun replaceZapList(list: List<ChannelEntity>) {
        zapList = list
        _zapChannels.value = list
        _canZap.value = list.size > 1
    }

    /** Cancel any in-flight background zap-list rebuild and discard its pending fallback. Normal
     *  navigation (CH+/-, channel-list, Guide, ensurePlayingById) calls this before playing the
     *  new channel so an obsolete rebuild never publishes after the user has moved elsewhere.
     *  Direct-tune deliberately skips this — it manages the rebuild itself so playback is
     *  immediate and the new list still finishes in the background. */
    private fun cancelPendingZapRebuild() {
        zapRebuildJob?.cancel()
        zapRebuildJob = null
        zapRebuildGeneration++
        pendingDirectTuneZapContext = null
    }

    /** "External player" is on for Live TV — the screen must NOT open the fullscreen in-app player
     *  (mounting it spins up an engine even though the channel went to the external app). */
    val externalPlayerOn: StateFlow<Boolean> = settings.externalPlayerLive
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * BUG-014 follow-up (Phase 10D): whether tuning [channel] plays in the app (so the screen opens the full-screen
     * player) — the same rule [playChannel] applies: external player off, or a protected (DRM) channel.
     */
    fun opensInApp(channel: ChannelEntity): Boolean = !externalPlayerOn.value || channel.drmConfig != null

    /** Hand [channel] to an external app (VLC, MX Player). Used by the Live TV long-press menu, and by
     *  [playChannel] when Live TV's external-player default is on. Stalker channels store a portal
     *  cmd rather than a URL, so it's resolved first — an external app can't mint one. */
    fun playExternal(channel: ChannelEntity) {
        val epoch = transitions.epoch
        viewModelScope.launch {
            liveAccessFor(channel) ?: return@launch // BUG-048: the shared live rule, as for an in-app tune
            val source = withContext(Dispatchers.IO) { sourceDao.getById(channel.sourceId) }
            val url = if (streamUrlResolver.needsResolve(source)) {
                withContext(Dispatchers.IO) {
                    runCatching { streamUrlResolver.resolve(source!!, channel.streamUrl) }
                        .onFailure { tv.own.owntv.core.diagnostics.SafeLog.w(TAG, "stalker resolve failed channelId=${channel.id}", it) }
                        .getOrNull()
                } ?: return@launch
            } else {
                channel.streamUrl
            }
            if (streamUrlResolver.needsResolve(source) && liveAccessFor(channel) == null) return@launch // changed during the lookup
            if (epoch != transitions.epoch) return@launch // BUG-025: the profile changed meanwhile
            externalPlayerLauncher.launch(
                url = url,
                title = channel.name,
                userAgent = source?.userAgent,
                httpHeaders = channel.httpHeaders,
            )
            recordLiveHistory(channel, immediate = true)
        }
    }

    /** Go full-screen on [channel]. Cancels any pending direct-tune zap rebuild first, so normal
     *  navigation always wins over an in-flight rebuild. ExoPlayer is the **primary** live engine
     *  (instant for HLS, and it plays the channels mpv struggles to open): promote the running
     *  preview if it's already this channel, else (re)start ExoPlayer on it. We fall back to the
     *  full **mpv** player ONLY if ExoPlayer **errors** (a stream it can't open) — never just
     *  because it's still loading (clicking OK before the preview is ready used to drop to mpv and
     *  stick on a black screen for HLS). */
    fun ensurePlaying(channel: ChannelEntity) {
        cancelPendingZapRebuild()
        // A deliberate pick supersedes a CH+/- step still waiting out its delay — otherwise the deferred
        // tune would land half a second later and drag the user off the channel they just chose.
        pendingZapTuneJob?.cancel()
        pendingZapTuneJob = null
        viewModelScope.launch { playChannel(channel) }
    }

    private suspend fun getSource(sourceId: Long): tv.own.owntv.core.database.entity.SourceEntity? =
        sourceById[sourceId] ?: sourceDao.getById(sourceId)

    /** The URL to actually tune for [channel]: [playStreamUrl] — i.e. the playlist's "Prefer HLS" `.ts`
     *  → `.m3u8` swap — except on a channel already caught having no working `.m3u8`, which goes back
     *  to the `.ts` its panel does serve. See [LiveStreamQuirks.rememberNoHlsVariant]. */
    private fun tuneUrl(channel: ChannelEntity, source: SourceEntity?): String =
        if (forceTsForExo == channel.streamUrl || LiveStreamQuirks.lacksHlsVariant(channel.streamUrl)) channel.streamUrl
        else channel.playStreamUrl(source)

    /** The channel whose ladder is on an explicit `.ts` rung, so [tuneUrl] serves the original stream
     *  even before the "no HLS variant" lesson has been written (the rung must not depend on that order).
     *
     *  Keyed by channel, not a bare flag: [playPreview] tunes through [tuneUrl] too, so a global flag left
     *  set by channel A's TS rung sent the preview of every *other* channel to `.ts` until the next
     *  [armLadder]. Pressing OK then computed the `.m3u8` again, found it didn't match the preview's URL,
     *  and rebuilt the stream from scratch instead of promoting the one already playing. */
    private var forceTsForExo: String? = null

    /** Internal playback: the canonical ExoPlayer / mpv / Stalker / history side-effects for a
     *  channel. Direct-tune's background rebuild path calls this without [cancelPendingZapRebuild]
     *  so the in-flight rebuild it owns isn't killed by its own play. */
    private suspend fun playChannel(channel: ChannelEntity) {
        val epoch = transitions.epoch
        // BUG-048: every live start (list, CH+/CH-, Home, Search, Guide, deep link, reminder) passes the shared rule.
        liveAccessFor(channel) ?: return
        if (epoch != transitions.epoch) return // BUG-025: that answer was for the previous profile
        // Live TV set to play externally: hand the channel over instead of tuning an in-app engine.
        // History is still recorded, so the channel shows up in History/Recently watched either way.
        // #115 — a protected channel stays in-app whatever this setting says: no standard intent extra
        // carries a licence URL, so the external player would open it and fail immediately.
        if (externalPlayerOn.value && channel.drmConfig == null) { playExternal(channel); return }
        _previewChannel.value = channel
        clearTimeshift() // normal live = not timeshifted
        _catchupActive.value = false // tuning live ends any archive playback the HUD was showing
        // Three inputs, in descending authority: what the user pinned for THIS channel, the global engine
        // setting, and what the app has learned about the panel.
        val setting = liveEnginePreference.value
        // Self-learning routing: a channel the user pinned skips the other engine entirely (no
        // artifacts/silent first), straight to the one that plays it. A pin is a deliberate per-channel
        // exception and therefore outranks the global setting — that is the whole point of the toggle.
        val pin = enginePin(channel)
        // Same idea, learned instead of pinned: a panel already caught refusing its own signed segment
        // URLs can never be satisfied by ExoPlayer, so skip straight to mpv rather than replaying the
        // detection (two dead 403s + the wait) on every further channel of that panel. Only ever consulted
        // when the setting still allows both engines: in an "only" mode the user has ruled the other engine
        // out, and a lesson the app taught itself may not overturn that. A pin may, because the user made it.
        val refusing = pin == null && setting.allowsHandover && panelRefusesSegments(channel)
        // P2-B: ExoPlayer showed this stream as a slideshow earlier this session and mpv took it: start there.
        val slideshow = pin == null && setting.allowsHandover && LiveStreamQuirks.showsAsSlideshow(channel.streamUrl)
        // #115 — a protected (Widevine/ClearKey) channel. mpv ships no CDM, so it cannot obtain a key
        // from a licence server (it can only decrypt CENC from a key handed to it directly, which a
        // playlist never provides). So this is not a preference to weigh against the others: it
        // outranks the setting AND a per-channel pin, because handing such a channel to mpv can only
        // produce a failure and a wasted handover.
        val drmProtected = channel.drmConfig != null
        // F2: on a device where mpv cannot load (Android 7.x), every tune is ExoPlayer only.
        val onMpv = if (drmProtected || tv.own.owntv.player.MpvRuntime.unavailable) false else pin ?: (refusing || slideshow || setting.startsOnMpv)
        // A pin that contradicts an "only" setting re-opens the handover for this one channel. Without
        // that, the exception channel would be locked to the engine the user just said cannot play it,
        // with the ladder forbidden from ever reaching the one that can — a dead end of our own making.
        val preference = when {
            drmProtected -> tv.own.owntv.player.EnginePreference.EXO_ONLY
            setting.allowsHandover -> tv.own.owntv.player.EnginePreference.firstOn(onMpv)
            onMpv == setting.startsOnMpv -> setting
            else -> tv.own.owntv.player.EnginePreference.firstOn(onMpv)
        }
        val reason = when {
            drmProtected -> "exoplayer (drm)"
            pin != null -> "${if (onMpv) "mpv" else "exoplayer"} (pinned)"
            refusing -> "mpv (panel refuses segments)"
            slideshow -> "mpv (exoplayer slideshow earlier)"
            else -> "${if (onMpv) "mpv" else "exoplayer"} (setting)"
        }
        engineLog("tune '${channel.name}' -> $reason [${preference.name}]")
        armLadder(channel, preference)
        if (epoch != transitions.epoch) return // BUG-025: the profile changed during the reads above
        beginTuneFeedback()
        if (onMpv) startOnMpv(channel, reason) else startOnExo(channel)
        recordLiveHistory(channel)
    }

    /** Live engine routing decisions go to Logcat (unconditionally, so a release build can be diagnosed
     *  from `adb logcat -s LiveEngine`) and to [LiveDiagnosticsLog]'s ring buffer. A report of "this
     *  channel starts on mpv but plays fine on ExoPlayer" then carries the reason it was routed there.
     *  Channel names only — never a stream URL. */
    private fun engineLog(message: String) {
        tv.own.owntv.core.diagnostics.SafeLog.i(ENGINE_TAG, message)
        tv.own.owntv.player.LiveDiagnosticsLog.event("engine: $message")
    }

    /**
     * Mirror a fallback-ladder decision into the user-visible playback log (Settings → "Playback error
     * log"), on top of the diagnostics ring [engineLog] already writes.
     *
     * That log's whole point is that a TV user can't read logcat, and it explicitly advertises engine
     * handoffs — but the live ladder wrote to neither it nor anything else the user can reach, so a
     * channel that walked ExoPlayer → mpv → dead produced a completely empty log and every report of it
     * became guesswork. Called once per ladder step (at most four per tune, only ever on a failure), so
     * it stays inside the "keep these rare" rule the log is built on. URLs in [reason] are redacted by
     * [PlaybackErrorLog] itself.
     *
     * Call this BEFORE the engine actually switches: [_liveOnExo] then still names the engine that failed.
     */
    private fun recordLadderEvent(
        event: tv.own.owntv.player.PlayerFailureReason,
        channel: ChannelEntity,
        detail: String,
    ) {
        tv.own.owntv.player.PlaybackErrorLog.event(
            context = appContext,
            engine = if (_liveOnExo.value) "ExoPlayer" else "mpv",
            live = true,
            reason = event,
            detail = "'${channel.name}': $detail",
        )
    }

    /** P6 — the stable "compatibility mode" pin key for [channel], or null when the row has no
     *  provider id (some hand-made M3U entries), where the stream URL stays the key. */
    private fun mpvPinKey(channel: ChannelEntity): String? =
        tv.own.owntv.core.player.enginePinKey(channel.sourceId, "LIVE", channel.remoteId)

    /** The engine [channel] is pinned to — true = mpv, false = ExoPlayer, null = not pinned, follow the
     *  setting. Honours pins written by older builds under the stream URL; a legacy hit is rewritten under
     *  the stable key so it survives the next re-sync/Stalker resolve. */
    private fun enginePin(channel: ChannelEntity): Boolean? {
        val key = mpvPinKey(channel)
        val mpvPins = forceMpvUrls.value
        val exoPins = forceExoUrls.value
        if (key != null && key in mpvPins) return true
        if (key != null && key in exoPins) return false
        val legacy = when (channel.streamUrl) {
            in mpvPins -> true
            in exoPins -> false
            else -> return null
        }
        if (key != null) viewModelScope.launch { forceMpvStore.migrateKey(channel.streamUrl, key) }
        return legacy
    }

    /**
     * Whether this channel's panel has already been caught handing out signed segment URLs it then
     * refuses ([LiveStreamQuirks.rememberSegmentRefusal]).
     *
     * The lesson is panel-wide and session-only, so the first channel of the session still pays the
     * detection and a provider that fixes its panel is back to the ExoPlayer-first path after the next
     * app start. An explicit "use ExoPlayer" pin for this channel still wins, and so does an "only" engine
     * setting — the caller does not consult this at all in either case, because a quirk the app taught
     * itself may never overturn a choice the user made. Stalker sources are excluded: their `streamUrl` is a cmd, not a
     * URL, so there is no host to key on until it has been resolved (a network call this decision
     * must not make).
     */
    private suspend fun panelRefusesSegments(channel: ChannelEntity): Boolean {
        val source = getSource(channel.sourceId)
        if (streamUrlResolver.needsResolve(source)) return false
        return LiveStreamQuirks.refusesSegments(channel.playStreamUrl(source))
    }

    private suspend fun startOnExo(channel: ChannelEntity) {
        val epoch = transitions.epoch
        mpvOutcomeJob?.cancel() // ExoPlayer owns the channel now
        player.liveNoVideoHandoff = null
        _liveOnExo.value = true
        if (player.hasActiveStream) {
            // BUG-033: mpv still holds a stream (a zap from an mpv channel). Its stop is asynchronous, so opening
            // ExoPlayer at once let two decoders and two provider connections overlap. Wait for mpv to actually
            // let go — the same release [switchToExo] awaits — bounded by MPV_RELEASE_TIMEOUT_MS. No fixed delay
            // is added here: whether this direction also needs the surface hand-off pause is a device question.
            player.stopAndAwaitRelease()
            // Superseded while waiting (another zap, or leaving full screen): that tune owns the engines now.
            if (!_liveOnExo.value || _previewChannel.value?.streamUrl != channel.streamUrl) return
        } else {
            player.stop() // nothing streaming on mpv: just make sure it is idle
        }
        val source = getSource(channel.sourceId)
        if (epoch != transitions.epoch) return // BUG-025: the profile changed while this was starting
        if (streamUrlResolver.needsResolve(source)) { startOnExoStalker(channel, source!!); return }
        val targetUrl = tuneUrl(channel, source)
        if (previewEngine.currentUrl == targetUrl) {
            previewEngine.setMuted(false) // promote — instant if already PLAYING, otherwise keeps loading
            previewEngine.play() // P7: ensure the player is "kicked" after surface swap/focus change
        } else {
            // In-player zap to a DIFFERENT channel (CH+/-, D-pad, channel-list overlay): if we're leaving a
            // UHD channel, fully release its 4K decoder before the reuse/rebuild (no-op for SD/HD). Matches
            // the Back/exit path — so the Hisense 4K-decoder leak is avoided however you leave the channel.
            previewEngine.releaseDecoderForUhd()
            stalkerPreviewCmd = null
            setStalkerReconnect(null) // non-Stalker: URLs are stable, replay on reconnect
            previewEngine.play(
                targetUrl, muted = false,
                meta = tv.own.owntv.player.MediaMeta(title = channel.name, subtitle = channelNumberLabel(channel), logoUrl = channel.displayLogoUrl, contentKey = mpvPinKey(channel)),
                userAgent = sourceUaMap[channel.sourceId] ?: source?.userAgent,
                prerollSecsOverride = prerollFor(channel.sourceId),
                httpHeaders = channel.httpHeaders,
                drmConfig = channel.drmConfig,
            )
        }
        watchExoOutcome(channel)
    }

    /** Fullscreen a Stalker channel on ExoPlayer: promote the preview if it already holds this cmd,
     *  else resolve the cmd (create_link) and load the fresh URL. */
    private fun startOnExoStalker(channel: ChannelEntity, source: tv.own.owntv.core.database.entity.SourceEntity) {
        if (stalkerPreviewCmd == channel.streamUrl && previewEngine.currentUrl != null) { // BUG-005: not after a stop
            previewEngine.setMuted(false) // promote the already-loaded preview
            setStalkerReconnect(channel.streamUrl) // C-3: re-resolve on reconnect if the URL expires
            watchExoOutcome(channel)
            return
        }
        stalkerPreviewJob?.cancel()
        val epoch = transitions.epoch
        val token = tuneFeedback.currentToken
        // PERF-007: its own tracked job, so Back (or a stop) cancels the lookup and it can never start the channel
        // after the customer has left full screen.
        tuneJobs.stalkerFullscreen?.cancel()
        tuneJobs.stalkerFullscreen = viewModelScope.launch {
            val url = try {
                streamUrlResolver.resolve(source, channel.streamUrl)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // BUG-010: was a silent return. The HUD showed the new channel while the old one kept playing, or a
                // black screen with no spinner after a UHD channel. The error now says so, with Retry.
                tv.own.owntv.core.diagnostics.SafeLog.w(ENGINE_TAG, "stalker fullscreen resolve failed '${channel.name}'", e)
                onStalkerLinkFailed(channel, token, e, onExo = true)
                return@launch
            }
            // Zapped away, or left full screen, while resolving: that tune owns the engines now.
            if (_previewChannel.value?.streamUrl != channel.streamUrl || !_liveOnExo.value || !tuneFeedback.isCurrent(token)) return@launch
            // BUG-048: the profile (or its rules) may have changed while the portal answered.
            if (liveAccessFor(channel) == null) return@launch
            if (epoch != transitions.epoch) return@launch // BUG-025: that answer was for the previous profile
            // BUG-010: the UHD decoder is released only once there is a stream to replace it with.
            previewEngine.releaseDecoderForUhd()
            stalkerPreviewCmd = channel.streamUrl
            setStalkerReconnect(channel.streamUrl) // C-3: re-resolve on reconnect if the URL expires
            previewEngine.play(
                url, muted = false,
                meta = tv.own.owntv.player.MediaMeta(title = channel.name, subtitle = channelNumberLabel(channel), logoUrl = channel.displayLogoUrl, contentKey = mpvPinKey(channel)),
                userAgent = source.userAgent,
                prerollSecsOverride = prerollFor(channel.sourceId),
                httpHeaders = channel.httpHeaders,
                drmConfig = channel.drmConfig,
            )
            watchExoOutcome(channel)
        }
    }

    /** Start [channel] on the full mpv engine — a pinned "compatibility" channel, the engine setting
     *  asking for mpv first, or an ExoPlayer fallback. [reason] rides into the diagnostics, so it must
     *  say which of those it was: a log that calls every mpv start a pin makes a setting-driven start
     *  look like a stray pin, which is exactly the confusion these lines exist to prevent. */
    private fun startOnMpv(channel: ChannelEntity, reason: String) {
        // BUG-004: tracked like the automatic handoff, so leaving or stopping cancels it.
        mpvHandoffJob?.cancel()
        mpvHandoffJob = viewModelScope.launch { fallbackToMpv(channel, reason) }
    }

    /** What was in flight when the app went to the background (a pending CH+/CH− target, live watchers). */
    private var suspendedTunes: LiveTuneJobs.Suspended<ChannelEntity>? = null

    /**
     * Phase 8A (BUG-003): the app went to the background (Home, screensaver). The engines release their streams
     * (MainActivity); here every watcher, pending tune and handoff stops, so none of them walks the fallback ladder
     * or opens a stream behind the launcher.
     */
    fun onAppBackgrounded() {
        suspendedTunes = tuneJobs.onBackground()
        endTuneFeedback()
        stalkerPreviewCmd = null
    }

    /**
     * Back in the foreground. A CH+/CH− step cut off by Home is tuned now (it arms its own watchers), so the picture
     * matches the channel shown. Otherwise the engines restore their streams themselves (MainActivity.onStart runs
     * first), and BUG-034: the watcher that guarded the channel is re-armed for that restore — before, a restored
     * stream that never opened, or wedged, was nobody's problem and never reached the fallback ladder. Only a
     * watcher that was running is re-armed, and only while the same channel is still on the same engine.
     */
    fun onAppForegrounded() {
        val s = suspendedTunes ?: return
        suspendedTunes = null
        s.zap?.let { channel ->
            if (_liveOnExo.value && _previewChannel.value?.id == channel.id) ensurePlaying(channel)
            return
        }
        val channel = _previewChannel.value ?: return
        // PERF-007 / BUG-008: a restored full-screen channel gets the same connecting words and mpv no-video handoff as
        // a fresh tune (both were ended when the app went to the background).
        if ((s.exoWatcher && isStill(channel)) || (s.mpvWatcher && isStillOnMpv(channel))) beginTuneFeedback()
        if (s.exoWatcher && isStill(channel) && previewEngine.isRestoringOrPlaying) watchExoOutcome(channel)
        if (s.mpvWatcher && isStillOnMpv(channel) && player.hasActiveStream) watchMpvOutcome(channel)
    }

    /** HUD "compatibility mode" toggle: pin/unpin the current channel to mpv and swap engines live. */
    fun toggleForceMpv() {
        val channel = _previewChannel.value ?: return
        // A catch-up archive is loaded, not the live stream: re-tuning here would replace the programme
        // the user is watching with the channel's CURRENT one. The HUD already hides this toggle during
        // catch-up (it offers the VOD engine toggle instead) — this is the belt-and-braces guard.
        if (_catchupActive.value) return
        // Same reasoning while rewound into the live archive: swapping engines re-opens the channel at the
        // live edge, throwing the user out of the rewind. The HUD hides the toggle then; this is the guard.
        if (_timeshiftOffsetSec.value != null) return
        // #115 — a protected channel has only one engine that can obtain its key. Swapping to mpv would
        // trade a playing channel for a guaranteed failure, so the toggle does nothing here; the HUD
        // hides it for such a channel, and this is the belt-and-braces guard.
        if (channel.drmConfig != null) return
        // Base the swap on the ACTUAL running engine, not the pin: after an auto-fallback to mpv the channel
        // runs on mpv while still unpinned, and the old pin-based logic then did nothing on click. Keying off
        // _liveOnExo makes every click flip the live engine, with the pin following the choice.
        val goToMpv = _liveOnExo.value // on Exo now → switch to mpv; on mpv now → switch to Exo
        if (goToMpv && tv.own.owntv.player.MpvRuntime.unavailable) return // F2: no mpv on this device
        engineLog("engine toggle '${channel.name}' -> ${if (goToMpv) "mpv" else "exoplayer"} (currentlyOnExo=${_liveOnExo.value})")
        val epoch = transitions.epoch
        viewModelScope.launch {
            // Pin to the chosen engine. Write the stable key, and clear any legacy URL-keyed entry too so
            // the pin can't be contradicted by an older one left behind (P6).
            val key = mpvPinKey(channel)
            forceMpvStore.pin(key ?: channel.streamUrl, goToMpv)
            if (key != null) forceMpvStore.forget(channel.streamUrl)
            // A manual engine choice restarts the ladder around that engine — and, for this tune only, as
            // an "only" mode. This is the click the user just made, on the engine they just named, while
            // watching: bouncing them off it seconds later (as the undecodable-audio check did, over and
            // over, on a box where neither engine has sound) makes the control look broken and leaves no
            // way to stay put. The NEXT tune of the same channel reads the pin instead and gets the full
            // ladder back, so a channel the chosen engine genuinely cannot play still ends up somewhere
            // that plays it rather than stuck forever on one bad decision.
            armLadder(channel, tv.own.owntv.player.EnginePreference.onlyOn(goToMpv))
            if (epoch != transitions.epoch) return@launch // pressed by the previous profile
            if (goToMpv) {
                fallbackToMpv(channel, "user chose compatibility mode") // ExoPlayer → mpv now
            } else {                    // mpv → ExoPlayer now
                switchToExo(channel)
            }
        }
    }

    fun ensurePlayingById(channelId: Long) {
        val epoch = transitions.epoch
        viewModelScope.launch {
            val channel = channelDao.getById(channelId) ?: return@launch
            if (epoch != transitions.epoch) return@launch // asked for by the previous profile
            armZapList(channel)
            ensurePlaying(channel)
        }
    }

    /** Open a channel from a caller-owned rail (for example Home favorites), preserving that rail as the
     *  playback browse/zap context instead of replacing it with provider-category metadata. */
    suspend fun ensurePlayingByIdAsync(channelId: Long, zapChannels: List<ChannelEntity> = emptyList()): Boolean {
        val epoch = transitions.epoch
        val channel = channelDao.getById(channelId) ?: return false
        if (liveAccessFor(channel) == null) return false // BUG-048: refused, so the caller opens nothing
        if (epoch != transitions.epoch) return false // asked for by the previous profile
        if (zapChannels.isEmpty()) {
            // A single Home "continue watching" tile has no browse rail of its own.
            armZapList(channel)
        } else {
            zapListJob?.cancel()
            zapList = zapChannels
            _zapChannels.value = zapChannels
            _canZap.value = zapChannels.size > 1
            zapCategoryId = null
            zapArmed = true
            _zapListTitle.value = null
            _zapListKey.value = null
        }
        ensurePlaying(channel)
        return true
    }

    /** One-shot: hand [channel] to mpv if ExoPlayer can't play it fully — either it **errors** opening, or it
     *  plays but ExoPlayer can decode **none of its audio** (e.g. an AC3/E-AC3/DTS movie file added via M3U,
     *  on a device without that decoder — it'd play silently). mpv (FFmpeg) decodes everything. */
    private var exoOutcomeJob: Job?
        get() = tuneJobs.exoOutcome
        set(value) { tuneJobs.exoOutcome = value }

    private fun watchExoOutcome(channel: ChannelEntity) {
        exoOutcomeJob?.cancel()
        val feedbackToken = tuneFeedback.currentToken
        exoOutcomeJob = viewModelScope.launch {
            // Runs alongside the terminal-state wait below: audio/position can be progressing fine (so
            // ExoPlayer never reaches ERROR) while a video track never renders a single frame — the "audio
            // plays, no picture" case. One-shot per tune; mpv's own outcome (success or its own error state)
            // takes it from there, same as the ERROR branch below.
            launch {
                previewEngine.noVideoDetected.first { it }
                if (!isStill(channel)) return@launch
                val reason = "no video frame rendered (audio plays, no picture)"
                advanceLadder(channel, reason)
            }
            // P2-B: ExoPlayer shows this channel as a slideshow (drops more frames than it shows). mpv gets one
            // try per stream per session, and only while this tune has an mpv rung left; otherwise ExoPlayer keeps
            // its picture. With the stream remembered, its next tunes start on mpv, so no ExoPlayer/mpv loop.
            launch {
                previewEngine.slideshowDetected.first { it }
                if (!isStill(channel)) return@launch
                if (!ladder.owns(channel.streamUrl) || !ladder.takeSlideshowHandover()) {
                    engineLog("'${channel.name}' drops more frames than it shows on ExoPlayer; staying (mpv already tried or unavailable)")
                    return@launch
                }
                advanceLadder(channel, "ExoPlayer drops more frames than it shows", engineProblem = true)
            }
            // The provider signs each segment URL with an expiring token and refuses them all; Media3 can
            // only re-issue the URL it already resolved, so no amount of retrying recovers this. mpv/FFmpeg
            // re-reads the playlist and fetches with a fresh token, so hand over as soon as it's proven.
            launch {
                previewEngine.segmentsRefused.first { it }
                if (isStill(channel)) advanceLadder(channel, "provider refuses ExoPlayer's signed segment URLs")
            }
            // Bounded, because "neither" is a real outcome. A stream can open its HLS playlist, report
            // BUFFERING and then simply never deliver a playable segment — no first frame, no error. The
            // engine's own stall watchdog can't save that one: it is armed only AFTER the first successful
            // play, so nothing times out and the spinner sits there forever. Without this deadline that
            // channel never reaches mpv, which usually plays it fine.
            // A pre-buffer is requested silence: 10s of it means the first frame is *supposed* to be ~10s
            // out, so the deadline has to move with it or every pre-buffered channel looks stuck.
            val openBudgetMs = EXO_OPEN_TIMEOUT_MS + previewEngine.activePrerollSecs.coerceAtLeast(0) * 1000L
            // A provider back-off (HTTP 429 + Retry-After) is the panel naming the second at which this
            // channel frees up, and the engine is counting it down behind the spinner. Expiring the budget
            // in the middle of that would hand a perfectly good channel to TS/mpv over a wait we asked for
            // — so the deadline restarts for as long as the countdown is running, and only a stream that
            // goes quiet for a whole budget with nothing pending counts as "never opened".
            var terminal: tv.own.owntv.player.LivePreviewEngine.State?
            var waitsSeen = 0
            while (true) {
                terminal = kotlinx.coroutines.withTimeoutOrNull(openBudgetMs) {
                    previewEngine.state.first {
                        it == tv.own.owntv.player.LivePreviewEngine.State.PLAYING ||
                            it == tv.own.owntv.player.LivePreviewEngine.State.ERROR ||
                            // BUG-003: stopped (background, exit, zap) — play() sets LOADING before this
                            // watcher is armed, so IDLE here only ever means the stream was let go.
                            it == tv.own.owntv.player.LivePreviewEngine.State.IDLE
                    }
                }
                if (terminal == tv.own.owntv.player.LivePreviewEngine.State.IDLE) return@launch
                if (terminal != null) break
                if (!isStill(channel)) return@launch
                val waits = previewEngine.providerBackOffsSpent
                // Nothing pending and no new wait since the last deadline → this really is a stuck open.
                if (previewEngine.providerBackOff.value == null && waits == waitsSeen) break
                waitsSeen = waits
            }
            if (!isStill(channel)) return@launch
            if (terminal == null) {
                val reason = "ExoPlayer never opened it (${openBudgetMs / 1000}s, no frame and no error)"
                advanceLadder(channel, reason)
                return@launch
            }
            if (terminal == tv.own.owntv.player.LivePreviewEngine.State.ERROR) {
                // onPlayerError assigns _state before _errorInfo, and this collector resumes inline on
                // Dispatchers.Main.immediate — so yield first, or the detail is always read as null.
                kotlinx.coroutines.yield()
                val info = previewEngine.errorInfo.value
                val reason = "ExoPlayer error before first frame: ${info?.raw ?: previewEngine.error.value}"
                advanceLadder(channel, reason)
                return@launch
            }
            // One unconditional line per tune saying whether ExoPlayer ever opened it. Without this a
            // support log shows the tune and then nothing at all, which reads identically whether the
            // channel played, wedged with the watchers still waiting, or the watcher itself never ran.
            engineLog("'${channel.name}' opened on ExoPlayer")
            tuneFeedback.onOpened(feedbackToken)
            // PLAYING: give the track list a moment to settle, then route silent (undecodable-audio) streams to mpv.
            delay(300)
            if (!isStill(channel)) return@launch
            if (previewEngine.audioUnsupported.value) { advanceLadder(channel, "no decodable audio track"); return@launch }
            // AUDIO-003: and for as long as the channel plays, not only these first 300 ms: a TV or soundbar that
            // stops accepting the stream's format mid-play left silent video until the customer zapped. Debounced
            // (a capability flap settles within it); the ladder bounds what follows.
            kotlinx.coroutines.coroutineScope {
                val audioWatch = launch {
                    tv.own.owntv.player.AudioDecodabilityWatch.awaitPersistentlyUndecodable(previewEngine.audioUnsupported)
                    if (isStill(channel)) advanceLadder(channel, "audio became undecodable during playback")
                }
                watchExoAfterFirstFrame(channel)
                audioWatch.cancel()
            }
        }
    }

    /**
     * Keep watching a live channel that HAS opened, and hand it over if it then wedges for good.
     *
     * Everything above this is a first-frame check, so a stream that starts and dies used to be nobody's
     * problem: the engine's reconnect ladder took it from there, and that ladder is deliberately patient
     * — a dozen seconds to call a buffer a stall, then eight attempts backing off to 15 s each. Well over
     * two minutes of frozen picture behind a spinner before the honest "Lost connection" appears, and mpv
     * — which often plays the very same channel — was never given a turn. (Seen on a `.m3u8` that hands
     * out a few seconds of video and then nothing.)
     *
     * A brief re-buffer is not that: it is normal on live TV and the engine recovers by itself, so only a
     * stall that outlasts [EXO_STALL_HANDOFF_MS] counts. Nothing here fires while the channel is playing.
     */
    private suspend fun watchExoAfterFirstFrame(channel: ChannelEntity) {
        var lastLoggedMs = 0L
        while (isStill(channel)) {
            // Suspends for as long as the channel is healthy — LOADING here means buffering or reconnecting.
            val left = previewEngine.state.first { it != tv.own.owntv.player.LivePreviewEngine.State.PLAYING }
            if (!isStill(channel)) return
            if (left == tv.own.owntv.player.LivePreviewEngine.State.IDLE) return // stopped/zapped away — not our business
            // Throttled: a stream that re-buffers several times a second (the flap the engine's
            // [noteRebufferFlap] catches) would otherwise fill the log with this one line.
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (nowMs - lastLoggedMs >= STALL_LOG_THROTTLE_MS) {
                lastLoggedMs = nowMs
                engineLog("'${channel.name}' stopped playing (state=$left) — ${EXO_STALL_HANDOFF_MS / 1000}s to recover")
            }
            val recovered = if (left == tv.own.owntv.player.LivePreviewEngine.State.ERROR) null else
                kotlinx.coroutines.withTimeoutOrNull(EXO_STALL_HANDOFF_MS) {
                    previewEngine.state.first {
                        it != tv.own.owntv.player.LivePreviewEngine.State.LOADING
                    }
                }
            if (!isStill(channel)) return
            if (recovered == tv.own.owntv.player.LivePreviewEngine.State.PLAYING) continue // it came back — keep watching
            if (recovered == tv.own.owntv.player.LivePreviewEngine.State.IDLE) return
            kotlinx.coroutines.yield() // let onPlayerError finish assigning errorInfo (see the ERROR branch above)
            val reason = if (left == tv.own.owntv.player.LivePreviewEngine.State.ERROR || recovered != null) {
                "ExoPlayer gave up mid-stream: ${previewEngine.errorInfo.value?.raw ?: previewEngine.error.value}"
            } else {
                "played, then stalled for ${EXO_STALL_HANDOFF_MS / 1000}s without recovering"
            }
            advanceLadder(channel, reason)
            return
        }
    }

    private fun isStill(channel: ChannelEntity) =
        _liveOnExo.value && _previewChannel.value?.streamUrl == channel.streamUrl

    // ---- the fallback ladder ---------------------------------------------------------------------

    /** The ladder for the tune currently on screen. The order, the HLS filtering and the per-engine
     *  format lessons all live in [LiveLadder], which is unit-tested; everything with a side effect —
     *  the log, the failure record and the engine handoff itself — stays here. */
    private val ladder = LiveLadder()

    /** Reset the ladder for a fresh tune of [channel]. Rungs already climbed are forgotten — a new tune
     *  is a new chance, including for a channel that ended the last one on its final rung. */
    private suspend fun armLadder(channel: ChannelEntity, preference: tv.own.owntv.player.EnginePreference) {
        forceTsForExo = null
        // F2: no mpv rungs at all where mpv cannot load.
        ladder.arm(channel.streamUrl, tv.own.owntv.player.MpvRuntime.restrict(preference)) { hasHlsAlternative(channel) }
    }

    /** Whether "Prefer HLS" actually rewrote this channel's URL, i.e. whether an HLS rung differs from a
     *  TS one at all. Stalker channels carry a portal cmd, so nothing was swapped there either. */
    private suspend fun hasHlsAlternative(channel: ChannelEntity): Boolean {
        val source = getSource(channel.sourceId)
        if (streamUrlResolver.needsResolve(source)) return false
        return channel.playStreamUrl(source) != channel.streamUrl
    }

    /**
     * Whether [reason] is the panel refusing the *request* rather than the stream failing: an
     * account-busy 458, a 403, a rate limit and the rest of [LiveStreamQuirks.isRequestRefusal].
     *
     * Such a refusal must not move the ladder and must not teach it anything. It is not a property of
     * the channel, the format or the engine — it is the account being busy, and it clears on its own.
     * Traced on a one-session panel: ten channels opened in 1.5 s by scrolling the list locked the
     * account for two minutes, three channels fell to their `.ts` rung during the lockout, and the app
     * concluded the provider had no HLS at all for the rest of the session.
     */
    private fun isRequestRefusal(reason: String): Boolean =
        tv.own.owntv.player.PlayerErrors.httpStatusIn(reason)
            ?.let { LiveStreamQuirks.isRequestRefusal(it) } == true

    /**
     * Move to the next untried rung after a failure on the current one, or return false when the ladder
     * is exhausted (the caller then leaves the failure on screen — there is genuinely nothing left).
     */
    private suspend fun advanceLadder(channel: ChannelEntity, reason: String, engineProblem: Boolean = false): Boolean {
        if (!ladder.owns(channel.streamUrl)) return false // a newer tune owns the ladder now
        // Defensive second gate: whatever this rung is stepping away from, a panel that refused the
        // *request* has said nothing about stream format, so nothing may be learned from it. The primary
        // gate is at the call sites, which do not step at all on a refusal — this one exists so a path
        // added later cannot silently reintroduce the false lesson.
        // P2-B: an engine problem (a slideshow) says nothing about the format either: step to the other engine.
        val next = ladder.advance(failureWasAboutFormat = !engineProblem && !isRequestRefusal(reason)) ?: run {
            // PLAY-KEEPAWAKE-001: the failure is final and on screen, so the screen may sleep again at once.
            keepAwake?.recoveryGaveUp("live fallback ladder exhausted")
            engineLog("'${channel.name}' — no fallback left ($reason)")
            recordLadderEvent(tv.own.owntv.player.PlayerFailureReason.LIVE_NO_FALLBACK, channel, reason)
            watchLateOpen(channel) // PLAYER-RETRY-OVERLAY-STUCK-001
            return false
        }
        val label = ladder.label(next)
        // PLAY-KEEPAWAKE-001: an unattended engine handoff must not drop the screen flag between the failed engine and
        // the next one (with the remote idle, the screensaver would start at that instant). Fixed label: no channel name.
        keepAwake?.handoffStarted(if (next.onMpv) "live fallback to mpv" else "live fallback to ExoPlayer")
        tuneFeedback.onFallback(tuneFeedback.currentToken) // PERF-007: "Trying another way to play this channel"
        engineLog("'${channel.name}' falling back to $label ($reason)")
        recordLadderEvent(tv.own.owntv.player.PlayerFailureReason.LIVE_FALLBACK, channel, "$label — $reason")
        if (next.onMpv) {
            // Detached on purpose. [fallbackToMpv] cancels [exoOutcomeJob] the moment mpv takes over —
            // but every automatic rung is dispatched from INSIDE that job (the audio/no-video/error
            // watchers and [watchExoAfterFirstFrame] all run there), so calling it inline meant the
            // handoff cancelled itself and died at its first suspension point: the shell had already
            // flipped to mpv's surface, mpv was never asked to load anything, and [watchMpvOutcome]
            // never armed. That is a permanent black screen whose diagnostics stop dead at
            // "starting mpv" — no mpv_load, no mpv error, no further rung. Running the handoff as a
            // sibling of the watcher instead of its child keeps the cancel meaning what it says.
            mpvHandoffJob?.cancel()
            mpvHandoffJob = viewModelScope.launch { fallbackToMpv(channel, reason, forceTs = !next.isHls) }
        } else {
            forceTsForExo = if (next.isHls) null else channel.streamUrl
            switchToExo(channel)
        }
        return true
    }

    /** Put [channel] on ExoPlayer, releasing mpv first when it currently holds the stream. mpv's stop is
     *  asynchronous, so on a one-session panel handing over too early makes us our own competitor. */
    private suspend fun switchToExo(channel: ChannelEntity) {
        val epoch = transitions.epoch
        clearTimeshift() // this restarts the channel at the live edge — the rewind is over
        if (!_liveOnExo.value) {
            player.stopAndAwaitRelease()
            delay(tv.own.owntv.player.OwnTVPlayer.SURFACE_HANDOFF_MS)
            if (_previewChannel.value?.streamUrl != channel.streamUrl) return
            if (epoch != transitions.epoch) return // the profile changed while mpv was let go
        }
        startOnExo(channel)
    }

    /** The in-flight automatic ExoPlayer→mpv handoff, so a newer ladder step supersedes an older one.
     *  Deliberately NOT a child of [exoOutcomeJob] — see the call site in [advanceLadder]. */
    private var mpvHandoffJob: Job?
        get() = tuneJobs.mpvHandoff
        set(value) { tuneJobs.mpvHandoff = value }

    private suspend fun fallbackToMpv(channel: ChannelEntity, reason: String, forceTs: Boolean = false) {
        val epoch = transitions.epoch
        if (tv.own.owntv.player.MpvRuntime.unavailable) {
            // F2: never hand a stream to an engine this device cannot load (the ladder has no mpv rungs here).
            engineLog("mpv unavailable on this device: not starting mpv for '${channel.name}' — reason=$reason")
            return
        }
        engineLog("starting mpv for '${channel.name}' — reason=$reason")
        clearTimeshift() // the live channel is being re-opened at the edge — the rewind is over
        // Preserve the format Exo actually discovered. Some panels redirect their advertised `.ts`
        // endpoint to HLS; handing that misleading URL to mpv traps FFmpeg at the manifest EOF.
        //
        // "Discovered" strictly means Exo asked for something that was *not* HLS and got HLS anyway.
        // Playing an `.m3u8` we deliberately requested teaches nothing about the `.ts` endpoint — and
        // recording it as a redirect was actively harmful, because [LiveStreamQuirks.rememberHlsRedirect]
        // keys by host: one "Prefer HLS" channel that fell back to mpv branded the entire panel as
        // "its `.ts` is really HLS". Turning Prefer HLS off in that same session then routed every plain
        // `.ts` into HlsMediaSource, which dies on the first bytes ("Input does not start with the
        // #EXTM3U header") — so every channel failed before its first frame and walked the ladder to mpv.
        val exoTuneUrl = previewEngine.currentUrl
        val exoDiscoveredHls = _liveOnExo.value && previewEngine.isHlsStream &&
            exoTuneUrl != null && !LiveStreamQuirks.isExplicitHlsUrl(exoTuneUrl)
        exoOutcomeJob?.cancel()             // mpv owns the channel now
        _liveOnExo.value = false            // shell flips to mpv's surface
        stalkerPreviewCmd = null
        previewEngine.stop()
        // Let ExoPlayer's decoder release before mpv inits. Measured at 508 ms per handoff on the owner's
        // Realtek box (C-F20) and deliberately kept: nothing exposes "the MediaCodec is released", so the
        // only alternative to waiting is guessing, and guessing short reproduces the 0x80001000 claim
        // failure these constants exist to prevent.
        delay(tv.own.owntv.player.OwnTVPlayer.SURFACE_HANDOFF_MS)
        if (_previewChannel.value?.streamUrl == channel.streamUrl) {
            val source = sourceById[channel.sourceId] ?: sourceDao.getById(channel.sourceId)
            // Stalker stores the portal cmd — resolve it to a real URL (create_link) before mpv plays.
            val isStalker = streamUrlResolver.needsResolve(source)
            val token = tuneFeedback.currentToken
            val rawUrl = if (isStalker) {
                try {
                    streamUrlResolver.resolve(source!!, channel.streamUrl)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e // Back or a newer tune cancelled the handoff: nothing may start afterwards
                } catch (e: Exception) {
                    // BUG-010: was a silent return with the shell already on mpv's (empty) surface.
                    tv.own.owntv.core.diagnostics.SafeLog.w(ENGINE_TAG, "stalker mpv resolve failed '${channel.name}'", e)
                    onStalkerLinkFailed(channel, token, e, onExo = false)
                    return
                }
            } else {
                channel.streamUrl
            }
            // Same "Prefer HLS" opt-out as [tuneUrl], but keyed to **mpv's own** verdict: ExoPlayer
            // failing this channel's `.m3u8` says nothing about whether mpv can play it, and on the
            // traced channel mpv plays exactly the manifest ExoPlayer cannot (see [Rung]).
            val preferredUrl = if (forceTs || LiveStreamQuirks.lacksHlsVariantMpv(channel.streamUrl)) rawUrl
                else resolveStreamUrl(rawUrl, source)
            // Record what Exo discovered against the *panel*, not this one channel: the redirect is a
            // property of the provider, so every later channel — and mpv's own option choices — start
            // out knowing this `.ts` is really HLS instead of re-learning it the slow way.
            if (exoDiscoveredHls) LiveStreamQuirks.rememberHlsRedirect(preferredUrl)
            val url = if (LiveStreamQuirks.isKnownHlsHost(preferredUrl)) {
                LiveStreamQuirks.toHlsUrl(preferredUrl)
            } else {
                preferredUrl
            }
            if (_previewChannel.value?.streamUrl != channel.streamUrl) return // zapped away while resolving
            // BUG-048: the profile (or its rules) may have changed while the portal answered.
            if (isStalker && liveAccessFor(channel) == null) return
            if (epoch != transitions.epoch) return // BUG-025: the profile changed during the handoff
            // C-3: mpv is now the active engine — install/clear the reconnect provider to match.
            setStalkerReconnect(if (isStalker) channel.streamUrl else null)
            player.play(url, title = channel.name, subtitle = channelNumberLabel(channel), logoUrl = channel.displayLogoUrl, isLive = true, muted = false, userAgent = source?.userAgent, httpHeaders = channel.httpHeaders, contentKey = mpvPinKey(channel), livePrerollSecsOverride = prerollFor(channel.sourceId))
            watchMpvOutcome(channel)
        } else {
            // The only way out of this function that leaves the shell on mpv's surface with nothing
            // loaded. Normal when the user zapped during the decoder-release wait; in a support log it
            // is the difference between "the handoff was abandoned" and "the handoff vanished".
            engineLog("mpv handoff for '${channel.name}' abandoned — the channel changed while ExoPlayer released")
        }
    }

    private var mpvOutcomeJob: Job?
        get() = tuneJobs.mpvOutcome
        set(value) { tuneJobs.mpvOutcome = value }

    /**
     * Watch a channel mpv has just been handed, and take it to the next rung if mpv can't play it.
     *
     * mpv had no watcher at all before this: a channel pinned to "compatibility mode" whose stream mpv
     * couldn't open simply sat there, because every fallback in this file was written for the
     * ExoPlayer-first direction. That left the two combinations the ladder now covers — mpv on the
     * other format, and ExoPlayer — permanently out of reach for a pinned channel.
     *
     * "Opened" is genuine evidence only (Fix A, 4.6.5): a decoded picture (`videoRes`) or playback having
     * really started (`mediaStarted`: first PLAYBACK_RESTART after FILE_LOADED, or the clock moving). Not
     * `isPlaying` (mpv seeds it `true` at load time) and no longer the spinner being clear: Live never
     * raises the spinner while opening, so that counted every load as opened within milliseconds and
     * cancelled this watcher before the stream had sent a byte. mpv runs its own retry/format ladder
     * internally first, so this deadline is deliberately looser than ExoPlayer's.
     */
    private fun watchMpvOutcome(channel: ChannelEntity) {
        mpvOutcomeJob?.cancel()
        val feedbackToken = tuneFeedback.currentToken
        // BUG-008: when mpv sees audio with no picture it asks here first. Reconnecting the same stream on the same
        // engine is what looped; while the ladder has another rung, the channel goes there instead (ExoPlayer's own
        // no-video detection already does this). Nothing left on the ladder: mpv keeps its bounded reconnects.
        player.liveNoVideoHandoff = handoff@{
            if (!isStillOnMpv(channel) || !ladder.owns(channel.streamUrl) || !ladder.hasNext() || !tuneFeedback.isCurrent(feedbackToken)) {
                return@handoff false
            }
            player.liveNoVideoHandoff = null // one handoff per mpv tune
            mpvOutcomeJob?.cancel()
            // Tracked like every other handoff (Back, a stop or a newer tune cancels it), and not inside the
            // outcome watcher, which the ExoPlayer start cancels (see advanceLadder).
            mpvHandoffJob?.cancel()
            mpvHandoffJob = viewModelScope.launch {
                if (isStillOnMpv(channel)) advanceLadder(channel, "no video frame rendered on mpv (audio plays, no picture)")
            }
            true
        }
        mpvOutcomeJob = viewModelScope.launch {
            val failure = kotlinx.coroutines.withTimeoutOrNull(MPV_OPEN_TIMEOUT_MS) {
                kotlinx.coroutines.flow.combine(player.videoRes, player.mediaStarted, player.error) { res, started, err ->
                    when {
                        err != null -> false to err             // mpv gave up
                        res != null || started -> true to null  // a picture, or playback really started
                        else -> null                            // still trying
                    }
                }.first { it != null }
            }
            if (!isStillOnMpv(channel)) return@launch
            val reason = when {
                failure == null -> "mpv never opened it (${MPV_OPEN_TIMEOUT_MS / 1000}s, no picture and no error; ${player.diagnoseOpenFailure()})"
                failure.first -> { engineLog("'${channel.name}' opened on mpv"); tuneFeedback.onOpened(feedbackToken); return@launch }
                else -> "mpv couldn't play it: ${failure.second} (${player.diagnoseOpenFailure()})"
            }
            advanceLadder(channel, reason)
        }
    }

    /** mpv's counterpart to [isStill] — still the same channel, and mpv still owns the screen. */
    private fun isStillOnMpv(channel: ChannelEntity) =
        !_liveOnExo.value && _previewChannel.value?.streamUrl == channel.streamUrl

    // ---- PLAYER-RETRY-OVERLAY-STUCK-001: clearing the HUD words after a Retry past the end of the ladder --------

    private var lateOpenJob: Job?
        get() = tuneJobs.lateOpen
        set(value) { tuneJobs.lateOpen = value }

    private fun cancelLateOpen() {
        lateOpenJob?.cancel()
        lateOpenJob = null
    }

    /**
     * The ladder ran out for [channel] and its failure is on screen. Retry on an engine error restarts that engine
     * (`player.retry()`), not a new tune, so no outcome watcher is running and nothing would ever report the channel
     * opened: the "Trying another way" / "Still connecting" words stayed over a playing picture until the customer
     * left or zapped. (Hidden in 4.6.4 by the mpv watcher's false "opened" on a clear spinner, removed by Fix A.)
     *
     * This waits, on the engine still on screen and for this tune's feedback token only, for genuine playback:
     * mpv a decoded picture or `mediaStarted` (both reset per load); ExoPlayer PLAYING (what [watchExoOutcome] counts).
     * Evidence already present when the ladder ran out belongs to the failed attempt and is ignored until it has
     * been reset. One watcher at a time; ended by a new tune, leaving full screen, a stop and the background (none of
     * them leaves a word to clear: [endTuneFeedback] resets the HUD). It changes no timeout, rung or stream.
     */
    private fun watchLateOpen(channel: ChannelEntity) {
        cancelLateOpen()
        val token = tuneFeedback.currentToken
        if (!tuneFeedback.isCurrent(token)) return // not a full-screen tune: no HUD words to clear
        val onExo = _liveOnExo.value
        val evidence: Flow<Boolean> =
            if (onExo) previewEngine.state.map { it == tv.own.owntv.player.LivePreviewEngine.State.PLAYING }
            else combine(player.videoRes, player.mediaStarted) { res, started -> res != null || started }
        lateOpenJob = viewModelScope.launch {
            awaitFreshPlaybackEvidence(evidence)
            val stillHere = if (onExo) isStill(channel) else isStillOnMpv(channel)
            if (!stillHere || !tuneFeedback.isCurrent(token)) return@launch
            engineLog("'${channel.name}' playing again after the ladder ran out")
            tuneFeedback.onOpened(token)
            publishTuneStatus()
        }
    }

    private var historyJob: Job? = null

    /**
     * Record [channel] in the profile's watch history.
     *
     * Normally deferred by [HISTORY_DEBOUNCE_MS] and cancelled by the next tune, so zapping through a
     * category doesn't fill History with channels the user only passed over. [immediate] skips that
     * wait for entry points where the tune is unambiguously deliberate and no zapping follows — the
     * Guide's "Watch channel", and handing a channel to an external player (where the user leaves the
     * app immediately and the delayed write would have nothing to protect against anyway).
     */
    private fun recordLiveHistory(channel: ChannelEntity, immediate: Boolean = false) {
        historyJob?.cancel()
        val epoch = transitions.epoch
        historyJob = viewModelScope.launch {
            if (!immediate) delay(HISTORY_DEBOUNCE_MS)
            val pid = currentProfileId() ?: return@launch
            // Phase 10N: the profile is read after the pause, so this used to go into the next profile's history.
            if (epoch != transitions.epoch) return@launch
            SafeLog.d(TAG, "ensurePlaying history profile=$pid channelId=${channel.id}")
            runCatching {
                historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = MediaType.LIVE, itemId = channel.id))
            }.onFailure { t ->
                SafeLog.w(TAG, "ensurePlaying history record failed channelId=${channel.id} profile=$pid", t)
            }
            runCatching { launcherIntegrationRepository.refreshRecentLive(pid) }
        }
    }

    // ---- Catch-up from Live TV: pick a recent programme to replay from the archive (#proposal) ----

    /** Recent (already-aired) programmes for a catch-up channel, newest first — drives the Live TV
     *  catch-up picker. Bounded to the EPG we retain (≈ 2 days) and the channel's archive window. */
    suspend fun catchupProgrammes(ch: ChannelEntity): List<tv.own.owntv.core.database.entity.EpgProgrammeEntity> =
        epgReader.catchupProgrammes(ch, custom.value, epgOffset.value, ctx.value.sourceIds)

    /** Full description for a programme picked in the catch-up dialog. The list query drops it to stay
     *  under the CursorWindow limit, so the detail popup fetches it on demand (same as the Guide). */
    suspend fun programmeDescription(programmeId: Long): String? = epgReader.programmeDescription(programmeId)

    suspend fun loadScheduleWindow(ch: ChannelEntity, from: Long, to: Long): List<tv.own.owntv.core.database.entity.EpgProgrammeEntity> =
        epgReader.scheduleWindowForChannel(ch, custom.value, epgOffset.value, ctx.value.sourceIds, from, to)

    /** True while a catch-up **archive programme** is what's on screen, rather than the live stream.
     *  The HUD keys off this: an archive is VOD-style playback, so it must offer the mpv/ExoPlayer VOD
     *  engine toggle (which reloads the SAME archive URL at the same position) instead of Live TV's
     *  compatibility toggle — the latter re-tunes the live stream and drops you onto the current
     *  programme, which is exactly the bug this flag exists to prevent. Live rewind/timeshift is NOT
     *  catch-up: that one is still the live channel and keeps the live controls. */
    private val _catchupActive = MutableStateFlow(false)
    val catchupActive: StateFlow<Boolean> = _catchupActive.asStateFlow()

    /** Which player takes a catch-up archive — read by the UI so "Watch from start" can route itself. */
    val catchupPlayer: StateFlow<SettingsRepository.CatchupPlayer> = settings.catchupPlayer
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsRepository.CatchupPlayer.INTERNAL)

    /** Hand an archive programme to an external app (VLC, MX Player). No HUD, resume or engine toggle
     *  once it leaves, but external players cope with mid-GOP archive segments some providers serve. */
    fun playCatchupExternal(ch: ChannelEntity, programme: tv.own.owntv.core.database.entity.EpgProgrammeEntity) {
        val epoch = transitions.epoch
        viewModelScope.launch {
            liveAccessFor(ch) ?: return@launch // BUG-048: the shared live rule, as for a live tune
            val url = archiveUrls.forProgramme(ch, programme) ?: return@launch
            if (epoch != transitions.epoch) return@launch // the profile changed during the lookup
            SafeLog.i(ENGINE_TAG, "catch-up external '${ch.name}' prog='${programme.title}'")
            externalPlayerLauncher.launch(url, ch.name, programme.title)
            recordLiveHistory(ch, immediate = true)
        }
    }

    /** Replay a past programme from the channel's archive (seekable, like the Guide's "Watch from start"). */
    fun playCatchupProgramme(ch: ChannelEntity, programme: tv.own.owntv.core.database.entity.EpgProgrammeEntity) {
        val epoch = transitions.epoch
        viewModelScope.launch {
            liveAccessFor(ch) ?: return@launch // BUG-048: the shared live rule, as for a live tune
            val url = archiveUrls.forProgramme(ch, programme) ?: return@launch
            val sourceUa = withContext(Dispatchers.IO) { sourceDao.getById(ch.sourceId)?.userAgent }
            if (epoch != transitions.epoch) return@launch // the profile changed during the lookup
            // The archive URL shape decides whether ExoPlayer can take it at all (progressive .ts vs
            // .m3u8 vs an extension-less panel endpoint), so log it redacted — it's the first thing
            // needed when the HUD's engine toggle can't get a catch-up programme playing.
            SafeLog.i(ENGINE_TAG, "catch-up '${ch.name}' prog='${programme.title}' -> ${tv.own.owntv.core.network.HttpClient.redactUrl(url)}")
            _previewChannel.value = ch
            _timeshiftOffsetSec.value = null // guide archive isn't the live-rewind timeshift
            _catchupActive.value = true      // HUD: VOD engine toggle, not the live compatibility toggle
            clearLiveOnExo() // catch-up is a VOD-style archive on mpv, not the live ExoPlayer channel
            // isLive=false → seekable archive; isArchive → mid-GOP tolerant (hardware first, software rescue).
            player.play(url, title = ch.name, subtitle = programme.title, logoUrl = ch.displayLogoUrl, isLive = false, isArchive = true, userAgent = sourceUa, httpHeaders = ch.httpHeaders)
            // The picture is this programme's own airtime, not the present — drive the "watching" clock
            // from its start, exactly as the rewind path does from the archive's start.
            archiveBaseWall = programme.startMs
            startWatchingTick()
            // Watching a programme from a channel's archive is watching that channel — the external
            // catch-up path above has always recorded it, and this one silently did not, so the channel
            // never reached History or Recently watched when catch-up played in-app.
            recordLiveHistory(ch, immediate = true)
        }
    }

    // ---- Live rewind / timeshift -------------------------------------------------------------------
    // Watch a catch-up-capable live channel a few minutes behind the live edge (a missed goal, etc.) using
    // the provider's rolling archive (Xtream timeshift / M3U catchup), then jump back to live. The archive
    // is a VOD-style stream on mpv (isArchive, mid-GOP tolerant); "Go to live" returns to ExoPlayer.
    private val _timeshiftOffsetSec = MutableStateFlow<Int?>(null) // null = at the live edge; >0 = N s behind
    val timeshiftOffsetSec: StateFlow<Int?> = _timeshiftOffsetSec.asStateFlow()

    /** True when the channel on screen records an archive — the HUD then offers "Rewind" on live. */
    val canRewindLive: StateFlow<Boolean> =
        _previewChannel.map { it?.catchup == true }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private var timeshiftJob: Job? = null
    private var tickJob: Job? = null
    private var timeshiftStartWall = 0L // wall-clock time of the loaded archive's start (for the live counter)

    /** Wall-clock instant the loaded archive starts at, for both the rewind and the guide catch-up
     *  paths. Set alongside [timeshiftStartWall] so [watchingWallMs] works for either. */
    private var archiveBaseWall: Long? = null

    private fun clearWatchingClock() {
        watchingTickJob?.cancel()
        archiveBaseWall = null
        _watchingWallMs.value = null
    }

    private var watchingTickJob: Job? = null

    /** Advance [watchingWallMs] with playback. Used by the guide catch-up path; the rewind path folds
     *  the same update into its own "behind live" ticker rather than running a second loop. */
    private fun startWatchingTick() {
        watchingTickJob?.cancel()
        watchingTickJob = viewModelScope.launch {
            while (true) {
                val base = archiveBaseWall ?: break
                _watchingWallMs.value = base + player.position.value
                delay(1_000)
                // The archive ended or failed: stop claiming a time for a picture that is not there.
                if (player.error.value != null || !player.hasActiveStream) { _watchingWallMs.value = null; break }
            }
        }
    }
    /** Settings → Live rewind step (default 30 s), read live so a change applies without a restart. */
    private val rewindStepSec: StateFlow<Int> = settings.liveRewindStepSec
        .stateIn(
            viewModelScope, SharingStarted.Eagerly,
            tv.own.owntv.features.settings.data.SeekSteps.DEFAULT_LIVE_REWIND_STEP_SEC,
        )

    /** One press of the archive rewind/forward buttons. */
    fun rewindLive() = scrubLive(rewindStepSec.value)
    fun forwardLive() = scrubLive(-rewindStepSec.value)

    // ---- "Go back to…" — aim at a point in the archive instead of nudging toward it ----------------
    // The rewind button moves 30 s a press, so three hours back is a held key and a crawling counter.
    // These jump straight there. Same archive machinery ([scheduleTimeshiftLoad]), just a bigger offset,
    // so nothing about how a stream is opened changes.

    /** How deep [ch]'s archive is, in seconds — the bound every jump is clamped to. */
    private fun catchupWindowSec(ch: ChannelEntity): Int =
        (ch.catchupDays.takeIf { it > 0 } ?: DEFAULT_CATCHUP_DAYS) * 24 * 3600

    /** Offsets offered for [ch], nearest first. Empty when the channel has no archive. */
    fun catchupJumpOptions(ch: ChannelEntity): List<Int> =
        if (!ch.catchup) emptyList() else CatchupJumps.optionsFor(catchupWindowSec(ch))

    /** Offsets for the channel on screen — the player HUD's "Go back to…" list. */
    fun currentJumpOptions(): List<Int> = _previewChannel.value?.let { catchupJumpOptions(it) } ?: emptyList()

    /** Archive depth of [ch] / of the channel on screen, in seconds — the bound the exact-time picker
     *  clamps its day and HH:MM wheels to. */
    fun catchupWindowOf(ch: ChannelEntity): Int = if (!ch.catchup) 0 else catchupWindowSec(ch)
    fun currentCatchupWindowSec(): Int = _previewChannel.value?.let { catchupWindowOf(it) } ?: 0

    /** Jump the channel already on screen to [offsetSec] behind live (absolute, not relative — this is
     *  aiming, so a second pick from the list must not stack on top of the first). */
    fun jumpBackTo(offsetSec: Int) {
        val ch = _previewChannel.value ?: return
        if (!ch.catchup) return
        val off = offsetSec.coerceIn(1, catchupWindowSec(ch))
        _catchupActive.value = false // a live rewind, not a fixed programme: the HUD keeps its live chrome
        _timeshiftOffsetSec.value = off
        scheduleTimeshiftLoad(ch, off)
    }

    /** Open [ch] straight into its archive at [offsetSec] behind live, from the browse list — the
     *  channel is not playing yet, so this also arms CH+/CH− and records the watch, exactly as tuning
     *  it live would. Without that the channel-list overlay and zapping stay dead for the session. */
    fun playCatchupAt(ch: ChannelEntity, offsetSec: Int) {
        if (!ch.catchup || !mayShow(ch)) return
        val off = offsetSec.coerceIn(1, catchupWindowSec(ch))
        armZapList(ch)
        _previewChannel.value = ch
        _catchupActive.value = false
        _timeshiftOffsetSec.value = off
        scheduleTimeshiftLoad(ch, off)
        recordLiveHistory(ch, immediate = true)
    }

    /** Move [deltaSec] further back (+) or toward live (−) into the archive (also drives the timeline
     *  scrubber). Coalesced so holding a key scrubs freely and loads the archive once at the final point;
     *  reaching the live edge returns to the real-time stream. */
    fun scrubLive(deltaSec: Int) {
        val ch = _previewChannel.value ?: return
        if (!ch.catchup) return
        val maxBack = (ch.catchupDays.takeIf { it > 0 } ?: DEFAULT_CATCHUP_DAYS) * 24 * 3600
        val next = ((_timeshiftOffsetSec.value ?: 0) + deltaSec).coerceIn(0, maxBack)
        if (next == 0) { goToLive(); return }
        _timeshiftOffsetSec.value = next
        scheduleTimeshiftLoad(ch, next)
    }

    /**
     * Drop every trace of a live rewind: the pending archive load, the "behind live" ticker and the
     * offset the HUD reads from.
     *
     * Anything that puts the channel back on a real-time stream has to call this. The rewind lived in
     * its own state, apart from tune state, so an engine change (compatibility mode, a ladder fallback)
     * threw the user back to the live edge while the counter kept ticking upward against a stream that
     * was no longer the archive.
     */
    private fun clearTimeshift() {
        timeshiftJob?.cancel(); tickJob?.cancel()
        _timeshiftOffsetSec.value = null
        clearWatchingClock()
    }

    /** Jump back to the real-time live edge (back on the fast ExoPlayer engine). */
    fun goToLive() {
        clearTimeshift()
        _previewChannel.value?.let { ensurePlaying(it) }
    }

    private fun scheduleTimeshiftLoad(ch: ChannelEntity, offsetSec: Int) {
        timeshiftJob?.cancel(); tickJob?.cancel()
        val epoch = transitions.epoch
        timeshiftJob = viewModelScope.launch {
            delay(350) // coalesce rapid rewind/forward presses into one archive load
            val nowMs = System.currentTimeMillis()
            val startMs = nowMs - offsetSec * 1000L
            val tz = withContext(Dispatchers.IO) { settings.resolveCatchupTimeZone() }
            val (url, sourceUa) = withContext(Dispatchers.IO) {
                val source = sourceDao.getById(ch.sourceId) ?: return@withContext null
                archiveUrls.forTimeshift(ch, source, startMs, offsetSec, tz)?.let { it to source.userAgent }
            } ?: return@launch
            if (_timeshiftOffsetSec.value == null) return@launch // user jumped back to live meanwhile
            if (epoch != transitions.epoch) return@launch // the profile changed during the lookup
            // Keep the rewind instant semantic. The player HUD formats it with the current
            // localized context, so an in-session locale switch updates an already-visible subtitle.
            _previewChannel.value = ch
            clearLiveOnExo() // archive plays as a VOD-style mpv stream, not the live ExoPlayer channel
            player.play(
                url = url,
                title = ch.name,
                logoUrl = ch.displayLogoUrl,
                isArchive = true,
                userAgent = sourceUa,
                httpHeaders = ch.httpHeaders,
                rewindStartMs = startMs,
            )
            timeshiftStartWall = startMs
            archiveBaseWall = startMs
            startOffsetTick()
        }
    }

    /** Tick the "behind live" counter down as the archive plays forward (offset = realNow − watched time =
     *  realNow − (archive start + playback position)). Pausing makes it grow (you fall further behind). */
    private fun startOffsetTick() {
        tickJob?.cancel()
        tickJob = viewModelScope.launch {
            while (true) {
                delay(1_000)
                if (_timeshiftOffsetSec.value == null) break
                // The archive failed: there is nothing left to count against, and leaving the offset set
                // kept the rewind UI (and its "behind live" figure) alive over an error screen.
                if (player.error.value != null) { clearTimeshift(); break }
                // The stream is gone entirely (player stopped / another item took over). Stop ticking but
                // leave the offset alone — a reload in flight still counts as the same rewind.
                if (!player.hasActiveStream) break
                val behindSec = ((System.currentTimeMillis() - (timeshiftStartWall + player.position.value)) / 1000)
                _timeshiftOffsetSec.value = behindSec.toInt().coerceAtLeast(0)
                archiveBaseWall?.let { _watchingWallMs.value = it + player.position.value }
            }
        }
    }

    fun toggleFavorite(channel: ChannelEntity) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            if (favoriteIds.value.contains(channel.id)) {
                favoriteDao.remove(pid, MediaType.LIVE, channel.id)
            } else {
                favoriteDao.add(FavoriteEntity(profileId = pid, mediaType = MediaType.LIVE, itemId = channel.id))
            }
        }
    }

    /**
     * Stops ONLY the in-pane preview video (Sports Game Center took the pane), keeping [previewChannel]
     * and leaving the full-screen player untouched. Refocusing the channel replays it. No-op while the
     * preview engine is promoted to full-screen.
     */
    fun stopPanePreview() {
        if (_liveOnExo.value) return
        stalkerPreviewJob?.cancel()
        stalkerPreviewCmd = null
        if (previewEngine.currentUrl != null) previewEngine.stop()
    }

    /** Sports left the screen: a Stalker link lookup for its preview must not start one behind the next screen. */
    fun cancelPreviewLookup() { stalkerPreviewJob?.cancel() }

    /** BUG-025: the Sports pane's preview; [mayPlay] (Sports' own rules) is asked at each step. */
    fun previewFromSports(channel: ChannelEntity, mayPlay: (ChannelEntity) -> Boolean) =
        playPreview(channel) { mayPlay(channel) }

    /** Goes up on every profile change; the shell then closes its player. */
    private val _profileStops = MutableStateFlow(0)
    val profileStops: StateFlow<Int> = _profileStops.asStateFlow()

    /**
     * Phase 10N: the profile is changing. This view model always exists with the shell and owns both players, so it
     * ends all playback, whichever screen started it (Live TV, Sports, the Guide, a movie, an episode, a download;
     * full screen, mini player or audio only), with everything of it that could come back or still be read.
     */
    private fun endForProfileChange() {
        stopPreview()
        clearLiveOnExo()
        clearTimeshift()
        endTuneFeedback()
        cancelPendingZapRebuild()
        suspendedTunes = null
        historyJob?.cancel()
        _catchupActive.value = false
        _previewArmed.value = false
        _moveState.value = null
        previewEngine.endForProfileChange()
        player.endForProfileChange()
        zapListJob?.cancel()
        zapArmed = false
        zapCategoryId = null
        zapList = emptyList()
        _zapChannels.value = emptyList()
        _zapListTitle.value = null
        _zapListKey.value = null
        _canZap.value = false
        _showCategoryBrowser.value = false
        // Phase 10O Stage 6A: nothing the previous profile selected stays selected; the next one gets its own.
        if (::selection.isInitialized) selection.onProfileChange() else _selected.value = LiveKey.All
        _profileStops.value++
    }

    init {
        transitions.onChange(viewModelScope, clear = ::endForProfileChange)
    }

    fun stopPreview() {
        // Phase 8A (BUG-002/004/005/006): nothing started for this playback may run after it is stopped, and a
        // stale Stalker cmd must not make the next preview think it is already loaded.
        tuneJobs.onStop()
        stalkerPreviewCmd = null
        previewEngine.endStereoRecoverySession()
        setStalkerReconnect(null) // tearing down — no reconnect re-resolve should fire
        previewEngine.stop()
        player.stop()
        _previewChannel.value = null
    }

    /**
     * The programme currently airing on each of [channels] (channel id → title), looked up in ONE batch
     * against the stored bulk guide — same query the Home "On Now" rail uses. This powers the small
     * "current programme" subtitle under each channel row in the Live list and the in-player channel
     * overlay. Only the stored guide is consulted (no per-channel short-EPG API calls): a channel with no
     * guide simply has no entry here, and the row shows no second line. Returns only channels that
     * actually have something airing right now.
     */
    suspend fun nowPlayingFor(channels: List<ChannelEntity>): Map<Long, String> =
        epgReader.nowPlayingFor(channels, custom.value, epgOffset.value)

    private suspend fun currentProfileId(): Long? {
        return profileDao.existingProfileIdOrNull(settings.activeProfileId.first())
    }

    /** BUG-048: the shared live rule, checked at every live and catch-up start (see [tv.own.owntv.core.content.LivePlaybackAccess]). */
    private val livePlaybackAccess = tv.own.owntv.core.content.LivePlaybackAccess(
        { currentProfileId() }, channelDao, sourceDao,
        tv.own.owntv.features.home.HomeContentRulesReader(customize, profileDao, categoryDao, sourceDao),
    )

    /** BUG-048: the active profile's id when it may play [channel] right now, else null (fail closed). */
    private suspend fun liveAccessFor(channel: ChannelEntity): Long? = livePlaybackAccess.authorize(channel)

    private fun pagingSource(key: LiveKey, c: Ctx, query: String, sort: SettingsRepository.SortMode): PagingSource<Int, ChannelEntity> =
        livePagingSource(
            key = key,
            profileId = c.profileId,
            sourceIds = c.sourceIds,
            query = query,
            sort = sort,
            channelDao = channelDao,
            customCategoryDao = customCategoryDao,
            contextKey = { folderContextKeys.value[it] },
            hasManualOrder = { it in orderedContexts.value },
        )

    fun enterMoveMode(channel: ChannelEntity, key: LiveKey) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            val contextKey = when (key) {
                is LiveKey.Folder -> folderContextKeys.value[key.id] ?: return@launch
                is LiveKey.Custom -> key.id
                LiveKey.Favorites -> ContentOrderEntity.FAV_CONTEXT
                else -> return@launch
            }
            val items = when (key) {
                is LiveKey.Folder -> channelDao.snapshotByCategoryManual(key.id, pid, contextKey, 5000)
                is LiveKey.Custom -> customCategoryDao.snapshotChannels(pid, key.id, ctx.value.sourceIds.ifEmpty { listOf(-1L) }, 5000)
                LiveKey.Favorites -> channelDao.snapshotFavoritesManual(pid, contextKey, ctx.value.sourceIds.ifEmpty { listOf(-1L) }, 5000)
                // Catch-up joins History/All as a computed view: it has no stored order to move within.
                LiveKey.History, LiveKey.All, LiveKey.Catchup -> return@launch
            }
            val idx = items.indexOfFirst { it.id == channel.id }
            if (idx < 0) return@launch
            _moveState.value = ChannelMoveState(items, idx, contextKey)
            // Manual order is only visible in playlist order, so Move switches the list to it — but that
            // is a means, not a choice the user made. Remember what they had so Cancel can put it back.
            sortBeforeMove = sortMode.value
            settings.setSortLive(SettingsRepository.SortMode.PLAYLIST)
        }
    }

    /** The sort the user was on before [enterMoveMode] switched the list to playlist order. */
    private var sortBeforeMove: SettingsRepository.SortMode? = null

    fun moveUp() {
        val s = _moveState.value ?: return
        if (s.activeIndex == 0) return
        val list = s.items.toMutableList()
        val i = s.activeIndex
        list[i - 1] = s.items[i]; list[i] = s.items[i - 1]
        _moveState.value = s.copy(items = list, activeIndex = i - 1)
    }

    fun moveDown() {
        val s = _moveState.value ?: return
        if (s.activeIndex == s.items.size - 1) return
        val list = s.items.toMutableList()
        val i = s.activeIndex
        list[i + 1] = s.items[i]; list[i] = s.items[i + 1]
        _moveState.value = s.copy(items = list, activeIndex = i + 1)
    }

    fun commitMove() {
        val s = _moveState.value ?: return
        _moveState.value = null
        sortBeforeMove = null // the new order IS playlist order — staying on it is the point
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            contentOrderDao.replaceContext(
                profileId = pid,
                type = MediaType.LIVE,
                contextKey = s.contextKey,
                rows = s.items.mapIndexed { i, ch ->
                    ContentOrderEntity(profileId = pid, mediaType = MediaType.LIVE, contextKey = s.contextKey, itemId = ch.id, position = i)
                },
            )
        }
    }

    fun cancelMove() {
        _moveState.value = null
        // Cancel means nothing changed — including the sort Move switched away from.
        val previous = sortBeforeMove ?: return
        sortBeforeMove = null
        if (previous != SettingsRepository.SortMode.PLAYLIST) {
            viewModelScope.launch { settings.setSortLive(previous) }
        }
    }

    fun removeFromHistory(channelId: Long) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            historyDao.remove(pid, MediaType.LIVE, channelId)
        }
    }

    private fun countFlow(key: LiveKey, rules: SectionRules): Flow<Int> =
        liveCountFlow(
            key, rules, channelDao, customCategoryDao,
            favoriteIds = { favoriteDao.observeFavoriteIds(rules.profileId, MediaType.LIVE).first().toSet() },
            historyIds = { historyDao.itemIdsOnce(rules.profileId, MediaType.LIVE).toSet() },
            folderContextKey = { id -> folderContextKeys.value[id] },
        )

    private companion object {
        const val ENGINE_TAG = "LiveEngine"

        /** How long a channel must stay tuned before it counts as watched — see [recordLiveHistory]. */
        const val HISTORY_DEBOUNCE_MS = 5_000L
        const val TAG = "OwnTVHome"
        // In-player channel lists: one category is normally far smaller, but cap the uncategorized
        // → All Channels fallback so a huge playlist can't be pulled into memory on every tune.
        const val ZAP_LIST_LIMIT = 2_000

        /** How long a CH+/- step waits before it actually opens the stream. Comfortably longer than the
         *  ~170 ms D-pad repeat, so a held key resolves to one tune, and short enough that a single
         *  deliberate step still feels immediate. */
        const val ZAP_TUNE_DELAY_MS = 500L
        const val HISTORY_LIST_LIMIT = 30
        val defaultRail = listOf(
            LiveRailItem(LiveKey.Favorites, icon = OwnTVIcon.FAVORITE),
            LiveRailItem(LiveKey.History, icon = OwnTVIcon.HISTORY),
            LiveRailItem(LiveKey.All),
        )

        /** [defaultRail] with the Catch-up entry inserted before All when [hasCatchup]. */
        fun railWithCatchup(hasCatchup: Boolean): List<LiveRailItem> =
            if (!hasCatchup) defaultRail
            // CATCHUP (a TV with a replay loop), not EPG or a calendar: this rail is the guide-free
            // route, and a calendar next to Favorites/History would read as "schedule" — the one thing
            // it deliberately is not.
            else defaultRail.dropLast(1) + LiveRailItem(LiveKey.Catchup, icon = OwnTVIcon.CATCHUP) + defaultRail.last()
        const val ZAP_WINDOW_HALF = 50 // channels loaded on each side of the tuned channel for CH+/-
        /** How long ExoPlayer gets to reach a first frame (or an error) before the channel goes to mpv,
         *  *on top of* any requested pre-buffer. Past this it is not slow, it is stuck — see
         *  [watchExoOutcome].
         *
         *  Was 25s while a channel could buffer forever without starting; the engine now calls that in
         *  about four seconds and fails the load ([LivePreviewEngine.openWatchdog]), so the only thing
         *  left to wait for is a genuinely slow panel. Still not 5s: a 4K channel on a distant panel
         *  legitimately spends several seconds on the first segment plus decoder setup, and bouncing those
         *  off the faster engine costs more than the extra seconds save. */
        const val EXO_OPEN_TIMEOUT_MS = 12_000L
        /** How long a channel that HAS played may stay stalled before it goes to mpv — see
         *  [watchExoAfterFirstFrame]. Sized to sit above a real recovery (the engine waits 12s to call a
         *  buffer a stall, then reconnects after 1.5s, and a second attempt lands ~28s in) while ending
         *  well short of the full ladder's two-plus minutes of frozen picture. */
        const val EXO_STALL_HANDOFF_MS = 30_000L

        /** How long mpv gets to produce a picture before the channel moves to the next rung of the
         *  ladder — see [watchMpvOutcome]. Looser than ExoPlayer's: mpv runs its own open watchdog
         *  (10s) plus a retry and a format alternate underneath this one, and cutting in before that
         *  finishes would throw away attempts that often succeed. */
        const val MPV_OPEN_TIMEOUT_MS = 35_000L

        /** Minimum gap between two "stopped playing" lines for the same tune (see [watchExoAfterFirstFrame]). */
        private const val STALL_LOG_THROTTLE_MS = 5_000L
    }
}
