package tv.own.owntv.core.startup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.player.PlaybackEngineInstances
import java.io.File

/**
 * ANR-001 wiring: what MainActivity may do before the first screen. The Activity cannot run on the JVM, so these pin
 * the structure the device measurements depend on; each pin names the regression it stops.
 */
class StartupWiringTest {

    private fun root(): File = File("src/main/java/tv/own/owntv").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv")
    private fun source(name: String) = File(root(), name).readText()
    private val main by lazy { source("MainActivity.kt") }

    @Test fun `no lifecycle hook creates a playback engine`() {
        for (engine in listOf("OwnTVPlayer", "LivePreviewEngine", "HeroPreviewEngine")) {
            assertFalse("MainActivity must not inject $engine", Regex("""$engine\s+by\s+inject\(\)""").containsMatchIn(main))
            assertFalse("MainActivity must not get<$engine>()", main.contains("get<tv.own.owntv.player.$engine>()") || main.contains("get<$engine>()"))
        }
        val stop = main.substringAfter("override fun onStop() {").substringBefore("override fun onStart()")
        assertTrue(stop.contains("engines.player?.onAppBackgrounded()"))
        assertTrue(stop.contains("engines.live?.onAppBackgrounded()"))
        assertTrue(stop.contains("engines.hero?.stop()"))
        val start = main.substringAfter("private fun onStartAfterStartup() {").substringBefore("\n    }\n")
        assertTrue(start.contains("engines.player?.onAppForegrounded()"))
        assertTrue(start.contains("engines.live?.onAppForegrounded()"))
        assertTrue("keep-awake is told about the foreground first, as before", start.indexOf("keepAwake.foreground()") in 0 until start.indexOf("engines.player"))
        val switch = main.substringAfter("onSwitchProfile = {").substringBefore("gateSession.requestSwitchProfile()")
        assertTrue(switch.contains("engines.player?.let { it.onAppBackgrounded(); it.discardBackgroundRestore() }"))
        assertTrue(switch.contains("engines.live?.let { it.stop(); it.discardBackgroundRestore() }"))
        assertTrue(switch.contains("engines.hero?.stop()"))
    }

    @Test fun `each engine records itself when Koin creates it, next to its keep-awake attachment`() {
        val module = source("di/PlayerModule.kt")
        val player = module.substringAfter("OwnTVPlayer(androidContext()").substringBefore("\n    }\n")
        assertTrue(player.contains("attach(\"player\"") && player.contains("PlaybackEngineInstances.created(p)"))
        val live = module.substringAfter("LivePreviewEngine(androidContext()").substringBefore("\n    }\n")
        assertTrue(live.contains("attach(\"live\"") && live.contains("PlaybackEngineInstances.created(e)"))
        val hero = module.substringAfter("HeroPreviewEngine(androidContext()").substringBefore("\n    }\n")
        assertTrue(hero.contains("PlaybackEngineInstances.created(it)"))
        assertEquals("only Koin constructs the engines", 1, Regex("""\bOwnTVPlayer\(androidContext\(\)""").findAll(
            root().walkTopDown().filter { it.isFile && it.extension == "kt" }.joinToString("\n") { it.readText() }).count())
    }

    @Test fun `a never-created engine is null, so a hook has nothing to call`() {
        // A fresh process (this JVM has no Koin graph): every hook is a no-op instead of a construction.
        assertNull(PlaybackEngineInstances.player)
        assertNull(PlaybackEngineInstances.live)
        assertNull(PlaybackEngineInstances.hero)
    }

    @Test fun `the first screen is the startup window until the warm-up is ready, and reads nothing behind the gate`() {
        val content = main.substringAfter("Perf.stamp(\"db-probed\")").substringBefore("private fun ShellHost(")
        val beforeWarm = content.substringBefore("if (!warmed) {")
        assertTrue(beforeWarm.contains("val warmed by warmup.ready.collectAsStateWithLifecycle()"))
        for (banned in listOf("koinViewModel", "ShellViewModel", "profilesVm", "profileState", "player.", "engines.", "previewEngine.")) {
            assertFalse("nothing before the warm check resolves $banned", beforeWarm.substringAfter("setContent {").contains(banned))
        }
        val branch = content.substringAfter("if (!warmed) {").substringBefore("} else {")
        assertEquals("StartupWindow()", branch.trim())
        assertTrue("the shell graph is only reached after the warm-up", content.indexOf("val viewModel: ShellViewModel = koinViewModel()") > content.indexOf("} else {"))
        val window = source("StartupWindow.kt")
        for (banned in listOf("koin", "ViewModel", "profile", "Profile", "player", "Player", "Dao", "Repository", "collectAsState")) {
            assertFalse("the startup window reads no app state ($banned)", window.substringAfter("internal fun StartupWindow()").contains(banned))
        }
        assertTrue("it takes focus so the window handles input at once", window.contains(".focusable()") && window.contains("focus.requestFocus()"))
        assertTrue("brand look: the splash colour and mark", window.contains("R.color.owntv_window_bg") && window.contains("R.drawable.ic_splash_mark"))
        assertTrue("the mark is decoded off the main thread", window.contains("withContext(Dispatchers.IO)"))
    }

