package tv.own.owntv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import org.koin.android.ext.android.get
import org.koin.android.ext.android.getKoin
import org.koin.android.ext.android.inject
import org.koin.androidx.compose.koinViewModel
import org.koin.androidx.viewmodel.ext.android.viewModel
import tv.own.owntv.core.launcher.LauncherDeepLink
import tv.own.owntv.features.profiles.ProfileGate
import tv.own.owntv.features.profiles.ProfileGateSessionViewModel
import tv.own.owntv.features.profiles.ProfilesViewModel
import tv.own.owntv.features.setup.Onboarding
import tv.own.owntv.features.shell.OwnTVShell
import tv.own.owntv.features.shell.ShellViewModel
import tv.own.owntv.ui.components.BrandBanner
import tv.own.owntv.ui.theme.BlurredBackdrop
import tv.own.owntv.ui.theme.BackdropLuminanceMap
import tv.own.owntv.ui.theme.GlassConfig
import tv.own.owntv.ui.theme.GlassMotionState
import tv.own.owntv.ui.theme.LocalBlurredBackdrop
import tv.own.owntv.ui.theme.LocalGlass
import tv.own.owntv.ui.theme.LocalGlassMotion
import tv.own.owntv.ui.theme.LocalUiFontScaleFactor
import tv.own.owntv.ui.theme.OwnTVTheme
import tv.own.owntv.ui.theme.UiFontScale
import tv.own.owntv.ui.theme.UiZoom
import tv.own.owntv.ui.theme.stackBlur
import tv.own.owntv.ui.theme.supportsBackdropBlur
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import tv.own.owntv.core.diagnostics.SafeLog

/** Logcat tag for the background-image loader (top-level helper outside MainActivity). */
private const val BG_TAG = "BgImage"

class MainActivity : ComponentActivity() {
    companion object {
        private const val TAG = "OwnTVHome"

        /** After this long the startup database open is logged as slow; the probe still waits for it (see [probeDatabase]). */
        private const val DB_PROBE_SLOW_MS = 5_000L

        /**
         * Hard ceiling on the ST3 splash. A stuck DataStore/profile read must never leave the user
         * staring at a static logo — past this the splash dismisses whatever the state is.
         *
         * Kept short deliberately: the old build drew its (blank) first frame at ~1.1s, so anything
         * beyond ~2s of splash is a perceived-responsiveness regression even though the app is doing
         * strictly less work than before.
         */
        private const val SPLASH_TIMEOUT_MS = 2_000L
    }

    /**
     * ST3: false while the app has no destination to draw yet (active profile id unknown, or the
     * profile query has not returned on a cold start) — exactly the two `when` branches that used to
     * render a blank window. Latched true and never cleared, so a mid-session empty-profile window
     * during backup restore cannot bring the splash back; the foreground gate still refuses to
     * compose the shell until the loaded list and active-id check are valid.
     */
    @Volatile
    private var contentReady = false

    /**
     * ANR-001: the database probe is running (off the main thread). The splash stays up for it instead of the
     * main thread being blocked behind a join (Phase 9C: until the open succeeds or fails, however long it takes).
     */
    @Volatile
    private var probing = false

    /** ANR-001: resolves the shell's singleton graph off the main thread (see [tv.own.owntv.core.startup.StartupWarmup]). */
    private val warmup by lazy { tv.own.owntv.core.startup.StartupWarmup(tv.own.owntv.core.startup.StartupWarmup.shellGraph(getKoin())) }

    /** ANR-001: the startup destination (shell or a recovery screen) is chosen; see [onStartAfterStartup]. */
    private var startupDecided = false
    private var startPending = false

    // ANR-001: the playback engines are reached only if they already exist. A lifecycle hook never creates one: an
    // engine that was never created has nothing to stop or restore, and creating mpv/ExoPlayer here cost the cold start
    // seconds of main-thread work before the first frame.
    private val engines = tv.own.owntv.player.PlaybackEngineInstances
    private val keepAwake: tv.own.owntv.player.PlaybackKeepAwake by inject()
    // Activity-scoped: the same instance Compose retrieves via koinViewModel() inside setContent.
    private val shellViewModel: ShellViewModel by viewModel()
    // The sole locale authority (SharedPreferences-backed; see docs/internationalization.md 0b).
    private val localeStore: tv.own.owntv.core.i18n.LocaleStore by inject()
    private var pendingDeepLink by mutableStateOf<LauncherDeepLink?>(null)

    /**
     * Wrap the Activity base with the selected locale so its own `Resources` resolve correctly —
     * Application wrapping alone leaves the Activity wrong, because
     * `ActivityThread.createBaseContextForActivity` never derives from the Application object
     * (see docs/internationalization.md 0b, "Both Application and Activity must wrap").
     */
    override fun attachBaseContext(newBase: android.content.Context) {
        val tag = tv.own.owntv.core.i18n.LocaleStore.from(newBase).readBlocking()
        super.attachBaseContext(tv.own.owntv.core.i18n.AppLocale.wrap(newBase, tag))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingDeepLink = LauncherDeepLink.parse(intent.data)
        SafeLog.d(TAG, "onNewIntent deepLinkHost=${intent.data?.host} deepLinkType=${pendingDeepLink?.javaClass?.simpleName ?: "none"}")
    }

