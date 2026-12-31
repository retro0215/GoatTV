package tv.own.owntv.features.multiscreen

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.res.stringResource
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemContentType
import androidx.paging.compose.itemKey
import coil3.compose.AsyncImage
import tv.own.owntv.R
import tv.own.owntv.core.epg.displayLogoUrl
import tv.own.owntv.ui.components.FocusableSurface
import tv.own.owntv.ui.components.longPressMenuGuard
import tv.own.owntv.ui.components.windowSafeCombinedClickable
import tv.own.owntv.ui.theme.GlassSurface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import tv.own.owntv.player.track
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.network.StreamingHttpClient
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.ui.theme.OwnTVTheme
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import tv.own.owntv.player.ownTVRenderers
import tv.own.owntv.player.AudioOutputPolicy
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.OwnTVButton
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.network.StreamHeaders
import tv.own.owntv.ui.components.OwnTVButtonStyle
import tv.own.owntv.ui.components.dialogPanel
import tv.own.owntv.ui.components.modalScrim
import tv.own.owntv.ui.components.SearchBar
import tv.own.owntv.ui.components.trapAllFocusExit
import tv.own.owntv.features.live.LiveKey
import tv.own.owntv.features.live.LiveRailItem
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.extractor.DefaultExtractorsFactory
import tv.own.owntv.ui.theme.Dimens
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.flow.*
import tv.own.owntv.core.diagnostics.SafeLog

enum class MultiscreenModal { NONE, ACTION_MENU, CHANNEL_PICKER, FULLSCREEN_HUD }

/** P2-E: Performance Mode looks at the grid this often; its hint shows this long, once per app run. */
private const val PERFORMANCE_TICK_MS = 5_000L
private const val PERFORMANCE_HINT_MS = 12_000L
private var performanceHintShown = false

private class FocusRestoreGate {
    var lastModal: MultiscreenModal = MultiscreenModal.NONE
    var pending: Boolean = false
}

@UnstableApi
private fun buildMultiscreenLoadControl(context: Context): DefaultLoadControl {
    // PERF-002: the constrained buffers follow the device's memory class, not only the onn's model name.
    val b = MultiscreenBufferPolicy.forDevice(context)

    SafeLog.d("MultiscreenDiag", "Building LoadControl: min=${b.minBufferMs}, max=${b.maxBufferMs}, constrained=${b.constrained}")

    return DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            b.minBufferMs,
            b.maxBufferMs,
            b.bufferForPlaybackMs,
            b.bufferForPlaybackAfterRebufferMs
        )
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()
}

@UnstableApi
private fun buildMultiscreenPlayer(
    context: Context,
    streamingHttp: StreamingHttpClient,
    /** Read for every request, so a recovery can switch the tile's identity without a new player. */
    ua: () -> String,
    headers: Map<String, String>,
    surroundMode: tv.own.owntv.player.SurroundMode,
    hwDecoding: Boolean,
    /** Settings → Preferred audio language (blank = none), read when the tile's tracks arrive. */
    preferredAudioLanguage: () -> String? = { null },
): ExoPlayer {
    val renderers = ownTVRenderers(
        context,
        forceStereo = !AudioOutputPolicy.allowsMultichannel(surroundMode),
        softwareFirst = !hwDecoding,
        engine = "ms",
    )
    val requestHeaders = headers.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
    val dataSourceFactory = androidx.media3.datasource.DataSource.Factory {
        OkHttpDataSource.Factory(streamingHttp.client)
            .setUserAgent(ua())
            .setDefaultRequestProperties(requestHeaders)
            .createDataSource()
    }

    val cc1 = Format.Builder()
        .setSampleMimeType(MimeTypes.APPLICATION_CEA608)
        .setAccessibilityChannel(1)
        .build()

    val extractorsFactory = DefaultExtractorsFactory().setTsSubtitleFormats(listOf(cc1))

    val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)

    val audioAttributes = androidx.media3.common.AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    return ExoPlayer.Builder(context)
        .setRenderersFactory(renderers)
        .setMediaSourceFactory(mediaSourceFactory)
        .setLoadControl(buildMultiscreenLoadControl(context))
        // AUDIO-013: tiles never take Android audio focus themselves; the audible tile is PlaybackSession's.
        .setAudioAttributes(audioAttributes, false)
        .build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
            playWhenReady = true
            // AUDIO-010: tiles followed neither the preferred audio language nor the main-audio rule, so a
            // focused tile could speak the commentary. Same rules as Live TV (GoatTV first).
            if (tv.own.owntv.BuildConfig.LIVE_MAIN_AUDIO_GUARD) {
                val lang = preferredAudioLanguage()?.takeIf { it.isNotBlank() }
                if (lang != null) trackSelectionParameters = trackSelectionParameters.buildUpon().setPreferredAudioLanguage(lang).build()
                addListener(
                    tv.own.owntv.player.TileMainAudioGuard(
                        player = this,
                        preferredLanguage = preferredAudioLanguage,
                        audioDescriptionRequested = { tv.own.owntv.player.LiveMainAudio.audioDescriptionRequested(context) },
                    ),
                )
            }
        }
}

/** The production tile state: tiles built by [buildMultiscreenPlayer], recoveries scheduled on [scope]. */
@UnstableApi
internal fun multiscreenState(
    context: Context,
    streamingHttp: StreamingHttpClient,
    scope: kotlinx.coroutines.CoroutineScope,
    isShown: (Long) -> Boolean,
    preferredAudioLanguage: () -> String?,
): MultiscreenState = MultiscreenState(
    newPlayer = { channel, _, surroundMode, hwDecoding, userAgent ->
        buildMultiscreenPlayer(
            context = context,
            streamingHttp = streamingHttp,
            ua = userAgent,
            headers = StreamHeaders.decode(channel.httpHeaders),
            surroundMode = surroundMode,
            hwDecoding = hwDecoding,
            preferredAudioLanguage = preferredAudioLanguage,
        )
    },
    scope = scope,
    isShown = isShown,
    // Phase 10O Stage 6B-2: a new tile's decoder starts only once the grid has been laid out (and drawn) with it, so
    // the other tiles' surfaces are not moved and resized in the same frame a new decoder is allocated.
    startGate = {
        androidx.compose.runtime.withFrameNanos { }
        androidx.compose.runtime.withFrameNanos { }
    },
)

/** Phase 10O Stage 6B-1: buffering shorter than this shows no spinner. */
private const val BUFFERING_SPINNER_DELAY_MS = 1_000L

/** Mobile Multiview's tile padding: each tile sits this far inside its rect, so tiles show a gap. */
private val TILE_INSET = 4.dp

/** Mobile Multiview's controls timeout. */
private const val STRIP_HIDE_MS = 4_000L

// D-pad neighbours and Move Mode need the grid's shape, not its pixels; any 16:9 area gives the same.
private const val SHAPE_W = 1600f
private const val SHAPE_H = 900f

private fun shapeOf(count: Int) = MultiscreenLayout.rects(count, SHAPE_W, SHAPE_H)

private fun directionOf(key: Key): MultiscreenDirection? = when (key) {
    Key.DirectionLeft -> MultiscreenDirection.LEFT
    Key.DirectionRight -> MultiscreenDirection.RIGHT
    Key.DirectionUp -> MultiscreenDirection.UP
    Key.DirectionDown -> MultiscreenDirection.DOWN
    else -> null
}