    @Test fun `the warm-up starts after a successful probe and never on a recovery screen`() {
        val dest = main.substringAfter("private fun showStartupDestination(").substringBefore("private fun ShellHost(")
        val recovery = dest.substringBefore("Perf.stamp(\"db-probed\")")
        assertFalse("no warm-up behind a recovery screen", recovery.contains("warmup.run("))
        assertTrue("the deferred resume check is released there as before", recovery.indexOf("warmup.markReady()") in 0 until recovery.indexOf("runPendingStart()"))
        val normal = dest.substringAfter("Perf.stamp(\"db-probed\")")
        assertTrue(normal.indexOf("warmup.run(onSlow = {") in 0 until normal.indexOf("setContent {"))
        assertTrue("on the worker, not the main thread", source("core/startup/StartupWarmup.kt").contains("dispatcher: CoroutineDispatcher = Dispatchers.Default"))
    }

    @Test fun `the resume auto-refresh check waits for the warm-up instead of building the graph on main`() {
        val start = main.substringAfter("private fun onStartAfterStartup() {").substringBefore("\n    }\n")
        val launch = start.substringAfter("lifecycleScope.launch {")
        assertTrue(launch.indexOf("warmup.ready.first { it }") in 0 until launch.indexOf("shellViewModel.checkAutoRefresh(includeStartup = false)"))
    }

    @Test fun `shell-only state is collected in ShellHost, gate and destination logic stay at the root`() {
        val root = main.substringAfter("} else {").substringBefore("private fun ShellHost(")
        for (s in listOf("avatarId", "profileName", "sourceSummary", "playlists", "activePlaylistId", "weather", "weatherFahrenheit", "selectedSection", "visibleSections", "isOnline")) {
            assertFalse("$s is not collected at the root", root.contains("val $s by viewModel.$s.collectAsStateWithLifecycle()"))
            assertTrue("$s is collected in ShellHost", main.substringAfter("private fun ShellHost(").contains("val $s by viewModel.$s.collectAsStateWithLifecycle()"))
        }
        for (s in listOf("themeMode", "uiZoomPercent", "fontCustomization", "glassConfig", "bgImagePath", "activeProfileId")) {
            assertTrue("$s stays at the root", root.contains("val $s by viewModel.$s.collectAsStateWithLifecycle()"))
        }
        assertTrue(root.contains("shellReady -> ShellHost(viewModel, gateSession, themeMode, uiZoomPercent, fontCustomization, activeProfileId)"))
        assertTrue("an unexpected state still falls through to nothing", root.contains("else -> Unit"))
        assertTrue(root.contains("gateRequired && !authenticatedForActiveProfile -> ProfileGate("))
        assertTrue(root.indexOf("gateRequired && !authenticatedForActiveProfile -> ProfileGate(") < root.indexOf("shellReady -> ShellHost("))
    }

    @Test fun `the splash timeout and keep condition are unchanged`() {
        assertTrue(main.contains("private const val SPLASH_TIMEOUT_MS = 2_000L"))
        assertTrue(main.contains("splash.setKeepOnScreenCondition { !contentReady && (probing || SystemClock.uptimeMillis() < splashDeadline) }"))
    }

    @Test fun `first frame, focused window and first key are stamped separately`() {
        assertTrue(main.contains("Perf.stamp(\"first-frame\")"))
        assertTrue(main.contains("Perf.stamp(\"window-focused\")"))
        assertTrue(main.contains("Perf.stamp(\"first-key-handled waited="))
        val key = main.substringAfter("private fun stampFirstKey() {").substringBefore("\n    }\n")
        assertTrue("every key still reaches the Activity", key.contains("return original.dispatchKeyEvent(event)"))
        assertTrue("the Activity's own callback is put back after the first key", key.contains("if (window.callback === this) window.callback = original"))
        assertFalse("not the restricted AndroidX override", main.contains("\n    override fun dispatchKeyEvent("))
        assertTrue(main.indexOf("stampFirstKey()") in 0 until main.indexOf("setContent {\n            // First composition pass"))
        assertTrue(main.indexOf("stampFirstFrame()") in 0 until main.indexOf("setContent {\n            // First composition pass"))
    }
}