    override fun onStop() {
        super.onStop()
        startPending = false
        // Backgrounded (Home / another app), exited, or logged out: stop playback and free the demuxer
        // cache + decoder buffers — holding them while invisible got the process LMK-killed on real TVs.
        if (!isChangingConfigurations) {
            engines.player?.onAppBackgrounded()
            // Live runs on ExoPlayer — remember the channel and free the stream (its audio must stop too).
            engines.live?.onAppBackgrounded()
            engines.hero?.stop()
        }
        keepAwake.background()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onStart() {
        super.onStart()
        // ANR-001: onStart can now arrive while the startup probe is still running. Nothing here may touch the
        // shell (or the database through it) before the recovery decision; it runs as soon as that is made.
        if (!startupDecided) {
            startPending = true
            return
        }
        onStartAfterStartup()
    }

    private fun onStartAfterStartup() {
        // Paired with onStop: bring back what was freed while backgrounded (notably the TV screensaver, which
        // kicks in during a long pause) — a VOD restored paused at its position, and a live channel re-tuned
        // to the live edge — so Play resumes instead of sitting on a dead/empty stream. No-op on fresh launch.
        keepAwake.foreground()
        engines.player?.onAppForegrounded()
        engines.live?.onAppForegrounded()
        // Staleness-based auto refresh on resume (interval modes only — STARTUP is cold-start only). The
        // ViewModel throttles this internally so a quick toggle doesn't re-run the check.
        // ANR-001: on a cold start this waits for the warm-up, so reaching the ViewModel does not build its whole
        // graph on the main thread before the first frame. Later starts find it ready and run it straight away.
        lifecycleScope.launch {
            warmup.ready.first { it }
            shellViewModel.checkAutoRefresh(includeStartup = false)
        }
    }

    /**
     * Probe the database before anything touches it. Room opens lazily, so a failed migration would
     * otherwise surface as a random crash inside whichever coroutine queried first — and with the
     * destructive fallback gone (D1) that crash would repeat on every launch. Opening it here, on a
     * worker thread with a bounded wait, turns that into a deterministic recovery screen.
     *
     * On a healthy install this is a version check on an already-migrated file: milliseconds, and it
     * is work the first query would have done anyway.
     *
     * ANR-001: it used to `join` the worker from onCreate, freezing the main thread for up to 5 s on a slow
     * open. It now suspends (see [tv.own.owntv.core.database.recovery.StartupDatabaseProbe]) while the
     * splash stays up and the main thread keeps handling input.
     *
     * Phase 9C: a slow open is waited for, no longer treated as healthy after 5 s. Every screen behind the
     * splash would wait for the same open anyway, and an open that failed after the app had started reached
     * no recovery screen (a crash on each launch instead).
     */
    private suspend fun probeDatabase(): Throwable? {
        val outcome = tv.own.owntv.core.database.recovery.StartupDatabaseProbe.run(DB_PROBE_SLOW_MS, open = {
            get<tv.own.owntv.core.database.OwnTVDatabase>().openHelper.readableDatabase
        }, onSlow = {
            Perf.stamp("db-probe-slow")
            Log.w(TAG, "database open still running; waiting for it")
        })
        val error = tv.own.owntv.core.database.recovery.StartupDatabaseProbe.errorOf(outcome)
        error?.let { SafeLog.e(TAG, "database probe failed: ${tv.own.owntv.core.database.recovery.DatabaseFailure.classify(it)}") }
        return error
    }

    /** Start the app again in a new process (the database singleton and the open gate are per process). */
    private fun restartApp() {
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            startActivity(launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
        }
        finishAffinity()
        Runtime.getRuntime().exit(0)
    }

    /** BUG-027: the system's notification-permission dialog; the answer is only logged (a refusal changes nothing else). */
    private val notificationPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        SafeLog.d(TAG, "notification permission granted=$granted")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // PERF-STARTUP-WORKER: a WorkManager job starting now waits for this screen's warm-up ([StartupGate]).
        tv.own.owntv.core.startup.StartupGate.uiStarting()
        // ST3 — must be installed BEFORE super.onCreate() per the library's contract. It also applies
        // postSplashScreenTheme (Theme.OwnTV), so the activity ends up in the same theme as before.
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        val splashDeadline = SystemClock.uptimeMillis() + SPLASH_TIMEOUT_MS
        splash.setKeepOnScreenCondition { !contentReady && (probing || SystemClock.uptimeMillis() < splashDeadline) }
        pendingDeepLink = LauncherDeepLink.parse(intent.data)
        SafeLog.d(TAG, "onCreate deepLinkHost=${intent.data?.host} deepLinkType=${pendingDeepLink?.javaClass?.simpleName ?: "none"}")
        // BUG-027: the notification permission is asked for when a reminder is set (Android 13+, not yet granted).
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                tv.own.owntv.core.notification.NotificationPermissionRequests.requests.collect {
                    val granted = android.os.Build.VERSION.SDK_INT < tv.own.owntv.core.notification.NotificationPermissionRequests.RUNTIME_PERMISSION_SDK ||
                        androidx.core.content.ContextCompat.checkSelfPermission(this@MainActivity, "android.permission.POST_NOTIFICATIONS") ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (tv.own.owntv.core.notification.NotificationPermissionRequests.shouldAsk(android.os.Build.VERSION.SDK_INT, granted)) {
                        runCatching { notificationPermission.launch("android.permission.POST_NOTIFICATIONS") }
                    }
                }
            }
        }
        // DATA-001: the recovery state comes first. A damaged database (reported by SQLite now or in an earlier
        // session) or an interrupted repair is never opened — the probe would otherwise let Room create an empty
        // one in its place — and leads to the repair screen instead of a silently empty app.
        val recoveryState = tv.own.owntv.core.database.recovery.DatabaseRecoveryState.forDatabase(getDatabasePath(tv.own.owntv.core.database.OwnTVDatabase.NAME))
        val snapshot = recoveryState.read()
        if (!tv.own.owntv.core.database.recovery.StartupDatabaseProbe.needed(snapshot)) {
            showStartupDestination(recoveryState, snapshot, probeError = null)
            return
        }
        // ANR-001: probe off the main thread; the splash is held until the destination is chosen.
        probing = true
        lifecycleScope.launch {
            val probeError = try { probeDatabase() } finally { probing = false }
            showStartupDestination(recoveryState, snapshot, probeError)
        }
    }

    /** The first screen: a recovery screen when the database needs one, otherwise the app (ANR-001: after the probe). */
    private fun showStartupDestination(
        recoveryState: tv.own.owntv.core.database.recovery.DatabaseRecoveryState,
        snapshot: tv.own.owntv.core.database.recovery.DatabaseRecoveryState.Snapshot,
        probeError: Throwable?,
    ) {
        startupDecided = true
        val startup = tv.own.owntv.core.database.recovery.RecoveryStartup.decide(snapshot, probeError)
        if (startup !is tv.own.owntv.core.database.recovery.RecoveryStartup.Screen.None) {
            contentReady = true // the recovery screen IS the destination — don't hold the splash over it
            val recovery = tv.own.owntv.core.database.recovery.AndroidRecoveryEngine.forApp(applicationContext)
            // Explicit, twice-confirmed user choice. It used to delete the database; it now moves it aside (kept as
            // a copy) and Room starts an empty one in the next process. Never automatic (that was D1's bug).
            val startFresh: () -> Unit = { runCatching { recovery.startFreshKeepingCopy() }; restartApp() }
            when (startup) {
                is tv.own.owntv.core.database.recovery.RecoveryStartup.Screen.Damaged -> {
                    if (probeError != null) recoveryState.markCorruption("open")
                    tv.own.owntv.core.database.recovery.DatabaseRecoveryGate.close()
                    setContent {
                        tv.own.owntv.features.recovery.DatabaseRepairScreen(
                            attemptsLeft = startup.attemptsLeft,
                            initialResult = null,
                            lost = null,
                            onRepair = { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { recovery.repair() } },
                            onContinue = { recovery.acknowledge(); restartApp() },
                            onStartFresh = startFresh,
                        )
                    }
                }
                is tv.own.owntv.core.database.recovery.RecoveryStartup.Screen.Result -> setContent {
                    // A repair finished in a process that ended before its outcome was acknowledged: show it once.
                    val kind = startup.outcome?.let { runCatching { tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome.Kind.valueOf(it) }.getOrNull() }
                        ?: tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome.Kind.RECOVERED_PARTIAL
                    tv.own.owntv.features.recovery.DatabaseRepairScreen(
                        attemptsLeft = 0,
                        initialResult = tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome(kind),
                        lost = startup.lost,
                        onRepair = { tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome(kind) },
                        onContinue = { recovery.acknowledge(); recreate() },
                        onStartFresh = startFresh,
                    )
                }
                is tv.own.owntv.core.database.recovery.RecoveryStartup.Screen.OpenFailure -> setContent {
                    val message = when (startup.kind) {
                        tv.own.owntv.core.database.recovery.DatabaseFailure.Kind.STORAGE_FULL -> androidx.compose.ui.res.stringResource(R.string.recovery_storage_full)
                        tv.own.owntv.core.database.recovery.DatabaseFailure.Kind.TEMPORARY -> androidx.compose.ui.res.stringResource(R.string.recovery_busy)
                        else -> startup.message
                    }
                    tv.own.owntv.features.recovery.DatabaseRecoveryScreen(
                        message = message,
                        onRetry = { restartApp() },
                        onResetData = startFresh,
                    )
                }
                tv.own.owntv.core.database.recovery.RecoveryStartup.Screen.None -> Unit
            }
            warmup.markReady() // ANR-001: no warm-up behind a recovery screen; the resume check behaves as before
            runPendingStart()
            return
        }
        Perf.stamp("db-probed") // main thread was blocked here: everything above is pre-composition
        // ANR-001: build the shell's singleton graph off the main thread while the startup window is drawn and focused.
        Perf.stamp("warmup-start")
        lifecycleScope.launch {
            val r = warmup.run(onSlow = {
                Perf.stamp("warmup-slow")
                Log.w(TAG, "startup warm-up still running; the startup window waits for it")
            })
            Perf.stamp("warmup-done resolved=${r.resolved} failed=${r.failed.size} timedOut=${r.timedOut} took=${r.elapsedMs}ms")
            if (r.failed.isNotEmpty()) SafeLog.w(TAG, "startup warm-up could not resolve ${r.failed}; the first screen builds them")
        }
        stampFirstFrame()
        trackHeldConfirmKey()
        stampFirstKey()
        setContent {
            // First composition pass — splits "process start → Compose is running" from
            // "Compose is running → the destination's data arrived".
            // Deliberately a Unit-returning remember: the point is the side effect happening DURING
            // the first composition pass. LaunchedEffect/SideEffect would run after it and measure
            // something else.
            @Suppress("RememberReturnType")
            remember { Perf.stamp("first-composition"); Unit }

            // Playback reliability: the screen stays on while ANY surface plays — the full-screen and mini player
            // (mpv or ExoPlayer), the Live TV preview pane, Sports, Multiscreen, Rooms — through buffering, reconnects
            // and engine handoffs, and is released on a deliberate pause or stop, a terminal error, a session with no
            // progress for 10 minutes, or the app leaving the screen. PlaybackKeepAwake decides; this is the only
            // writer of the window flag (it used to follow only the mpv player's "playing", so the preview pane held
            // nothing and an ExoPlayer rebuffer released it).
            val keepOn by keepAwake.keepOn.collectAsStateWithLifecycle()
            LaunchedEffect(keepOn) {
                if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }

            // ANR-001: until the warm-up has built the shell's graph off the main thread, the first screen is the
            // startup window: the splash look, focused, reading no profile, catalog or player state. Nothing behind the
            // profile gate can appear before the gate decides; the system splash timeout is unchanged.
            val warmed by warmup.ready.collectAsStateWithLifecycle()
            if (!warmed) {
                StartupWindow()
            } else {
                val viewModel: ShellViewModel = koinViewModel()
                val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
                val accent by viewModel.accent.collectAsStateWithLifecycle()
                val customAccent by viewModel.customAccent.collectAsStateWithLifecycle()
                val focusHighlight by viewModel.focusHighlight.collectAsStateWithLifecycle()
                val focusHighlightWidth by viewModel.focusHighlightWidth.collectAsStateWithLifecycle()
                val uiZoomPercent by viewModel.uiZoomPercent.collectAsStateWithLifecycle()
                val fontCustomization by viewModel.fontCustomization.collectAsStateWithLifecycle()
                val animationLevel by viewModel.animationLevel.collectAsStateWithLifecycle()
                val bgImagePath by viewModel.bgImagePath.collectAsStateWithLifecycle()
                val glassConfig by viewModel.glassConfig.collectAsStateWithLifecycle()
                val activeProfileId by viewModel.activeProfileId.collectAsStateWithLifecycle()

                val profilesVm: ProfilesViewModel = koinViewModel()
                val profileState by profilesVm.profileState.collectAsStateWithLifecycle()
                val profiles = (profileState as? tv.own.owntv.features.profiles.ProfileLoadState.Loaded)?.profiles.orEmpty()
                val profilesLoaded = profileState is tv.own.owntv.features.profiles.ProfileLoadState.Loaded
                // Activity-scoped gate/session state: configuration-only retention through the Activity's
                // ViewModelStore. Survives recreation (font scale, dark mode, a script-family language
                // switch) but is cleared on process death — an authentication result must never be restored
                // after a kill-and-restore, so there is deliberately no SavedStateHandle / rememberSaveable
                // (see docs/internationalization.md, "The profile gate: configuration-only retention").
                val gateSession: ProfileGateSessionViewModel = koinViewModel()
                val authenticatedProfileId = gateSession.authenticatedProfileId
                val addingProfile = gateSession.addingProfile
                val switchProfileRequested = gateSession.switchProfileRequested
                // The active id and the Room list are separate asynchronous streams. Neither one is a
                // launch decision by itself: an id >= 0 can point at a locked profile that Room has not
                // emitted yet, and a loaded empty list can be a restore/recovery window. The shell stays
                // out of the composition until the list is Loaded and the gate decision is complete.
                val loadedProfileId = activeProfileId
                val activeProfileKnown = loadedProfileId != null &&
                    (loadedProfileId < 0L || profiles.any { it.id == loadedProfileId })
                // Authentication is profile-bound. Invalidate the old session before a changed active id
                // can become a shell destination (profile deletion, backup restore, or another writer).
                LaunchedEffect(loadedProfileId) {
                    gateSession.invalidateIfNotProfile(loadedProfileId)
                }
                LaunchedEffect(loadedProfileId != null) {
                    if (loadedProfileId != null) Perf.stamp("profile-id-loaded")
                }
                val shouldShowProfileGate = profilesLoaded && tv.own.owntv.features.profiles.profileGateRequired(profiles)
                // Keep the pure launch policy in the actual composition path as well as in its unit
                // tests. The policy checks the Room list, active-id membership, and authentication as
                // one decision; a future branch must not accidentally make the shell depend on only
                // one of the asynchronous inputs again.
                val gateRequired = shouldShowProfileGate || switchProfileRequested
                val authenticatedForActiveProfile = loadedProfileId != null &&
                    authenticatedProfileId == loadedProfileId
                val shellReady = tv.own.owntv.features.profiles.shellMayCompose(
                    profileState = profileState,
                    activeProfileId = loadedProfileId,
                    authenticatedProfileId = authenticatedProfileId,
                    gateRequired = gateRequired,
                )
                // Back from a user-requested switch returns to the shell (the cold-start gate exits the app).
                BackHandler(enabled = switchProfileRequested && !addingProfile) {
                    gateSession.cancelSwitchProfileRequest(loadedProfileId)
                }
                LaunchedEffect(profilesLoaded) {
                    if (profilesLoaded) Perf.stamp("profiles-loaded")
                }
                val destinationReady = loadedProfileId != null && profilesLoaded
                LaunchedEffect(destinationReady) {
                    if (destinationReady && !contentReady) {
                        contentReady = true
                        Perf.stamp("destination-ready") // splash hand-off — the number ST1/ST2 move
                    }
                }

                // "Refresh on startup" — re-sync sources once the active profile is known.
                LaunchedEffect(activeProfileId) {
                    if ((activeProfileId ?: -1L) >= 0L) viewModel.checkAutoRefresh(includeStartup = true)
                }

                OwnTVTheme(
                    themeMode = themeMode,
                    accent = accent,
                    systemInDarkTheme = isSystemInDarkTheme(),
                    customAccent = customAccent,
                    focusHighlight = focusHighlight,
                    focusBorderWidthDp = focusHighlightWidth,
                    animationLevel = animationLevel,
                    mainFontFamily = fontCustomization.mainFamily,
                    popupFontFamily = fontCustomization.popupFamily,
                ) {
                    val base = LocalDensity.current
                    // Glass is "always on" (Option B): panels go translucent whenever at least one surface is
                    // scoped, independent of a background image. With a photo the glass frosts it; without one,
                    // panels are translucent over the solid app background (a subtler layered look). The bg
                    // image is a separate, optional layer rendered below the shell only when a path is set.
                    val glassActive = glassConfig.enabled
                    val effectiveGlass = glassConfig.copy(
                        scope = if (glassActive) glassConfig.scope else emptySet(),
                        hasBackdrop = bgImagePath.isNotBlank(),
                    )
                    // Root viewport size in px — the area the background image fills and that the blurred
                    // backdrop stands in for. Captured here (top of the tree) so glass panels can map their
                    // own on-screen rect into the blurred bitmap's coordinate space.
                    var rootSizePx by remember { mutableStateOf(Size.Zero) }
                    val glassMotionScope = rememberCoroutineScope()
                    val glassMotion = remember(glassMotionScope) { GlassMotionState(glassMotionScope) }
                    LaunchedEffect(glassActive, effectiveGlass.depthEffects, animationLevel) {
                        glassMotion.setEnabled(
                            glassActive && effectiveGlass.depthEffects &&
                                animationLevel == tv.own.owntv.ui.theme.AnimationLevel.FULL,
                        )
                    }
                    // Phase 4 — real backdrop blur. Load+blur the background once (cached) when glass is on,
                    // a background image is set, blur strength > 0, and the device supports it (API 31+).
                    // Otherwise this stays null and panels fall back to Tier-1 translucency.
                    val needsBackdropAssets = glassActive && bgImagePath.isNotBlank()
                    val supportsFrostPyramid = supportsBackdropBlur()
                    val blurred by produceState<BlurredBackdrop?>(
                        initialValue = null,
                        bgImagePath,
                        needsBackdropAssets,
                        supportsFrostPyramid,
                        rootSizePx,
                    ) {
                        if (!needsBackdropAssets || rootSizePx.width <= 0f || rootSizePx.height <= 0f) {
                            value = null
                            return@produceState
                        }
                        // Decode + blur on a background dispatcher; never block the main thread.
                        val path = bgImagePath
                        value = produceBlurredBackdrop(path, rootSizePx, supportsFrostPyramid)
                    }
                    CompositionLocalProvider(
                        LocalDensity provides Density(
                            base.density * UiZoom.factor(uiZoomPercent),
                            base.fontScale * UiFontScale.factor(fontCustomization.sizePercent),
                        ),
                        LocalUiFontScaleFactor provides UiFontScale.factor(fontCustomization.sizePercent),
                        LocalGlass provides effectiveGlass,
                        LocalGlassMotion provides glassMotion,
                        LocalBlurredBackdrop provides blurred,
                    ) {
                        // Wrap the shell in the locale locals (LocalResources/LocalContext/
                        // LocalConfiguration/LocalLayoutDirection) for the currently selected locale, and
                        // trigger the single documented Activity.recreate() across a script-family switch.
                        // Same-script switches apply instantly here. See docs/internationalization.md 0b.
                        tv.own.owntv.core.i18n.LocalizedContent(localeStore) {
                        Box(
                            modifier = Modifier.fillMaxSize()
                                // Solid base color first (fallback if no image / image fails to load).
                                .background(OwnTVTheme.colors.background)
                                .onGloballyPositioned {
                                    rootSizePx = Size(it.size.width.toFloat(), it.size.height.toFloat())
                                    glassMotion.setRootSize(rootSizePx, base.density * UiZoom.factor(uiZoomPercent))
                                },
                        ) {
                            // Background image sits behind everything when a path is set; otherwise the solid
                            // base color shows through and glass renders over that instead.
                            if (bgImagePath.isNotBlank()) BackgroundLayer(bgImagePath)

                            BrandBanner(onNavigate = { url ->
                                pendingDeepLink = tv.own.owntv.core.launcher.LauncherDeepLink.parse(android.net.Uri.parse(url))
                            })

                            Box(modifier = Modifier.fillMaxSize()) {
                            val profile = activeProfileId
                            when {
                                profile == null || !profilesLoaded -> Unit // active id / Room list loading
                                // Adding a profile from the gate → onboard the new profile.
                                addingProfile -> Onboarding(
                                    firstRun = false,
                                    onDone = { profileId -> gateSession.completeAddingProfile(profileId) },
                                    onCancel = { gateSession.cancelAddingProfile() },
                                    modifier = Modifier.fillMaxSize(),
                                )
                                // First run (no profile yet) → full onboarding.
                                profile < 0L -> Onboarding(
                                    firstRun = true,
                                    onDone = { profileId -> gateSession.authenticateProfile(profileId) },
                                    onCancel = {},
                                    modifier = Modifier.fillMaxSize(),
                                )
                                // A loaded list that does not contain the persisted active id is also
                                // recovery/onboarding, never permission to enter OwnTVShell. This covers
                                // both an empty restore window and a stale id left by an interrupted restore.
                                !activeProfileKnown -> Onboarding(
                                    firstRun = false,
                                    onDone = { profileId -> gateSession.authenticateProfile(profileId) },
                                    onCancel = {},
                                    modifier = Modifier.fillMaxSize(),
                                )
                                // Run 2+ (or a single locked profile): "Who's watching?" — choose a profile or add one.
                                // Also opens when the sidebar avatar is single-clicked (switchProfileRequested),
                                // which is the only way to switch when there's a single unpinned profile.
                                gateRequired && !authenticatedForActiveProfile -> ProfileGate(
                                    onEnter = { profileId -> gateSession.authenticateProfile(profileId) },
                                    onAddProfile = { gateSession.startAddingProfile() },
                                    modifier = Modifier.fillMaxSize(),
                                )
                                // ANR-001: the shell-only state is collected inside ShellHost, so its early emissions recompose
                                // the shell and not this root (theme, profile gate and destination logic stay here).
                                shellReady -> ShellHost(viewModel, gateSession, themeMode, uiZoomPercent, fontCustomization, activeProfileId)
                                // No unexpected combination of asynchronous state may fall through to
                                // the shell. The known loading/onboarding/gate cases are above; a blank
                                // frame is safer than rendering protected content if a new state is added.
                                else -> Unit
                            }
                            } // end foreground Box (above the background layer)
                        }
                        } // end LocalizedContent
                    }
                }
            }
        }
        runPendingStart()
    }

    /**
     * ANR-001: the shell and the state only it uses. Collected here rather than at the root, so an early emission of
     * the avatar, playlists, weather or sections recomposes the shell instead of the whole window.
     */
    @androidx.compose.runtime.Composable
    private fun ShellHost(
        viewModel: ShellViewModel,
        gateSession: ProfileGateSessionViewModel,
        themeMode: tv.own.owntv.ui.theme.ThemeMode,
        uiZoomPercent: Int,
        fontCustomization: tv.own.owntv.ui.theme.FontCustomization,
        activeProfileId: Long?,
    ) {
        val avatarId by viewModel.avatarId.collectAsStateWithLifecycle()
        val profileName by viewModel.profileName.collectAsStateWithLifecycle()
        val sourceSummary by viewModel.sourceSummary.collectAsStateWithLifecycle()
        val playlists by viewModel.playlists.collectAsStateWithLifecycle()
        val activePlaylistId by viewModel.activePlaylistId.collectAsStateWithLifecycle()
        val weather by viewModel.weather.collectAsStateWithLifecycle()
        val weatherFahrenheit by viewModel.weatherFahrenheit.collectAsStateWithLifecycle()
        val selectedSection by viewModel.selectedSection.collectAsStateWithLifecycle()
        val visibleSections by viewModel.visibleSections.collectAsStateWithLifecycle()
        val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
        OwnTVShell(
            selectedSection = selectedSection,
            visibleSections = visibleSections,
            onSelectSection = viewModel::selectSection,
            themeMode = themeMode,
            uiZoomPercent = uiZoomPercent,
            onSetZoom = viewModel::setUiZoom,
            fontCustomization = fontCustomization,
            onSetFontCustomization = viewModel::setFontCustomization,
            avatarId = avatarId,
            onSetAvatar = viewModel::setAvatar,
            profileName = profileName,
            sourceSummary = sourceSummary,
            playlists = playlists,
            activePlaylistId = activePlaylistId,
            onSelectPlaylist = viewModel::setActivePlaylist,
            weatherInfo = weather,
            weatherFahrenheit = weatherFahrenheit,
            activeProfileId = activeProfileId,
            pendingDeepLink = pendingDeepLink,
            onDeepLinkConsumed = { pendingDeepLink = null },
            isOffline = !isOnline,
            onExitApp = { finish() },
            onSwitchProfile = {
                // Stop playback and return to the "Who's watching?" gate — no app restart. Only engines that exist
                // have anything to stop.
                engines.player?.let { it.onAppBackgrounded(); it.discardBackgroundRestore() }
                engines.live?.let { it.stop(); it.discardBackgroundRestore() }
                engines.hero?.stop()
                // Force the gate open even with a single unpinned profile (cold-start gate would
                // skip it). requestSwitchProfile() clears the active profile
                // authentication and raises the request.
                gateSession.requestSwitchProfile()
            },
            modifier = Modifier.fillMaxSize(),
        )
    }

    // ---- ANR-001 startup measurement: first frame, focused window and first key, separately ----

    private var windowFocusStamped = false
    private var firstKeyStamped = false

    /** The first frame about to be drawn after setContent (a pre-draw of the decor view). */
    private fun stampFirstFrame() {
        androidx.core.view.OneShotPreDrawListener.add(window.decorView) { Perf.stamp("first-frame") }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !windowFocusStamped) {
            windowFocusStamped = true
            Perf.stamp("window-focused")
        }
    }

    /**
     * The first key the window dispatches, with how long it waited since the remote sent it. The window's callback (the
     * Activity) is wrapped only until that key and then put back; every call is passed through unchanged. (Overriding
     * the Activity's dispatchKeyEvent is a restricted AndroidX API.)
     */
    /**
     * Records whether the remote's OK is held, for Ask AI's hold-OK shortcut. Every key passes the window's callback,
     * while a quick press's release can reach no Compose node at all when the player's controls are moving focus.
     * A wrapper of the window callback, like [stampFirstKey]'s (installed first, so that one hands back to this),
     * because overriding the Activity's dispatchKeyEvent is restricted AndroidX API.
     */
    private fun trackHeldConfirmKey() {
        val original = window.callback ?: return
        window.callback = object : android.view.Window.Callback by original {
            override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
                tv.own.owntv.features.versions.HeldConfirmKeyGuard.track(
                    isConfirmKey = event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
                        event.keyCode == android.view.KeyEvent.KEYCODE_ENTER ||
                        event.keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER,
                    isPress = event.action == android.view.KeyEvent.ACTION_DOWN,
                    isRelease = event.action == android.view.KeyEvent.ACTION_UP,
                )
                // P2-D: the customer's remote shortcuts (none by default; only buttons GoatTV never handles).
                if (tv.own.owntv.core.remote.RemoteShortcutDispatcher.dispatch(event)) return true
                return original.dispatchKeyEvent(event)
            }
            override fun onProvideKeyboardShortcuts(data: MutableList<android.view.KeyboardShortcutGroup>?, menu: android.view.Menu?, deviceId: Int) =
                original.onProvideKeyboardShortcuts(data, menu, deviceId)
            @androidx.annotation.RequiresApi(26) // the system calls it only from API 26
            override fun onPointerCaptureChanged(hasCapture: Boolean) = original.onPointerCaptureChanged(hasCapture)
        }
    }

    private fun stampFirstKey() {
        val original = window.callback ?: return
        window.callback = object : android.view.Window.Callback by original {
            override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
                if (!firstKeyStamped && event.action == android.view.KeyEvent.ACTION_DOWN) {
                    firstKeyStamped = true
                    if (window.callback === this) window.callback = original
                    Perf.stamp("first-key-handled waited=${SystemClock.uptimeMillis() - event.eventTime}ms")
                }
                return original.dispatchKeyEvent(event)
            }
            override fun onProvideKeyboardShortcuts(data: MutableList<android.view.KeyboardShortcutGroup>?, menu: android.view.Menu?, deviceId: Int) =
                original.onProvideKeyboardShortcuts(data, menu, deviceId)
            @androidx.annotation.RequiresApi(26) // the system calls it only from API 26
            override fun onPointerCaptureChanged(hasCapture: Boolean) = original.onPointerCaptureChanged(hasCapture)
        }
    }

    /** ANR-001: an onStart that arrived while the probe ran is carried out now, if the Activity is still started. */
    private fun runPendingStart() {
        if (startPending && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            startPending = false
            onStartAfterStartup()
        }
        startPending = false
    }
}