@OptIn(UnstableApi::class)
@Composable
fun MultiscreenScreen(
    onBack: () -> Unit,
    onChildFocused: () -> Unit,
    modifier: Modifier = Modifier,
    vm: MultiscreenViewModel = koinViewModel()
) {
    // 4.6.7: background work (Sports' first fill) waits while Multiscreen is open.
    tv.own.owntv.player.PlaybackActivityHold()
    val context = LocalContext.current
    val streamingHttp = koinInject<StreamingHttpClient>()
    val settings = koinInject<SettingsRepository>()
    val mpvPlayer = koinInject<tv.own.owntv.player.OwnTVPlayer>()
    val livePreviewEngine = koinInject<tv.own.owntv.player.LivePreviewEngine>()
    val channels by vm.channels.collectAsStateWithLifecycle()
    val sources by vm.sources.collectAsStateWithLifecycle()
    val audioFocusIndex by vm.audioFocusIndex.collectAsStateWithLifecycle()
    val maxTiles = vm.maxTiles
    val surroundMode by settings.surroundMode.collectAsStateWithLifecycle(tv.own.owntv.player.SurroundMode.AUTO)
    val hwDecoding by settings.hwDecoding.collectAsStateWithLifecycle(true)

    val preferredAudioLang by settings.preferredAudioLang.collectAsStateWithLifecycle("")
    val currentAudioLang by rememberUpdatedState(preferredAudioLang)
    val tileScope = rememberCoroutineScope()
    val currentTiles by rememberUpdatedState(channels)
    val msState = remember {
        multiscreenState(
            context, streamingHttp, tileScope,
            isShown = { id -> currentTiles.any { it.id == id } },
        ) { currentAudioLang }
    }
    val playbackSession = koinInject<tv.own.owntv.player.PlaybackSession>()
    val toast = tv.own.owntv.ui.components.rememberInAppToast()
    val connectionLimitMessage = stringResource(R.string.content_multiscreen_connection_limit)
    val notAllowedMessage = stringResource(R.string.content_multiscreen_not_allowed)
    var activeModal by remember { mutableStateOf(MultiscreenModal.NONE) }
    var actionMenuChannelId by remember { mutableStateOf<Long?>(null) }
    var fullscreenChannelId by remember { mutableStateOf<Long?>(null) }
    var moveModeIndex by remember { mutableStateOf<Int?>(null) }
    // Move Mode's destination: the tile the moving one will trade places with on OK.
    var moveTargetIndex by remember { mutableStateOf<Int?>(null) }
    var originalChannels by remember { mutableStateOf<List<ChannelEntity>>(emptyList()) }
    // Set while the picker is open to replace this tile's channel rather than add a tile.
    var replaceTargetId by remember { mutableStateOf<Long?>(null) }

    // ---- P2-E: Performance Mode (prototype). Off unless the customer turns it on in a tile's menu. ----
    val performanceOn by vm.performanceMode.collectAsStateWithLifecycle()
    val performance = remember { vm.performance.also { it.reopened(android.os.SystemClock.elapsedRealtime()) } }
    var performanceSwapped by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var performanceHint by remember { mutableStateOf(false) }
    /** Stop the tile's stream first, then put [to] in its place (never two streams for one tile). */
    fun performanceReplace(index: Int, fromId: Long, to: ChannelEntity): Boolean {
        if (channels.getOrNull(index)?.id != fromId || channels.any { it.id == to.id }) return false
        if (vm.replaceResult(index, to) != MultiscreenAddResult.ADDED) return false
        msState.release(fromId)
        if (!vm.replaceChannel(index, to)) return false
        if (fullscreenChannelId == fromId) fullscreenChannelId = to.id
        if (actionMenuChannelId == fromId) actionMenuChannelId = to.id
        return true
    }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(PERFORMANCE_TICK_MS)
            val tiles = channels
            if (tiles.isEmpty()) continue
            val at = android.os.SystemClock.elapsedRealtime()
            val gridShown = fullscreenChannelId == null && activeModal == MultiscreenModal.NONE && moveModeIndex == null
            val dropping = msState.droppingIds().any { id -> tiles.any { it.id == id } }
            if (dropping && gridShown && !performanceOn && !performanceHintShown) {
                performanceHintShown = true
                performanceHint = true
            }
            val siblings = if (performanceOn) tiles.associate { it.id to vm.siblingsOf(it) } else emptyMap()
            val action = performance.tick(
                atMs = at,
                enabled = performanceOn,
                gridShown = gridShown,
                dropping = dropping,
                tiles = tiles.mapIndexed { i, ch ->
                    PerformancePlanner.Tile(i, ch, msState.measuredHeight(ch.id), audible = i == audioFocusIndex || ch.id == msState.audibleId.value, fullscreen = ch.id == fullscreenChannelId)
                },
                siblingsOf = { siblings[it.id].orEmpty() },
                heightOf = msState::measuredHeight,
            )
            when (action) {
                null -> Unit
                is PerformanceMode.Action.Apply -> {
                    val sw = action.swap
                    if (performanceReplace(sw.index, sw.from.id, sw.to)) performance.applied(sw, at) else performance.refused(sw)
                    SafeLog.i("MultiscreenDiag", "PERF_SWAP from=${sw.from.id} to=${sw.to.id} fromHeight=${sw.fromHeight} toHeight=${sw.toHeight}")
                }
                is PerformanceMode.Action.Restore -> {
                    val ok = performanceReplace(action.index, action.current.id, action.original)
                    SafeLog.i("MultiscreenDiag", "PERF_RESTORE from=${action.current.id} to=${action.original.id} why=${action.why} done=$ok")
                }
            }
            performanceSwapped = performance.swapped.keys.toSet()
        }
    }
    LaunchedEffect(performanceHint) {
        if (performanceHint) { kotlinx.coroutines.delay(PERFORMANCE_HINT_MS); performanceHint = false }
    }

    // Top control strip. Only composed while shown, so a hidden control can never hold focus.
    var stripVisible by remember { mutableStateOf(true) }
    var stripInteraction by remember { mutableLongStateOf(0L) }
    var stripHasFocus by remember { mutableStateOf(false) }
    var stripFocusPending by remember { mutableStateOf(false) }

    // True from the moment a modal closes until focus is restored to the intended tile. Closing the
    // picker drops focus, and a stray tile could take it for the ~60 ms before the restore — enough to
    // flip audio to the wrong tile. Plain holder, set during composition so it is in place before the
    // modal leaves the tree.
    val focusRestore = remember { FocusRestoreGate() }
    if (focusRestore.lastModal != activeModal) {
        if (activeModal == MultiscreenModal.NONE && moveModeIndex == null && fullscreenChannelId == null) {
            focusRestore.pending = true
        }
        focusRestore.lastModal = activeModal
    }

    // Focus requesters for grid tiles and Add button. Keyed by stable ChannelEntity.id.
    val tileRequesters = remember { mutableStateMapOf<Long, FocusRequester>() }
    val addRequester = remember { FocusRequester() }
    val stripRequester = remember { FocusRequester() }

    val canAddMore = channels.size < maxTiles
    val stripAvailable = channels.isNotEmpty() && fullscreenChannelId == null &&
        moveModeIndex == null && activeModal == MultiscreenModal.NONE
    val stripShown = stripAvailable && stripVisible

    fun pokeStrip() {
        stripVisible = true
        stripInteraction = System.nanoTime()
    }

    fun focusAudibleTile() {
        val id = channels.getOrNull(audioFocusIndex)?.id ?: channels.firstOrNull()?.id
        id?.let { tileRequesters[it] }?.let { runCatching { it.requestFocus() } }
    }

    // 4.6.1: whether the app is on screen. Home, the screensaver or TV off stop the activity; the tiles were
    // left decoding, and the focused one playing sound, behind the Android TV home screen.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var appVisible by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
    }
    val currentChannels by rememberUpdatedState(channels)
    val currentFullscreenId by rememberUpdatedState(fullscreenChannelId)
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                // Parked right here, not by an effect: a stopped activity may not get another frame to
                // recompose in. The players stay, so the layout, the channels and the audio choice survive.
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    appVisible = false
                    msState.setActive(MultiscreenDecoders.activeIds(currentChannels.map { it.id }, currentFullscreenId, visible = false))
                }
                // Resumed by the effect below, after recomposition, so each decoder starts on its tile's surface.
                androidx.lifecycle.Lifecycle.Event.ON_START -> appVisible = true
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Park the hidden tiles before the grid recomposes, so their decoders are stopped rather than moved
    // onto a placeholder surface when their views leave.
    fun enterFullscreen(channelId: Long) {
        msState.setActive(MultiscreenDecoders.activeIds(channels.map { it.id }, channelId, appVisible))
        fullscreenChannelId = channelId
    }

    // A fullscreen tile removed from the grid ends fullscreen; otherwise every tile would stay parked.
    LaunchedEffect(channels) {
        if (fullscreenChannelId != null && MultiscreenDecoders.shownFullscreen(channels.map { it.id }, fullscreenChannelId) == null) {
            fullscreenChannelId = null
        }
    }

    // Back in the grid, parked tiles resume — after recomposition, so their new views are already there
    // and the decoders start on the tile's own surface. Back from the background, the same rule resumes
    // the grid, or only the fullscreen tile when the layout was left in fullscreen.
    LaunchedEffect(channels, fullscreenChannelId, appVisible) {
        msState.setActive(MultiscreenDecoders.activeIds(channels.map { it.id }, fullscreenChannelId, appVisible))
    }

    // Recovery Handler: Ensure Back button ALWAYS works from Multiscreen.
    BackHandler {
        when {
            activeModal != MultiscreenModal.NONE -> activeModal = MultiscreenModal.NONE
            fullscreenChannelId != null -> fullscreenChannelId = null
            moveModeIndex != null -> {
                vm.setChannels(originalChannels)
                moveModeIndex = null
                moveTargetIndex = null
            }
            // Back from the control strip returns to the grid; only Back from the grid leaves.
            stripHasFocus -> focusAudibleTile()
            else -> onBack()
        }
    }

    // Replace mode belongs to one picker session only.
    LaunchedEffect(activeModal) {
        if (activeModal != MultiscreenModal.CHANNEL_PICKER) replaceTargetId = null
    }

    // Centralized audio focus logic.
    val focusedId = remember(channels, audioFocusIndex, fullscreenChannelId, activeModal, moveModeIndex, actionMenuChannelId) {
        if (activeModal != MultiscreenModal.NONE && actionMenuChannelId != null) {
            actionMenuChannelId
        } else if (moveModeIndex != null && actionMenuChannelId != null) {
            actionMenuChannelId
        } else {
            fullscreenChannelId ?: channels.getOrNull(audioFocusIndex)?.id
        }
    }

    // Keyed on the player set, not just its size: Replace swaps one player for another at the same
    // count, and the new one must be muted like any other unfocused tile.
    val playerIds = msState.players.keys.toSet()
    LaunchedEffect(focusedId, playerIds) {
        msState.applyAudioFocus(focusedId)
    }
    // AUDIO-013: the audible tile is the app's playback session (audio focus, ducking, media keys), like every other
    // engine; it outranks the shell's choice while Multiscreen is open and is handed back when Multiscreen closes.
    // WP-C: the audible tile is the focused one, or a playing tile while the focused one has failed.
    val audibleTileId = msState.audibleId.value
    val audibleEngine = audibleTileId?.takeIf { it in playerIds }?.let { msState.engineFor(it) }
    DisposableEffect(audibleEngine) {
        playbackSession.attachOverlay(audibleEngine)
        onDispose { playbackSession.attachOverlay(null) }
    }
    // Playback reliability: Multiscreen used to hold nothing, so a quiet remote let the TV sleep under the tiles.
    // The audible tile keeps the screen on, through its own buffering and recoveries; leaving releases it.
    val keepAwake = koinInject<tv.own.owntv.player.PlaybackKeepAwake>()
    // PLAY-KEEPAWAKE-001: with every tile muted nothing is audible, and Multiscreen held nothing at all. Then the first
    // playing tile (screen order) keeps the screen on instead; switching between tiles keeps the same holder.
    val tileEngines = remember(channels, playerIds) { channels.filter { it.id in playerIds }.mapNotNull { msState.engineFor(it.id) } }
    val keepAwakeEngine by produceState<MultiscreenExoEngine?>(audibleEngine, audibleEngine, tileEngines) {
        if (audibleEngine != null || tileEngines.isEmpty()) {
            value = audibleEngine
            return@produceState
        }
        kotlinx.coroutines.flow.combine(tileEngines.map { e ->
            kotlinx.coroutines.flow.combine(e.isPlaying, e.buffering, e.error) { playing, buf, err ->
                tv.own.owntv.player.PlaybackKeepAwake.TileActivity(playing, buf, err != null)
            }
        }) { tiles -> tv.own.owntv.player.PlaybackKeepAwake.keepAwakeTile(tiles.toList()) }
            .distinctUntilChanged()
            .collect { index -> value = index?.let(tileEngines::getOrNull) }
    }
    LaunchedEffect(keepAwakeEngine) {
        val engine = keepAwakeEngine
        if (engine == null) {
            keepAwake.report("multiscreen", tv.own.owntv.player.PlaybackKeepAwake.Activity.STOPPED)
            return@LaunchedEffect
        }
        val loaded = kotlinx.coroutines.flow.MutableStateFlow(true)
        val noPause = kotlinx.coroutines.flow.MutableStateFlow(false)
        keepAwake.track(this, "multiscreen", engine.isPlaying, engine.buffering, engine.error, loaded, noPause).join()
    }
    DisposableEffect(Unit) {
        onDispose { keepAwake.report("multiscreen", tv.own.owntv.player.PlaybackKeepAwake.Activity.STOPPED, deliberate = true) }
    }

    // Restore focus when modal closes, move mode ends, or fullscreen is exited.
    LaunchedEffect(activeModal, moveModeIndex, fullscreenChannelId) {
        if (activeModal == MultiscreenModal.NONE && moveModeIndex == null && fullscreenChannelId == null) {
            kotlinx.coroutines.delay(60.milliseconds)
            val restoreId = actionMenuChannelId?.takeIf { id -> channels.any { it.id == id } }
                ?: channels.getOrNull(audioFocusIndex)?.id
            val target = restoreId?.let { tileRequesters[it] } ?: addRequester
            runCatching { target.requestFocus() }
            // Audio goes straight to the restored tile; stray focus during the delay was ignored.
            focusRestore.pending = false
            channels.indexOfFirst { it.id == restoreId }.takeIf { it >= 0 }?.let(vm::setAudioFocus)
        } else {
            // A move or fullscreen took over before the restore ran; never leave tile audio gated.
            focusRestore.pending = false
        }
    }

    // Ensure focus stays on the moving tile during Move mode.
    LaunchedEffect(moveModeIndex, channels) {
        if (moveModeIndex != null) {
            channels.getOrNull(moveModeIndex!!)?.id?.let { id ->
                tileRequesters[id]?.let { requester ->
                    runCatching { requester.requestFocus() }
                }
            }
        }
    }

    // Capture the original channels when entering Move mode to support Cancel.
    LaunchedEffect(moveModeIndex) {
        if (moveModeIndex != null && originalChannels.isEmpty()) {
            originalChannels = channels
        } else if (moveModeIndex == null) {
            originalChannels = emptyList()
        }
    }

    // Auto-hide, standing down while the strip itself has focus so a focused control never vanishes.
    LaunchedEffect(stripVisible, stripInteraction, stripHasFocus) {
        if (stripVisible && !stripHasFocus) {
            kotlinx.coroutines.delay(STRIP_HIDE_MS.milliseconds)
            stripVisible = false
        }
    }
    LaunchedEffect(stripShown) {
        if (!stripShown) stripHasFocus = false
    }
    // UP from a top-row tile: the strip is composed first, then focused on the next frame.
    LaunchedEffect(stripFocusPending, stripShown) {
        if (stripFocusPending && stripShown) {
            kotlinx.coroutines.delay(16.milliseconds)
            runCatching { stripRequester.requestFocus() }
            stripFocusPending = false
        } else if (stripFocusPending && !stripAvailable) {
            stripFocusPending = false
        }
    }

    DisposableEffect(Unit) {
        livePreviewEngine.setAudioSuspended(true)
        mpvPlayer.stop()
        // 4.6.1: nothing may come back underneath the tiles. Live TV and Sports stop their preview before
        // opening Multiscreen; if one is still loaded, stop it too, or Home would remember it and the return
        // would re-tune a third, hidden stream. Any restore still pending is dropped for the same reason.
        if (livePreviewEngine.currentUrl != null) livePreviewEngine.stop()
        livePreviewEngine.discardBackgroundRestore()
        mpvPlayer.discardBackgroundRestore()
        onDispose {
            livePreviewEngine.setAudioSuspended(false)
            msState.releaseAll()
        }
    }

    DisposableEffect(channels) {
        msState.releaseUnused(channels.map { it.id }.toSet())
        onDispose {}
    }

    // Phase 10O Stage 6B-2: the system's memory warnings reach the tiles while Multiscreen is open.
    DisposableEffect(msState) {
        val onTrim: (Int) -> Unit = { level -> msState.onMemoryPressure(level) }
        MultiscreenMemoryPressure.register(onTrim)
        onDispose { MultiscreenMemoryPressure.unregister(onTrim) }
    }

    Box(modifier = modifier
        .fillMaxSize()
        .background(Color.Black)
    ) {
        if (channels.isEmpty() && activeModal != MultiscreenModal.CHANNEL_PICKER) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.content_multiscreen_empty), color = Color.White)
                    Spacer(Modifier.height(16.dp))
                    OwnTVButton(
                        label = stringResource(R.string.content_multiscreen_add),
                        onClick = { activeModal = MultiscreenModal.CHANNEL_PICKER; actionMenuChannelId = null },
                        icon = OwnTVIcon.ADD,
                        modifier = Modifier.focusRequester(addRequester)
                    )
                }
            }
        } else {
            Box(modifier = Modifier
                .fillMaxSize()
                .onPreviewKeyEvent { event ->
                    val from = moveModeIndex
                    if (from != null) {
                        val direction = directionOf(event.key)
                        val isAction = event.key == Key.Enter || event.key == Key.DirectionCenter || event.key == Key.Back

                        if (direction != null || isAction) {
                            if (event.type == KeyEventType.KeyDown) {
                                if (direction != null) {
                                    // Arrows only pick the destination; nothing moves until OK.
                                    val current = moveTargetIndex ?: from
                                    MultiscreenLayout.neighbour(shapeOf(channels.size), current, direction)
                                        ?.let { moveTargetIndex = it }
                                }
                            } else if (event.type == KeyEventType.KeyUp) {
                                if (isAction) {
                                    if (event.key == Key.Back) {
                                        vm.setChannels(originalChannels)
                                    } else {
                                        val to = moveTargetIndex ?: from
                                        if (to != from && from in channels.indices) {
                                            actionMenuChannelId = channels[from].id
                                            vm.swapChannels(from, to)
                                        }
                                    }
                                    moveModeIndex = null
                                    moveTargetIndex = null
                                }
                            }
                            return@onPreviewKeyEvent true
                        }
                    }
                    // Any key wakes the control strip, as a tap does on Mobile.
                    if (event.type == KeyEventType.KeyDown && stripAvailable) pokeStrip()
                    false
                }
            ) {
                val shownFullscreenId = MultiscreenDecoders.shownFullscreen(channels.map { it.id }, fullscreenChannelId)
                // Fullscreen is the same tile, grown to the whole screen: its PlayerView and surface stay
                // put, so its decoder never changes surface on the way in or out.
                MultiscreenGrid(
                    channels = channels,
                    sources = sources,
                    msState = msState,
                    surroundMode = surroundMode,
                    hwDecoding = hwDecoding,
                    audibleId = audibleTileId,
                    fullscreenId = shownFullscreenId,
                    moveModeIndex = moveModeIndex,
                    moveTargetIndex = moveTargetIndex,
                    // As before, the fullscreen tile stays focusable under its HUD and menu.
                    isModalOpen = activeModal != MultiscreenModal.NONE && shownFullscreenId == null,
                    tileRequesters = tileRequesters,
                    onTileFocused = {
                        if (shownFullscreenId == null && activeModal == MultiscreenModal.NONE && !focusRestore.pending) vm.setAudioFocus(it)
                        onChildFocused()
                    },
                    onTileClick = {
                        if (shownFullscreenId != null) {
                            activeModal = MultiscreenModal.FULLSCREEN_HUD
                        } else if (activeModal == MultiscreenModal.NONE && moveModeIndex == null) {
                            val id = channels[it].id
                            // BUG-020: OK on a failed tile means Retry (its button could never take focus).
                            if (msState.failureOf(id) != null) {
                                msState.retry(id)
                            } else {
                                actionMenuChannelId = id
                                enterFullscreen(id)
                            }
                        }
                    },
                    onTileLongClick = {
                        if (activeModal == MultiscreenModal.NONE && moveModeIndex == null) {
                            actionMenuChannelId = channels[it].id
                            activeModal = MultiscreenModal.ACTION_MENU
                        }
                    },
                    onTopEdgeUp = {
                        if (shownFullscreenId == null) {
                            pokeStrip()
                            if (canAddMore) stripFocusPending = true
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )

                val hudChannel = channels.firstOrNull { it.id == shownFullscreenId }
                if (hudChannel != null && activeModal == MultiscreenModal.FULLSCREEN_HUD) {
                    // Multiscreen is ExoPlayer only: the HUD drives this tile's own player (its errors, Retry and mute).
                    val engine = msState.engineFor(hudChannel.id)
                    val favoriteIds by vm.favoriteIds.collectAsStateWithLifecycle()

                    if (engine != null) tv.own.owntv.player.PlayerHud(
                        player = engine,
                        onBack = { activeModal = MultiscreenModal.NONE },
                        onToggleFavorite = { vm.toggleFavorite(hudChannel) },
                        favorite = favoriteIds.contains(hudChannel.id),
                        // No engine switch: Multiscreen tiles never move to mpv.
                    )
                }
            }

            if (stripShown) {
                MultiscreenControlStrip(
                    count = channels.size,
                    maxTiles = maxTiles,
                    canAdd = canAddMore,
                    addRequester = stripRequester,
                    gridRequester = (channels.getOrNull(audioFocusIndex) ?: channels.firstOrNull())
                        ?.id?.let { tileRequesters[it] },
                    onAdd = { actionMenuChannelId = null; activeModal = MultiscreenModal.CHANNEL_PICKER },
                    onFocusChanged = { stripHasFocus = it; if (it) pokeStrip() },
                )
            }
        }

        if (performanceHint && fullscreenChannelId == null) {
            Box(Modifier.fillMaxSize().padding(bottom = 28.dp), contentAlignment = Alignment.BottomCenter) {
                Text(
                    stringResource(R.string.multiscreen_performance_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                    modifier = Modifier
                        .background(Color.Black.copy(alpha = 0.72f), androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                )
            }
        }

        if (activeModal == MultiscreenModal.ACTION_MENU && actionMenuChannelId != null) {
            val idx = channels.indexOfFirst { it.id == actionMenuChannelId }
            if (idx >= 0) {
                val tileId = channels[idx].id
                MultiscreenActionMenu(
                    channelName = channels[idx].name,
                    performanceOn = performanceOn,
                    onTogglePerformance = { vm.setPerformanceMode(!performanceOn); activeModal = MultiscreenModal.NONE },
                    onOriginal = if (tileId in performanceSwapped) {
                        {
                            performance.keepOriginal(tileId)?.let { original ->
                                val i = channels.indexOfFirst { it.id == tileId }
                                val ok = i >= 0 && performanceReplace(i, tileId, original)
                                SafeLog.i("MultiscreenDiag", "PERF_RESTORE from=$tileId to=${original.id} why=CUSTOMER done=$ok")
                            }
                            performanceSwapped = performance.swapped.keys.toSet()
                            activeModal = MultiscreenModal.NONE
                        }
                    } else null,
                    onRemove = { vm.removeChannel(channels[idx].id); activeModal = MultiscreenModal.NONE },
                    onMove = { originalChannels = channels; moveModeIndex = idx; moveTargetIndex = idx; activeModal = MultiscreenModal.NONE },
                    onFullscreen = { enterFullscreen(channels[idx].id); activeModal = MultiscreenModal.NONE },
                    onAdd = if (canAddMore) {
                        { activeModal = MultiscreenModal.CHANNEL_PICKER }
                    } else null,
                    onReplace = { replaceTargetId = channels[idx].id; activeModal = MultiscreenModal.CHANNEL_PICKER },
                    onDismiss = { activeModal = MultiscreenModal.NONE }
                )
            } else {
                activeModal = MultiscreenModal.NONE
            }
        }

        if (activeModal == MultiscreenModal.CHANNEL_PICKER) {
            MultiscreenChannelPicker(
                onPick = { ch ->
                    val replaceId = replaceTargetId
                    if (replaceId != null) {
                        val index = channels.indexOfFirst { it.id == replaceId }
                        val check = if (index >= 0) vm.replaceResult(index, ch) else MultiscreenAddResult.NOT_ALLOWED
                        if (check == MultiscreenAddResult.CONNECTION_LIMIT) toast.show(connectionLimitMessage)
                        if (check == MultiscreenAddResult.ADDED && ch.id != replaceId && channels.none { it.id == ch.id }) {
                            // Free the old tile's decoder before the new tile builds its player, so a
                            // decoder-limited box never needs both at once.
                            msState.release(replaceId)
                            vm.replaceChannel(index, ch)
                            if (fullscreenChannelId == replaceId) fullscreenChannelId = ch.id
                            actionMenuChannelId = ch.id
                            activeModal = MultiscreenModal.NONE
                        }
                    } else when (vm.addChannel(ch)) {
                        MultiscreenAddResult.ADDED -> {
                            activeModal = MultiscreenModal.NONE
                            actionMenuChannelId = ch.id
                        }
                        MultiscreenAddResult.CONNECTION_LIMIT -> toast.show(connectionLimitMessage)
                        MultiscreenAddResult.NOT_ALLOWED -> toast.show(notAllowedMessage)
                        MultiscreenAddResult.FULL -> Unit
                    }
                },
                onDismiss = { activeModal = MultiscreenModal.NONE },
                vm = vm,
                alreadyAddedIds = channels.map { it.id }.toSet(),
                replaceMode = replaceTargetId != null,
            )
        }

        if (moveModeIndex != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(OwnTVTheme.colors.primary.copy(alpha = 0.9f))
                    .padding(8.dp)
                    .align(Alignment.TopCenter),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.content_multiscreen_swap_instructions),
                    color = Color.Black,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun MultiscreenGrid(
    channels: List<ChannelEntity>,
    sources: Map<Long, SourceEntity>,
    msState: MultiscreenState,
    surroundMode: tv.own.owntv.player.SurroundMode,
    hwDecoding: Boolean,
    audibleId: Long?,
    /** The tile shown fullscreen: composed alone at full size; the others leave (their players are parked). */
    fullscreenId: Long?,
    moveModeIndex: Int?,
    moveTargetIndex: Int?,
    isModalOpen: Boolean,
    tileRequesters: SnapshotStateMap<Long, FocusRequester>,
    onTileFocused: (Int) -> Unit,
    onTileClick: (Int) -> Unit,
    onTileLongClick: (Int) -> Unit,
    onTopEdgeUp: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Tiles are composed in the order their channels first appeared, never in display order, and
    // placed by offset: adding, removing, swapping or re-shaping the grid moves a tile's box without
    // disposing its PlayerView/SurfaceView (Mobile Multiview composes by player slot for the same reason).
    val hostOrder = remember { mutableListOf<Long>() }
    val ids = channels.map { it.id }
    hostOrder.retainAll(ids.toSet())
    ids.forEach { if (it !in hostOrder) hostOrder.add(it) }

    val shape = remember(channels.size) { shapeOf(channels.size) }

    BoxWithConstraints(modifier = modifier.then(if (isModalOpen) Modifier.focusProperties { canFocus = false } else Modifier)) {
        val rects = MultiscreenLayout.rects(channels.size, maxWidth.value, maxHeight.value)
        // Phase 10O Stage 6B: each tile's height on screen (for a quality cap that follows the tile's size) and the
        // fullscreen tile (never capped). A change also gives every tile's health check a grace period.
        val density = androidx.compose.ui.platform.LocalDensity.current.density
        val tileHeightsPx = channels.mapIndexedNotNull { i, c -> rects.getOrNull(i)?.let { c.id to (it.height * density).toInt() } }.toMap()
        LaunchedEffect(fullscreenId, tileHeightsPx) { msState.onLayout(fullscreenId, tileHeightsPx) }
        hostOrder.forEach { id ->
            // key(id) must be the loop's direct child: nested in a positional `if`, a tile whose loop
            // slot shifted (an earlier tile removed or replaced) lost its group and was rebuilt.
            key(id) {
                val idx = channels.indexOfFirst { it.id == id }
                val fullscreen = fullscreenId == id
                val r = if (fullscreen) TileRect(0f, 0f, maxWidth.value, maxHeight.value) else rects.getOrNull(idx)
                if (idx >= 0 && r != null && (fullscreenId == null || fullscreen)) {
                    val channel = channels[idx]
                    val requester = remember(channel.id) { tileRequesters.getOrPut(channel.id) { FocusRequester() } }
                    fun neighbourRequester(direction: MultiscreenDirection): FocusRequester =
                        if (fullscreen) FocusRequester.Cancel
                        else MultiscreenLayout.neighbour(shape, idx, direction)
                            ?.let { channels.getOrNull(it)?.id }
                            ?.let { tileRequesters[it] }
                            ?: FocusRequester.Cancel
                    val topRow = !fullscreen && MultiscreenLayout.isTopRow(shape, idx)
                    // BUG-028: no player until the tile's playlist is known (its address, User-Agent and HLS
                    // preference come from it); until then the tile is a black, focusable box.
                    val source = sources[channel.sourceId]
                    MultiscreenTile(
                        channel = channel,
                        player = source?.let { msState.getOrCreatePlayer(channel, it, surroundMode, hwDecoding) },
                        failure = msState.failureOf(channel.id),
                        status = msState.statusOf(channel.id),
                        onRetry = { msState.retry(channel.id) },
                        isAudible = audibleId == channel.id,
                            isMoving = moveModeIndex == idx,
                        isMoveTarget = moveModeIndex != null && moveTargetIndex == idx && moveModeIndex != idx,
                        onFocused = { onTileFocused(idx) },
                        onClick = { onTileClick(idx) },
                        onLongClick = { onTileLongClick(idx) },
                        modifier = Modifier
                            .offset(r.left.dp, r.top.dp)
                            .size(r.width.dp, r.height.dp)
                            .padding(if (fullscreen) 0.dp else TILE_INSET)
                            // Spatial D-pad from the same geometry the grid is drawn with.
                            .focusProperties {
                                left = neighbourRequester(MultiscreenDirection.LEFT)
                                right = neighbourRequester(MultiscreenDirection.RIGHT)
                                down = neighbourRequester(MultiscreenDirection.DOWN)
                                up = neighbourRequester(MultiscreenDirection.UP)
                            }
                            .onPreviewKeyEvent { event ->
                                if (topRow && event.key == Key.DirectionUp && event.type == KeyEventType.KeyDown) {
                                    onTopEdgeUp()
                                    true
                                } else {
                                    false
                                }
                            },
                        focusRequester = requester
                    )
                }
            }
        }
    }
}

@OptIn(UnstableApi::class, ExperimentalFoundationApi::class)
@Composable
private fun MultiscreenTile(
    channel: ChannelEntity,
    player: ExoPlayer?,
    /** BUG-020: set once the tile's automatic recovery ran out; OK on the tile then retries. */
    failure: MultiscreenTileRecovery.Failure?,
    /** Phase 10O Stage 6B-1: buffering (spinner after a second) or reconnecting (chip); null while playing. */
    status: MultiscreenState.TileStatus?,
    onRetry: () -> Unit,
    isAudible: Boolean,
    onFocused: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    isMoving: Boolean = false,
    isMoveTarget: Boolean = false,
    focusRequester: FocusRequester
) {
    DisposableEffect(player) {
        if (player == null) return@DisposableEffect onDispose {}
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    val format = player.videoFormat
                    SafeLog.d("MultiscreenDiag", "TILE_READY channelId=${channel.id} res=${format?.width}x${format?.height} codec=${format?.sampleMimeType}")
                }
            }
        }

        val analyticsListener = object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                SafeLog.d("MultiscreenDiag", "TILE_DECODER channelId=${channel.id} name=${channel.name} decoder=$decoderName")
            }

            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long
            ) {
                if (droppedFrames > 5) {
                    SafeLog.w("MultiscreenDiag", "TILE_DROPPED channelId=${channel.id} name=${channel.name} dropped=$droppedFrames over ${elapsedMs}ms")
                }
            }
        }

        player.addListener(listener)
        player.addAnalyticsListener(analyticsListener)
        onDispose {
            player.removeListener(listener)
            player.removeAnalyticsListener(analyticsListener)
        }
    }

    val colors = OwnTVTheme.colors
    var focused by remember { mutableStateOf(false) }
    val focusBorderWidth = tv.own.owntv.ui.theme.LocalFocusBorderWidth.current
    // Square corners and no focus scaling (Mobile Multiview): focus is the border alone.
    val (borderWidth, borderColor) = when {
        isMoveTarget -> 4.dp to colors.focusBorder
        isMoving -> 4.dp to colors.primary
        focused -> focusBorderWidth to colors.focusBorder
        else -> 1.dp to Color.White.copy(alpha = 0.08f)
    }
    // FIT everywhere: the whole broadcast picture, never cropped or stretched — score bugs, tickers
    // and lower thirds sit at the edges, and a crop to fill cut them off on the Shield. Black bars in
    // the 2- and 3-tile shapes are the accepted cost. FIT keeps the default SurfaceView inside its tile.
    val resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT

    Box(
        modifier = modifier
            .focusRequester(focusRequester)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            }
            // Not combinedClickable: its long-press timer survived the reminder warning taking focus.
            .windowSafeCombinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                onLongClick = onLongClick,
                onClick = onClick,
            )
            .clipToBounds()
            .background(Color.Black)
    ) {
        if (player != null) AndroidView(
            factory = {
                PlayerView(it).apply {
                    useController = false
                    this.resizeMode = resizeMode
                    this.player = player
                }
            },
            update = { view ->
                if (view.resizeMode != resizeMode) view.resizeMode = resizeMode
                if (view.player !== player) {
                    view.player = player
                }
            },
            // A tile leaving the screen (parked behind fullscreen, removed, Multiscreen closed) lets go of
            // its player, so the player holds no surface or callback of a view that no longer exists.
            onRelease = { view -> view.player = null },
            modifier = Modifier.fillMaxSize()
        )

        if (isMoving) {
            Box(modifier = Modifier
                .fillMaxSize()
                .background(colors.primary.copy(alpha = 0.4f))
            )
        }

        // Phase 10O Stage 6B-1: a tile is never a still frame without a word. Buffering shows a spinner once it has
        // lasted a second (a normal start or a short rebuffer stays clean); a recovery in progress says so.
        if (failure == null && status != null) {
            var showBuffering by remember { mutableStateOf(false) }
            LaunchedEffect(status) {
                showBuffering = false
                if (status == MultiscreenState.TileStatus.BUFFERING) {
                    kotlinx.coroutines.delay(BUFFERING_SPINNER_DELAY_MS)
                    showBuffering = true
                }
            }
            if (status == MultiscreenState.TileStatus.RECONNECTING || showBuffering) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        tv.own.owntv.ui.components.OwnTVSpinner(sizeDp = 32)
                        if (status == MultiscreenState.TileStatus.RECONNECTING) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                stringResource(R.string.player_tune_reconnecting),
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier
                                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
        }

        if (failure != null) {
            Box(
                modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.7f)),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    OwnTVIcon(
                        icon = OwnTVIcon.CLOSE,
                        tint = Color.Red,
                        modifier = Modifier.size(32.dp)
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(
                            when (failure) {
                                MultiscreenTileRecovery.Failure.DECODER -> R.string.content_multiscreen_decoder_error
                                MultiscreenTileRecovery.Failure.CAPACITY -> R.string.content_multiscreen_tile_capacity
                                MultiscreenTileRecovery.Failure.CONNECTION_LIMIT -> R.string.content_multiscreen_tile_connection_limit
                                else -> R.string.common_something_went_wrong
                            },
                        ),
                        color = Color.White,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                    Spacer(Modifier.height(12.dp))
                    // OK on the tile retries (the tile keeps the focus); the button stays for touch screens.
                    OwnTVButton(
                        label = stringResource(R.string.content_multiscreen_press_ok_retry),
                        onClick = onRetry,
                        compact = true
                    )
                }
            }
        }

        // Title chip, top-left (Mobile Multiview), capped so a long name never spans the tile. The
        // speaker for the audible tile rides in the chip: a separate top-right badge sat under the
        // control strip's Add button on the top-right tile.
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth(0.7f)
                .padding(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (isAudible) {
                    val audioLabel = stringResource(R.string.content_multiscreen_audio_tile)
                    OwnTVIcon(
                        icon = OwnTVIcon.VOLUME_HIGH,
                        tint = colors.primary,
                        modifier = Modifier
                            .size(16.dp)
                            .semantics { contentDescription = audioLabel }
                    )
                }
                val logo = channel.displayLogoUrl
                if (!logo.isNullOrBlank()) {
                    AsyncImage(
                        model = logo,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp).clip(RoundedCornerShape(3.dp)),
                        contentScale = androidx.compose.ui.layout.ContentScale.Fit
                    )
                }
                Text(
                    text = channel.name,
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Box(modifier = Modifier.matchParentSize().border(borderWidth, borderColor, RectangleShape))
    }
}

