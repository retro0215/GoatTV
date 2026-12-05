package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.settings.data.LiveBuffer
import java.io.File

/**
 * AUDIO-001: "Stereo only" and "Hardware decoding" did nothing for Live TV unless a channel was playing at the
 * moment the setting changed. The Live engine keeps one ExoPlayer across tunes and rebuilt it for a changed
 * buffer or stereo recovery only — never for the audio sink or the decoder order it was built with.
 *
 * [LivePlayerBuild.staleReasons] is now the one decision `play()` makes before every tune (and so before every
 * preview, zap, promotion to fullscreen, restore after standby and Exo fallback): rebuild when anything fixed at
 * construction differs, reuse the player otherwise.
 */
class LiveAudioSettingsTest {

    private val lc = LiveBuffer.LoadControlMs(minBufferMs = 4_000, maxBufferMs = 6_000, bufferForPlaybackMs = 1_000, bufferForPlaybackAfterRebufferMs = 2_000)

    /** A player built under Auto with hardware decoding — the defaults. */
    private val autoHardware = LivePlayerBuild(lc, forceStereo = false, softwareFirst = false, stereoRecovery = false)

    // ---- The decision ----

    @Test fun `Stereo only chosen while Live TV was stopped rebuilds the player at the next tune`() {
        val wanted = autoHardware.copy(forceStereo = true)
        assertEquals(listOf(LivePlayerBuild.REASON_AUDIO_OUTPUT), wanted.staleReasons(autoHardware))
        // ...and back to Auto: the stereo-pinned player is replaced again.
        assertEquals(listOf(LivePlayerBuild.REASON_AUDIO_OUTPUT), autoHardware.staleReasons(wanted))
    }

    @Test fun `Hardware decoding switched while stopped rebuilds the player at the next tune`() {
        val software = autoHardware.copy(softwareFirst = true)
        assertEquals(listOf(LivePlayerBuild.REASON_DECODER_ORDER), software.staleReasons(autoHardware))
        assertEquals(listOf(LivePlayerBuild.REASON_DECODER_ORDER), autoHardware.staleReasons(software))
    }

    @Test fun `unchanged settings never rebuild — zapping, previews and restores reuse the player`() {
        assertTrue(autoHardware.staleReasons(autoHardware.copy()).isEmpty())
        val stereoSoftware = autoHardware.copy(forceStereo = true, softwareFirst = true)
        assertTrue(stereoSoftware.staleReasons(stereoSoftware.copy()).isEmpty())
    }

    @Test fun `Auto and Surround build the same player, so switching between them costs no rebuild`() {
        // Both keep passthrough and multichannel: forceStereo is false for each (AudioOutputPolicy.allowsMultichannel).
        assertTrue(AudioOutputPolicy.allowsMultichannel(SurroundMode.AUTO))
        assertTrue(AudioOutputPolicy.allowsMultichannel(SurroundMode.SURROUND))
        assertTrue(!AudioOutputPolicy.allowsMultichannel(SurroundMode.STEREO))
        assertTrue(autoHardware.staleReasons(autoHardware).isEmpty())
    }

    @Test fun `the earlier rebuild reasons still hold - buffer settings and stereo recovery`() {
        val newBuffer = autoHardware.copy(loadControl = lc.copy(bufferForPlaybackMs = 3_000))
        assertEquals(listOf(LivePlayerBuild.REASON_LOAD_CONTROL), newBuffer.staleReasons(autoHardware))
        val recovered = autoHardware.copy(forceStereo = true, stereoRecovery = true)
        assertEquals(listOf(LivePlayerBuild.REASON_AUDIO_OUTPUT, LivePlayerBuild.REASON_STEREO_RECOVERY), recovered.staleReasons(autoHardware))
    }

    @Test fun `every change made while stopped is caught together`() {
        val wanted = LivePlayerBuild(lc.copy(maxBufferMs = 9_000), forceStereo = true, softwareFirst = true, stereoRecovery = false)
        assertEquals(
            listOf(LivePlayerBuild.REASON_LOAD_CONTROL, LivePlayerBuild.REASON_AUDIO_OUTPUT, LivePlayerBuild.REASON_DECODER_ORDER),
            wanted.staleReasons(autoHardware),
        )
    }

    @Test fun `no player yet means nothing to replace`() {
        assertTrue(autoHardware.staleReasons(null).isEmpty())
    }

    // ---- How the Live engine uses it ----

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/player/$name").takeIf { it.exists() } ?: File("app/src/main/java/tv/own/owntv/player/$name"))
            .readText().replace("\r\n", "\n")

    private val live = source("LivePreviewEngine.kt")

    private fun body(of: String, start: String, end: String): String = of.substringAfter(start).substringBefore(end)

    @Test fun `play compares the existing player with what the tune needs before reusing it`() {
        val play = body(live, "    fun play(", "    private fun rebuildForSettingChange(")
        val check = play.indexOf("wantedBuild().staleReasons(builtConfig)")
        val reuse = play.indexOf("val p = player ?: build().also { player = it }")
        assertTrue("play() checks the built configuration", check >= 0)
        assertTrue("before it reuses or builds the player", reuse > check)
        assertTrue("and releases a stale player", play.substring(check, reuse).contains("release()"))
    }

    @Test fun `build records exactly the configuration it builds the renderers with`() {
        val build = body(live, "    private fun build(): ExoPlayer {", "        return ExoPlayer.Builder(context)")
        assertTrue(build.contains("val config = wantedBuild(lc)"))
        assertTrue(build.contains("forceStereo = config.forceStereo"))
        assertTrue(build.contains("softwareFirst = config.softwareFirst"))
        assertTrue(build.contains("builtConfig = config"))
    }

    @Test fun `the wanted build follows the live settings values`() {
        val wanted = body(live, "    private fun wantedBuild(", "    )\n")
        assertTrue(wanted.contains("forceStereo = stereoRecovery.forceStereo(surroundMode)"))
        assertTrue(wanted.contains("softwareFirst = !hwDecodingEnabled"))
        assertTrue(wanted.contains("stereoRecovery = stereoRecovery.active"))
    }

    @Test fun `a change during playback still rebuilds the playing channel at once`() {
        val surround = body(live, "settings.surroundMode.onEach { mode ->", "}.launchIn(settingsScope)")
        val hw = body(live, "settings.hwDecoding.onEach { on ->", "}.launchIn(settingsScope)")
        assertTrue(surround.contains("currentUrl?.let { rebuildForSettingChange() }"))
        assertTrue(hw.contains("currentUrl?.let { rebuildForSettingChange() }"))
    }

    @Test fun `Movies and Series, hero previews and mpv keep applying the settings to new players`() {
        val vod = source("ExoSubtitleEngine.kt")
        assertTrue("VOD rebuilds for decode path and stereo", vod.contains("builtForSoftware != softwarePreferred || builtForStereo != wantStereo"))
        val hero = source("HeroPreviewEngine.kt")
        assertTrue("hero preview rebuilds for decode path", hero.contains("wantSoftware != builtForSoftware"))
        val mpv = source("OwnTVPlayer.kt")
        assertTrue("mpv keeps the hardware decoding value for its next load", mpv.contains("settings.hwDecoding.onEach { on ->\n            hwDecoding = on"))
        assertTrue("mpv keeps the surround value for its next load", mpv.contains("settings.surroundMode.onEach { mode ->\n            val changed = surroundMode != mode\n            surroundMode = mode"))
    }
}