/**
 * The full-bleed background layer, drawn behind the entire shell. Renders the user's chosen image
 * (an app-private file path set by the Background image picker) via Coil [AsyncImage], plus a soft
 * dark legibility scrim so foreground text stays readable over bright photos. Callers must check
 * [path] is non-blank before composing this — it draws unconditionally otherwise.
 */
@androidx.compose.runtime.Composable
private fun BackgroundLayer(path: String) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val file = java.io.File(path)
    // Build an explicit ImageRequest with a Uri from the File path. Passing a bare File relies on
    // whatever fetcher happens to be registered; an explicit file:// Uri guarantees the built-in
    // FileFetcher decodes it, and lets us cap the decoded size (a 7.8MB JPEG upscaled to 4K would
    // blow the deliberately tiny memory cache) and log failures for diagnosis.
    val request = remember(path) {
        coil3.request.ImageRequest.Builder(context)
            .data(android.net.Uri.fromFile(file))
            .build()
    }
    Box(modifier = Modifier.fillMaxSize()) {
        AsyncImage(
            model = request,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            alignment = Alignment.Center,
            // Surface decode errors so a silent load failure is obvious in logcat (BgImage tag).
            onError = { SafeLog.w(BG_TAG, "background image load failed: ${it.result.throwable.message}") },
            onSuccess = { SafeLog.d(BG_TAG, "background image loaded: ${file.absolutePath} (${file.length()} bytes)") },
            modifier = Modifier.fillMaxSize(),
        )
        // Legibility scrim: a soft dark wash over the photo.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.16f)),
        )
    }
}