/**
 * The Multiscreen's top controls (Mobile Multiview's overlay, D-pad edition): Add channel and the
 * tile count. It floats over the video and never takes a cell. The caller composes it only while it
 * is shown, so a hidden strip holds no focusable control.
 */
@Composable
private fun BoxScope.MultiscreenControlStrip(
    count: Int,
    maxTiles: Int,
    canAdd: Boolean,
    addRequester: FocusRequester,
    gridRequester: FocusRequester?,
    onAdd: () -> Unit,
    onFocusChanged: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(top = 16.dp, end = 16.dp)
            .onFocusChanged { onFocusChanged(it.hasFocus) }
            .focusGroup(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.content_multiscreen_count, count, maxTiles),
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(50))
                .padding(horizontal = 12.dp, vertical = 6.dp)
        )
        if (canAdd) {
            OwnTVButton(
                label = stringResource(R.string.content_multiscreen_add_channel),
                onClick = onAdd,
                icon = OwnTVIcon.ADD,
                compact = true,
                // Tonal pill that lifts to the accent container with the accent focus ring. On the
                // PRIMARY style the focus ring is the same accent as the fill, so focus barely showed.
                style = OwnTVButtonStyle.SECONDARY,
                modifier = Modifier
                    .focusRequester(addRequester)
                    .focusProperties {
                        down = gridRequester ?: FocusRequester.Default
                        up = FocusRequester.Cancel
                        left = FocusRequester.Cancel
                        right = FocusRequester.Cancel
                    }
            )
        }
    }
}

