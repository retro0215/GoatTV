package tv.own.owntv.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import tv.own.owntv.player.PlaybackKeepAwake.Activity
import java.io.File

/**
 * Playback reliability: one keep-awake owner for every video surface (kept through buffering, reconnects and handoffs;
 * released on a deliberate pause or stop, a terminal failure, backgrounding, a profile change or 10 minutes without
 * progress), and a VOD reconnect budget that survives more than one dropped connection.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackReliabilityTest {

    private fun src(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    private var clock = 1_000_000L
    private val events = ArrayList<String>()
    private fun policy() = PlaybackKeepAwake(now = { clock }, log = { events += it })

    @Before fun clean() = PlaybackSessionLog.clear()

    // ---------- keep-awake ----------

    @Test fun `continuous playback with no remote input keeps the screen on for as long as it progresses`() {
        val k = policy()
        k.report("player", Activity.ACTIVE)
        assertTrue(k.keepOn.value)
        repeat(12) { clock += 5 * 60_000L; k.progress("player"); k.tick() } // an hour
        assertTrue(k.keepOn.value)
    }

    @Test fun `the Live TV preview pane keeps the screen on (it held nothing before)`() {
        val k = policy()
        k.report("live", Activity.ACTIVE)
        assertTrue(k.keepOn.value)
    }

    @Test fun `temporary buffering and a reconnect keep it on, an ExoPlayer rebuffer included`() {
        val k = policy()
        k.report("player", Activity.ACTIVE)
        k.report("player", Activity.BUFFERING) // isPlaying false while rebuffering: this used to clear the flag
        assertTrue(k.keepOn.value)
        clock += 60_000L; k.tick()
        assertTrue("a reconnect a minute long", k.keepOn.value)
        k.report("player", Activity.ACTIVE); k.progress("player")
        assertTrue(k.keepOn.value)
    }

    @Test fun `ten minutes without progress releases it, and buffering callbacks cannot extend that`() {
        val k = policy()
        k.report("player", Activity.ACTIVE)
        repeat(20) { // flapping states for 10 min, never any real progress
            clock += 30_000L
            k.report("player", if (it % 2 == 0) Activity.BUFFERING else Activity.ACTIVE)
            k.tick()
        }
        assertFalse(k.keepOn.value)
        assertTrue(events.any { it.contains("no progress") })
        k.progress("player")
        assertTrue("real progress takes it back", k.keepOn.value)
    }

    @Test fun `an engine handoff never drops it, but the grace ends after 10 seconds without a successor`() {
        val k = policy()
        k.report("live", Activity.ACTIVE)
        k.report("live", Activity.STOPPED) // the preview hands the channel to the full-screen player
        assertTrue(k.keepOn.value)
        clock += 3_000L
        k.report("player", Activity.BUFFERING)
        clock += 20_000L; k.tick()
        assertTrue("the successor holds it", k.keepOn.value)
        k.report("player", Activity.STOPPED)
        clock += 9_000L; k.tick()
        assertTrue(k.keepOn.value)
        clock += 2_000L; k.tick()
        assertFalse("no successor: released after the grace", k.keepOn.value)
    }

    @Test fun `a deliberate pause releases at once, a transitional not-playing gets the grace`() {
        val k = policy()
        k.report("player", Activity.ACTIVE)
        k.report("player", Activity.PAUSED, deliberate = true)
        assertFalse(k.keepOn.value)
        k.report("player", Activity.ACTIVE)
        k.report("player", Activity.PAUSED, deliberate = false)
        assertTrue(k.keepOn.value)
        clock += 10_001L; k.tick()
        assertFalse(k.keepOn.value)
    }

    @Test fun `a terminal failure releases at once`() {
        val k = policy()
        k.report("player", Activity.ACTIVE)
        k.report("player", Activity.FAILED)
        assertFalse(k.keepOn.value)
    }

    @Test fun `a deliberate stop, backgrounding and a profile change cancel the grace immediately`() {
        val k = policy()
        k.report("player", Activity.ACTIVE)
        k.deliberateStop()
        k.report("player", Activity.STOPPED)
        assertFalse("leaving the player: no grace", k.keepOn.value)

        clock += 60_000L
        k.report("live", Activity.ACTIVE)
        k.report("live", Activity.STOPPED)
        assertTrue(k.keepOn.value)
        k.profileTransition()
        assertFalse(k.keepOn.value)

        k.report("live", Activity.ACTIVE)
        k.background()
        assertFalse("never while the app is not on screen", k.keepOn.value)
        assertTrue(events.any { it.contains("backgrounded during playback") })
        k.foreground()
        assertTrue(k.keepOn.value)
    }

    @Test fun `releasing one holder never clears another, and Rooms cannot clear the player's`() {
        val k = policy()
        k.hold("rooms")
        k.report("player", Activity.ACTIVE)
        k.release("rooms")
        assertTrue(k.keepOn.value)
        k.report("player", Activity.PAUSED, deliberate = true)
        assertFalse(k.keepOn.value)
        k.hold("rooms")
        clock += 60L * 60_000L; k.tick()
        assertTrue("a pinned holder is not subject to the progress rule", k.keepOn.value)
        k.release("rooms")
        assertFalse(k.keepOn.value)
        // Two pins: releasing one keeps the other.
        k.hold("rooms"); k.hold("multiscreen-pin")
        k.release("rooms")
        assertTrue("another holder's pin survives", k.keepOn.value)
        k.release("multiscreen-pin")
        assertFalse(k.keepOn.value)
        // A player inside its handoff grace keeps it through a Rooms release.
        k.report("player", Activity.ACTIVE)
        k.report("player", Activity.PAUSED)
        k.hold("rooms")
        k.release("rooms")
        assertTrue("the player's handoff grace survives another holder's release", k.keepOn.value)
    }

    @Test fun `the engine flows map to the right activity, and a customer pause is deliberate`() = runTest {
        val k = policy()
        val playing = MutableStateFlow(false)
        val buffering = MutableStateFlow(false)
        val error = MutableStateFlow<PlaybackFailure?>(null)
        val media = MutableStateFlow(false)
        val paused = MutableStateFlow(false)
        val pos = MutableStateFlow(0L)
        val job = launch { k.track(this, "player", playing, buffering, error, media, paused, pos) }
        runCurrent()
        assertFalse(k.keepOn.value)
        media.value = true; buffering.value = true; runCurrent()
        assertTrue("opening a stream", k.keepOn.value)
        buffering.value = false; playing.value = true; runCurrent()
        assertTrue(k.keepOn.value)
        paused.value = true; playing.value = false; runCurrent()
        assertFalse("the customer paused", k.keepOn.value)
        paused.value = false; playing.value = true; runCurrent()
        error.value = PlaybackFailure.LostConnection; runCurrent()
        assertFalse(k.keepOn.value)
        job.cancel()
        assertEquals(Activity.STOPPED, PlaybackKeepAwake.activityOf(isPlaying = true, buffering = true, failed = true, hasMedia = false))
    }

    @Test fun `wiring - one window-flag writer, every surface tracked, Home trailers never, Rooms through the policy`() {
        val main = src("MainActivity.kt")
        assertTrue(main.contains("val keepOn by keepAwake.keepOn.collectAsStateWithLifecycle()"))
        assertFalse("the first screen never tracks engines itself", main.contains("keepAwake.track(") || main.contains("keepAwake.attach("))
        val firstScreen = main.substringAfter("val keepOn by keepAwake.keepOn.collectAsStateWithLifecycle()").substringBefore("val viewModel: ShellViewModel")
        assertFalse("no player or live engine reference next to the keep-awake collector", firstScreen.contains("player.") || firstScreen.contains("previewEngine."))
        val module = src("di/PlayerModule.kt")
        assertTrue("the player attaches when Koin creates it", module.contains("attach(\"player\", p.isPlaying, p.buffering, p.error, p.hasMedia, p.pausedByUser, p.position, failureMayHandOff = { p.isLiveContent }, stallIsBuffering = { p.isLiveContent })"))
        assertTrue("the live engine attaches when Koin creates it", module.contains("attach(\"live\", e.isPlaying, e.buffering, e.error, e.hasMedia, e.pausedByUser, failureMayHandOff = { true }, stallIsBuffering = { true })"))
        val policy = src("player/PlaybackReliability.kt")
        assertTrue("the deadline tick starts with the first attachment", policy.substringAfter("fun attach(").substringBefore("@Synchronized private fun startTicking").contains("startTicking()"))
        assertTrue(main.contains("keepAwake.background()") && main.contains("keepAwake.foreground()"))
        assertFalse("no longer only the mpv player's playing state", main.contains("val playing by player.isPlaying.collectAsStateWithLifecycle()"))
        val writers = (File("src/main/java").takeIf(File::exists) ?: File("app/src/main/java")).walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.readText().contains("addFlags(") && it.readText().contains("FLAG_KEEP_SCREEN_ON") }
            .map { it.name }.toList()
        assertEquals(listOf("MainActivity.kt"), writers)
        assertTrue(src("features/rooms/RoomExperienceScreen.kt").contains("keepAwake.hold(\"rooms\")"))
        assertTrue(src("features/multiscreen/MultiscreenScreen.kt").contains("keepAwake.track(this, \"multiscreen\""))
        assertTrue(src("features/shell/OwnTVShell.kt").contains("keepAwake.deliberateStop()"))
        assertFalse("the preview surface no longer writes its own flag", src("features/shell/OwnTVShell.kt").contains("keepAwake = true"))
        assertFalse("passive Home previews never keep the device awake", src("features/home/HomeScreen.kt").contains("keepAwake"))
        assertTrue(src("di/PlayerModule.kt").contains("onChange(null, clear = keepAwake::profileTransition)"))
    }

    // ---------- VOD reconnects ----------

    @Test fun `two separate interruptions both recover, a run of failures exhausts the budget`() {
        val b = VodReconnectBudget()
        assertEquals(1, b.tryConsume())
        var t = 0L
        repeat(61) { b.noteProgress(t); t += 1_000L } // a healthy minute
        assertEquals("one attempt given back", 0, b.used)
        assertEquals(1, b.tryConsume())
        assertEquals(2, b.tryConsume()); assertEquals(3, b.tryConsume()); assertEquals(4, b.tryConsume())
        assertNull("bounded: no endless loop", b.tryConsume())
        assertTrue(b.exhausted)
    }

    @Test fun `only genuinely healthy playback restores, one attempt per minute`() {
        val b = VodReconnectBudget()
        repeat(3) { b.tryConsume() }
        b.noteProgress(0); b.noteProgress(50_000); b.noteUnhealthy() // buffering breaks the run
        assertFalse(b.noteProgress(70_000))
        assertTrue(b.noteProgress(130_000))
        assertEquals(2, b.used)
        assertTrue(b.noteProgress(190_000))
        assertEquals(1, b.used)
        b.reset()
        assertEquals(0, b.used)
    }

    @Test fun `classification - network, 5xx and early end retry, connection limits wait, refusals never retry`() {
        assertEquals(VodReconnect.Kind.RECOVERABLE, VodReconnect.classify(null))
        assertEquals(VodReconnect.Kind.RECOVERABLE, VodReconnect.classify(503))
        listOf(408, 429, 458, 509).forEach { assertEquals("$it", VodReconnect.Kind.CONNECTION_LIMIT, VodReconnect.classify(it)) }
        listOf(401, 403, 404, 410).forEach { assertEquals("$it", VodReconnect.Kind.TERMINAL, VodReconnect.classify(it)) }
        assertEquals(509, VodReconnect.mpvStatus("http: HTTP error 509 Bandwidth Limit Exceeded"))
        assertEquals(403, VodReconnect.mpvStatus("HTTP error 403 Forbidden"))
        assertNull(VodReconnect.mpvStatus("Connection reset by peer"))
    }

    @Test fun `delays 2, 4, 8, 8 s, at least 10 s on a connection limit, Retry-After honoured up to 60 s`() {
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 8_000L), (1..4).map { VodReconnect.delayMs(it, VodReconnect.Kind.RECOVERABLE) })
        assertEquals(10_000L, VodReconnect.delayMs(1, VodReconnect.Kind.CONNECTION_LIMIT))
        assertEquals(30_000L, VodReconnect.delayMs(1, VodReconnect.Kind.CONNECTION_LIMIT, retryAfterMs = 30_000L))
        assertEquals("capped", 60_000L, VodReconnect.delayMs(2, VodReconnect.Kind.RECOVERABLE, retryAfterMs = 3_600_000L))
        assertEquals(4_000L, VodReconnect.delayMs(2, VodReconnect.Kind.RECOVERABLE, retryAfterMs = 1_000L))
        assertEquals(120_000L, VodReconnect.parseRetryAfter("120", 0L))
        assertNull(VodReconnect.parseRetryAfter("soon", 0L))
        assertNull(VodReconnect.parseRetryAfter("-5", 0L))
        val now = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US).parse("Wed, 02 Dec 2026 10:00:00 GMT")!!.time
        assertEquals(45_000L, VodReconnect.parseRetryAfter("Wed, 02 Dec 2026 10:00:45 GMT", now))
    }

    @Test fun `wiring - mpv reconnects from the position after its input is closed, within the budget, never on a refusal`() {
        val p = src("player/OwnTVPlayer.kt")
        assertFalse("the once-per-film flag is gone", p.contains("triedMidStreamReload"))
        // 6B-4 put the reached-end completion first, so the mid-film branch is the plain else that follows it.
        val branch = p.substringAfter("// The item did NOT reach its end: the provider dropped the connection mid-film.").substringBefore("override fun ")
        assertTrue(branch.contains("VodReconnect.classify(VodReconnect.mpvStatus(lastMpvError))"))
        assertTrue(branch.contains("vodReconnects.tryConsume()"))
        assertTrue("a refusal (terminal 4xx) never consumes an attempt or reconnects", branch.contains("val attempt = if (archiveThisItem || currentUrl == null || kind == VodReconnect.Kind.TERMINAL) null else vodReconnects.tryConsume()"))
        assertTrue("position, audio and subtitles kept: the same item, not a new one", branch.contains("reload(currentUrl!!, isLive = false, resetRetries = false)"))
        assertTrue("a stop, a new title, backgrounding or a profile change cancels it", branch.contains("if (gen == loadGeneration && currentUrl != null)"))
        assertTrue("normal end of content is not a failure", p.contains("if (reachedEnd && autoPlayNext && !autoNextCancelled && playlist.isNotEmpty())"))
        val stop = p.substringAfter("    fun stop() {").substringBefore("\n    }\n")
        assertTrue(stop.contains("loadGeneration++"))
        assertTrue(p.contains("vodReconnects.reset()"))
    }

    @Test fun `wiring - ExoPlayer reconnects on the same engine after closing the old connection, then falls back as before`() {
        val p = src("player/OwnTVPlayer.kt")
        val exo = p.substringAfter("override fun onRecoverableInterruption(").substringBefore("\n        }\n    }")
        assertTrue(exo.contains("if (kind == VodReconnect.Kind.TERMINAL) return false"))
        assertTrue(exo.indexOf("exoEngine?.stop()") in 0 until exo.indexOf("delay(waitMs)"))
        assertTrue(exo.indexOf("connectionPool.evictAll()") in 0 until exo.indexOf("delay(waitMs)"))
        assertTrue(exo.contains("startExo(args.url, pos, args.surface, args.sub)"))
        assertTrue(exo.contains("VodReconnect.delayMs(attempt, kind, retryAfterMs)"))
        val engine = src("player/ExoSubtitleEngine.kt")
        assertTrue(engine.contains("if (renderedThisItem && error.errorCode in INTERRUPTION_ERROR_CODES) {"))
        assertTrue(engine.contains("if (callbacks.onRecoverableInterruption(status, retryAfter)) return"))
        assertTrue("not handled: the existing fallback", engine.contains("callbacks.onError(friendlyFailure(error))"))
        assertTrue("Live TV keeps BUG-008", src("player/LiveReconnectBudget.kt").contains("const val HEALTHY_MS = 60_000L"))
    }

    // ---------- diagnostics ----------

    @Test fun `the session history is bounded, de-duplicated, redacted and part of the exported report`() {
        repeat(200) { PlaybackSessionLog.event("event $it") }
        assertEquals(PlaybackSessionLog.MAX_LINES, PlaybackSessionLog.snapshot().lines().size)
        PlaybackSessionLog.clear()
        PlaybackSessionLog.event("keep-awake on (player)"); PlaybackSessionLog.event("keep-awake on (player)")
        assertEquals(1, PlaybackSessionLog.snapshot().lines().size)
        PlaybackSessionLog.event("reconnect http://bob:hunter2@panel.example:8080/movie/bob/hunter2/77.mkv")
        assertFalse(PlaybackSessionLog.snapshot().contains("hunter2"))
        assertTrue(src("player/PlaybackErrorLog.kt").contains("PlaybackSessionLog.snapshot()"))
    }
}