/**
 * Phase 4 — build the single shared blurred backdrop for the Glass effect frost. Decodes the
 * background file into a downscaled [Bitmap] (≈480px wide — enough detail to frost, tiny in memory),
 * blurs it with [stackBlur], and wraps it in a [BlurredBackdrop] that also carries the root viewport
 * size in px so glass panels can map their on-screen rect into the bitmap's coordinate space.
 *
 * Runs on a background dispatcher (called from `produceState`); returns null on any decode failure so
 * callers fall back to Tier-1 translucency. The aspect ratio is locked to the screen's so the slice
 * drawn under each panel lines up with the sharp photo behind it (Coil renders that with Crop/Center).
 */
private suspend fun produceBlurredBackdrop(
    path: String,
    rootSizePx: Size,
    buildFrostPyramid: Boolean,
): BlurredBackdrop? =
    withContext(Dispatchers.Default) {
        runCatching {
            val rootW = rootSizePx.width.takeIf { it > 0f } ?: return@runCatching null
            val rootH = rootSizePx.height.takeIf { it > 0f } ?: return@runCatching null
            val aspect = rootW / rootH
            // Blur at a DOWNSCALED size, not full root res. A blurred image upscaled bilinearly is
            // visually identical to a full-res blur, so the small bitmap is strictly better: ~0.7MB vs
            // ~8MB ARGB, ~9× fewer pixels through the CPU blur, and the same radius yields a much
            // deeper frost. (Full-res was a workaround for RGB blocks later proven to be a StackBlur
            // sign-wrap bug, since fixed — the upscale was never the culprit.)
            // Frost is intentionally low-frequency. A 384–448 px base plus geometric smaller mips is
            // visually equivalent once upscaled while staying below the former 512–768 px allocation.
            val memoryCap = if (Runtime.getRuntime().maxMemory() >= 256L * 1024L * 1024L) 448 else 384
            val targetW = (rootW / 4f).toInt().coerceIn(384, memoryCap)
            val targetH = (targetW / aspect).toInt().coerceAtLeast(2)

            // Decode bounds first, then sample down to roughly the target width.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                SafeLog.w(BG_TAG, "blur: bounds decode failed for $path")
                return@runCatching null
            }
            val sample = max(1, bounds.outWidth / targetW)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(path, opts) ?: run {
                SafeLog.w(BG_TAG, "blur: decodeFile returned null for $path")
                return@runCatching null
            }

            try {
                // Center-crop to the screen aspect ratio so the bitmap maps 1:1 to the root viewport.
                val curAspect = decoded.width.toFloat() / decoded.height.toFloat()
                var src = decoded
                if (abs(curAspect - aspect) > 0.02f) {
                    val cw: Int; val ch: Int
                    if (curAspect > aspect) { ch = decoded.height; cw = (ch * aspect).toInt() }
                    else { cw = decoded.width; ch = (cw / aspect).toInt() }
                    val cx = ((decoded.width - cw) / 2).coerceAtLeast(0)
                    val cy = ((decoded.height - ch) / 2).coerceAtLeast(0)
                    val cropped = Bitmap.createBitmap(decoded, cx, cy, cw.coerceAtLeast(2), ch.coerceAtLeast(2))
                    if (cropped !== decoded) { decoded.recycle(); src = cropped }
                }
                // Downscale + diffuse in one canvas pass. Compressing contrast 18% toward mid-grey
                // prevents bright wallpaper patches punching through frost; the restrained saturation
                // keeps colour identity without restoring the glare. This replaces the previous 1.18
                // saturation-only filter at exactly the same one-off wallpaper-load cost.
                val contrast = 0.82f
                val translation = 255f * (1f - contrast) * 0.5f
                val diffuse = android.graphics.ColorMatrix(
                    floatArrayOf(
                        contrast, 0f, 0f, 0f, translation,
                        0f, contrast, 0f, 0f, translation,
                        0f, 0f, contrast, 0f, translation,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                ).apply {
                    postConcat(android.graphics.ColorMatrix().apply { setSaturation(1.06f) })
                }
                val scaled = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                android.graphics.Canvas(scaled).apply {
                    val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
                        colorFilter = android.graphics.ColorMatrixColorFilter(diffuse)
                    }
                    drawBitmap(src, null, android.graphics.Rect(0, 0, targetW, targetH), paint)
                }
                src.recycle()
                val luminance = buildBackdropLuminanceMap(scaled)
                val levels = if (buildFrostPyramid) {
                    buildFrostMipPyramid(scaled)
                } else {
                    scaled.recycle()
                    emptyList()
                }
                BlurredBackdrop(
                    frostLevels = levels,
                    luminance = luminance,
                    rootSizePx = rootSizePx,
                )
            } catch (t: Throwable) {
                SafeLog.w(BG_TAG, "blur: crop/scale/blur threw ${t.javaClass.simpleName}: ${t.message}")
                decoded.recycle()
                null
            }
        }.onFailure { SafeLog.w(BG_TAG, "blur: produceState failed: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()
    }

/** Ten real blur levels at geometrically shrinking resolutions within one small memory budget. */
private fun buildFrostMipPyramid(base: Bitmap): List<androidx.compose.ui.graphics.ImageBitmap> {
    val result = ArrayList<androidx.compose.ui.graphics.ImageBitmap>(10)
    val dimensions = tv.own.owntv.ui.theme.frostMipDimensions(base.width, base.height)
    var current = stackBlur(base, radius = 4)
    dimensions.forEachIndexed { level, _ ->
        result += current.asImageBitmap()
        if (level < dimensions.lastIndex) {
            val (nextW, nextH) = dimensions[level + 1]
            val next = Bitmap.createScaledBitmap(current, nextW, nextH, true)
            current = stackBlur(next, radius = 2)
        }
    }
    return result
}

/** 32×18 wallpaper luminance cache; each surface later mean-samples only 16 floats. */
private fun buildBackdropLuminanceMap(bitmap: Bitmap): BackdropLuminanceMap {
    val columns = 32
    val rows = 18
    val values = FloatArray(columns * rows)
    fun linear(channel: Int): Float {
        val value = channel / 255f
        return if (value <= 0.04045f) value / 12.92f
        else Math.pow(((value + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
    }
    repeat(rows) { y ->
        val py = (((y + 0.5f) / rows) * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        repeat(columns) { x ->
            val px = (((x + 0.5f) / columns) * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
            val color = bitmap.getPixel(px, py)
            values[y * columns + x] =
                0.2126f * linear(android.graphics.Color.red(color)) +
                0.7152f * linear(android.graphics.Color.green(color)) +
                0.0722f * linear(android.graphics.Color.blue(color))
        }
    }
    return BackdropLuminanceMap(columns, rows, values)
}