/**
 * What a Multiscreen dialog does with a remote key. Compose turns an unhandled Back into a focus "exit"
 * move before the activity's back dispatcher sees it, so inside these dialogs Back only moved focus onto
 * the backdrop and the dialog stayed open. The dialog handles Back itself: the press is consumed (so no
 * focus move happens) and the release dismisses — on release, so it can never reach the screen behind.
 */
internal object MultiscreenDialogKeys {
    enum class Action { PASS, CONSUME, DISMISS }

    fun backAction(key: Key, type: KeyEventType): Action = when {
        key != Key.Back && key != Key.Escape -> Action.PASS
        type == KeyEventType.KeyUp -> Action.DISMISS
        else -> Action.CONSUME
    }
}

/**
 * The full-screen backdrop behind a Multiscreen dialog (apply after `modalScrim()`): Back and a tap
 * outside dismiss, D-pad focus stays inside the dialog, and the backdrop itself can never take focus —
 * a focused backdrop is invisible and left the remote looking dead.
 */
private fun Modifier.multiscreenDialogBackdrop(onDismiss: () -> Unit): Modifier = this
    .trapAllFocusExit()
    .onKeyEvent { event ->
        when (MultiscreenDialogKeys.backAction(event.key, event.type)) {
            MultiscreenDialogKeys.Action.PASS -> false
            MultiscreenDialogKeys.Action.CONSUME -> true
            MultiscreenDialogKeys.Action.DISMISS -> { onDismiss(); true }
        }
    }
    .focusProperties { canFocus = false }
    .clickable(onClick = onDismiss)

@Composable
private fun MultiscreenActionMenu(
    channelName: String,
    performanceOn: Boolean,
    onTogglePerformance: () -> Unit,
    // P2-E: non-null when the tile plays a lower version Performance Mode chose.
    onOriginal: (() -> Unit)?,
    onRemove: () -> Unit,
    onMove: () -> Unit,
    onFullscreen: () -> Unit,
    // Null when the grid is already at this device's limit.
    onAdd: (() -> Unit)?,
    onReplace: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = OwnTVTheme.colors
    val initialFocus = remember { FocusRequester() }
    
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(80.milliseconds)
        runCatching { initialFocus.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .modalScrim()
            .longPressMenuGuard()
            .multiscreenDialogBackdrop(onDismiss),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .dialogPanel()
                .focusGroup()
                .clickable(enabled = false) {},
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(channelName, style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            Spacer(Modifier.height(8.dp))
            
            OwnTVButton(
                label = stringResource(R.string.content_fullscreen),
                onClick = onFullscreen,
                icon = OwnTVIcon.FULLSCREEN,
                modifier = Modifier.fillMaxWidth().focusRequester(initialFocus)
            )
            OwnTVButton(label = stringResource(R.string.content_multiscreen_replace_channel), onClick = onReplace, icon = OwnTVIcon.LIVE_TV, modifier = Modifier.fillMaxWidth())
            if (onAdd != null) {
                OwnTVButton(label = stringResource(R.string.content_multiscreen_add_channel), onClick = onAdd, icon = OwnTVIcon.ADD, modifier = Modifier.fillMaxWidth())
            }
            OwnTVButton(label = stringResource(R.string.content_move), onClick = onMove, icon = OwnTVIcon.SWAP, modifier = Modifier.fillMaxWidth())
            if (onOriginal != null) {
                OwnTVButton(label = stringResource(R.string.multiscreen_performance_original), onClick = onOriginal, icon = OwnTVIcon.EXPAND, modifier = Modifier.fillMaxWidth())
            }
            OwnTVButton(
                label = stringResource(if (performanceOn) R.string.multiscreen_performance_on else R.string.multiscreen_performance_off),
                onClick = onTogglePerformance, icon = OwnTVIcon.ZOOM, modifier = Modifier.fillMaxWidth(), style = OwnTVButtonStyle.SECONDARY,
            )
            OwnTVButton(label = stringResource(R.string.content_multiscreen_remove), onClick = onRemove, icon = OwnTVIcon.CLOSE, modifier = Modifier.fillMaxWidth(), style = OwnTVButtonStyle.SECONDARY)
            OwnTVButton(label = stringResource(R.string.common_cancel), onClick = onDismiss, icon = OwnTVIcon.BACK, modifier = Modifier.fillMaxWidth(), style = OwnTVButtonStyle.SECONDARY)
        }
    }
}

@Composable
private fun MultiscreenChannelPicker(
    onPick: (ChannelEntity) -> Unit,
    onDismiss: () -> Unit,
    vm: MultiscreenViewModel,
    alreadyAddedIds: Set<Long>,
    // Picking replaces one tile's channel instead of adding a tile.
    replaceMode: Boolean = false,
) {
    val activeProfileId by vm.activeProfileId.collectAsStateWithLifecycle()
    if (activeProfileId == null) return
    val categories by vm.pickerCategories.collectAsStateWithLifecycle()
    val selectedCategory by vm.pickerCategory.collectAsStateWithLifecycle()
    val searchQuery by vm.pickerSearch.collectAsStateWithLifecycle()
    val channels = vm.pickerChannels.collectAsLazyPagingItems()
    
    val searchRequester = remember { FocusRequester() }
    val cancelRequester = remember { FocusRequester() }
    val categoryRequesters = remember { mutableMapOf<LiveKey, FocusRequester>() }
    var panelHasFocus by remember { mutableStateOf(false) }
    var panelWasFocused by remember { mutableStateOf(false) }

    // Opens on the search bar. After that, focus must never be lost inside the picker: if the focused
    // row leaves the composition (the list refreshing or switching to its empty state), nothing is
    // focused and the D-pad goes nowhere on a TV. Put focus back on the selected category instead.
    LaunchedEffect(panelHasFocus) {
        if (panelHasFocus) {
            panelWasFocused = true
            return@LaunchedEffect
        }
        kotlinx.coroutines.delay(100.milliseconds)
        val category = categoryRequesters[selectedCategory]
        val restored = panelWasFocused && category != null && runCatching { category.requestFocus() }.isSuccess
        if (!restored) runCatching { searchRequester.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .modalScrim()
            .multiscreenDialogBackdrop(onDismiss),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .dialogPanel(width = 800.dp, scroll = false)
                .fillMaxHeight(0.85f)
                .onFocusChanged { panelHasFocus = it.hasFocus }
                .focusGroup()
                .clickable(enabled = false) {},
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Cancel sits in the header, not below lists that can run to thousands of rows: Up from the
            // search bar or Left from any category reaches it, so it is never more than two presses away.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                OwnTVButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = onDismiss,
                    icon = OwnTVIcon.BACK,
                    style = OwnTVButtonStyle.SECONDARY,
                    modifier = Modifier
                        .focusRequester(cancelRequester)
                        .focusProperties {
                            down = searchRequester
                            right = searchRequester
                        },
                )
                Text(
                    stringResource(if (replaceMode) R.string.content_multiscreen_replace_channel else R.string.content_multiscreen_picker_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = OwnTVTheme.colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            SearchBar(
                query = searchQuery,
                onQueryChange = vm::setPickerSearch,
                placeholder = stringResource(R.string.common_search_hint),
                surface = GlassSurface.DIALOGS,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(searchRequester)
                    .focusProperties { up = cancelRequester }
            )

            Row(modifier = Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                LazyColumn(
                    modifier = Modifier.width(200.dp).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(categories) { item ->
                        val active = item.key == selectedCategory && searchQuery.isBlank()
                        val requester = remember(item.key) { categoryRequesters.getOrPut(item.key) { FocusRequester() } }
                        FocusableSurface(
                            onClick = { vm.setPickerCategory(item.key); vm.setPickerSearch("") },
                            selected = active,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(40.dp)
                                .focusRequester(requester)
                                .focusProperties { left = cancelRequester },
                            shape = RoundedCornerShape(20.dp),
                            focusedContainerColor = OwnTVTheme.colors.primaryContainer,
                            selectedContainerColor = OwnTVTheme.colors.primary,
                            surface = GlassSurface.DIALOGS
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (item.icon != null) {
                                    OwnTVIcon(item.icon, tint = if (active) OwnTVTheme.colors.onPrimary else OwnTVTheme.colors.onSurface, modifier = Modifier.size(16.dp))
                                }
                                Text(
                                    text = item.title ?: when (item.key) {
                                        LiveKey.All -> stringResource(R.string.content_category_all_channels)
                                        LiveKey.Favorites -> stringResource(R.string.content_category_favorites)
                                        LiveKey.History -> stringResource(R.string.content_category_history)
                                        else -> ""
                                    },
                                    color = if (active) OwnTVTheme.colors.onPrimary else OwnTVTheme.colors.onSurface,
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                Box(Modifier.weight(1f).fillMaxHeight()) {
                    if (channels.itemCount == 0) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (searchQuery.isNotBlank()) stringResource(R.string.content_no_channels_found, searchQuery.trim())
                                       else stringResource(R.string.content_no_channels_here),
                                color = OwnTVTheme.colors.onSurfaceVariant
                            )
                        }
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(
                                count = channels.itemCount,
                                key = channels.itemKey { it.id },
                                contentType = channels.itemContentType { "channel" }
                            ) { index ->
                                val ch = channels[index]
                                if (ch != null) {
                                    PickerChannelRow(
                                        channel = ch,
                                        alreadyAdded = alreadyAddedIds.contains(ch.id),
                                        onClick = { onPick(ch) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerChannelRow(
    channel: ChannelEntity,
    alreadyAdded: Boolean,
    onClick: () -> Unit
) {
    val colors = OwnTVTheme.colors
    FocusableSurface(
        onClick = onClick,
        enabled = !alreadyAdded,
        modifier = Modifier.fillMaxWidth().alpha(if (alreadyAdded) 0.5f else 1f),
        shape = RoundedCornerShape(12.dp),
        surface = GlassSurface.DIALOGS,
        contentAlignment = Alignment.CenterStart,
    ) { focused ->
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(colors.surfaceContainerLowest),
                contentAlignment = Alignment.Center,
            ) {
                if (!channel.displayLogoUrl.isNullOrBlank()) {
                    AsyncImage(model = channel.displayLogoUrl, contentDescription = null, modifier = Modifier.fillMaxSize())
                } else {
                    OwnTVIcon(OwnTVIcon.LIVE_TV, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    channel.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (focused) colors.primary else colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (alreadyAdded) {
                    Text(
                        stringResource(R.string.content_multiscreen_already_added),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary
                    )
                }
            }
        }
    }
}
