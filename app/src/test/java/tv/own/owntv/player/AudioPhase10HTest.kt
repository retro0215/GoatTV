package tv.own.owntv.player

import tv.own.owntv.core.brand.BrandFeatureManifest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 10H, the remaining audio findings. BEHAVIOURAL tests run the real decision code with fakes and a controllable
 * clock; WIRING checks read the source to confirm the decision is used where it must be (the engines themselves need
 * a device to construct). AUDIO-003 (undecodable audio after the start), AUDIO-007 / AUDIO-012 (Settings copy that
 * promised a fallback and a Surround difference that do not exist), AUDIO-008 (stereo recovery beyond Live
 * ExoPlayer), AUDIO-009 (Live passthrough track switch re-primed on unseekable streams too).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPhase10HTest {

    private fun main(path: String) =
        (File("src/main/$path").takeIf(File::exists) ?: File("app/src/main/$path")).readText()

    // ================= BEHAVIOURAL =================

    // ---- AUDIO-009 ----

    @Test fun `AUDIO-009 - a passthrough switch on an unseekable live stream re-opens the audio output (was left broken)`() {
        assertEquals(LiveAudioRePrime.Action.SELECT_AND_REOPEN_AUDIO,
            LiveAudioRePrime.decide(alreadySelected = false, legacyPassthrough = false, outputPassthrough = true, seekable = false, audioEnabled = true))
        assertEquals("seekable keeps the cheaper seek", LiveAudioRePrime.Action.SELECT_AND_SEEK,
            LiveAudioRePrime.decide(false, false, outputPassthrough = true, seekable = true, audioEnabled = true))
    }

    @Test fun `AUDIO-009 - the open AudioTrack decides (E-AC-3 JOC and DTS-HD missed by the old guess), the guess only before one opens`() {
        assertEquals("JOC bitstream the name guess missed", LiveAudioRePrime.Action.SELECT_AND_REOPEN_AUDIO,
            LiveAudioRePrime.decide(false, legacyPassthrough = false, outputPassthrough = true, seekable = false, audioEnabled = true))
        assertEquals("decoded in the app: no re-prime", LiveAudioRePrime.Action.SELECT,
            LiveAudioRePrime.decide(false, legacyPassthrough = true, outputPassthrough = false, seekable = false, audioEnabled = true))
        assertEquals("nothing open yet: the old guess", LiveAudioRePrime.Action.SELECT_AND_SEEK,
            LiveAudioRePrime.decide(false, legacyPassthrough = true, outputPassthrough = null, seekable = true, audioEnabled = true))
    }

    @Test fun `AUDIO-009 - no churn - the track already playing, or audio switched off on purpose (muted preview, Multiscreen)`() {
        assertEquals(LiveAudioRePrime.Action.SELECT, LiveAudioRePrime.decide(alreadySelected = true, false, true, false, true))
        assertEquals(LiveAudioRePrime.Action.SELECT, LiveAudioRePrime.decide(false, false, true, false, audioEnabled = false))
    }

    // ---- AUDIO-003 ----

    private fun watch(scope: TestScope, flag: MutableStateFlow<Boolean>): () -> Boolean {
        var fired = false
        scope.launch { AudioDecodabilityWatch.awaitPersistentlyUndecodable(flag); fired = true }
        scope.runCurrent()
        return { fired }
    }

    @Test fun `AUDIO-003 - audio that becomes undecodable during playback is handed over after 2 s (was never checked again)`() {
        val scope = TestScope(StandardTestDispatcher())
        val flag = MutableStateFlow(false)
        val fired = watch(scope, flag)
        scope.advanceTimeBy(60_000); scope.runCurrent()
        assertFalse("decodable audio: nothing happens", fired())
        flag.value = true; scope.runCurrent()
        scope.advanceTimeBy(AudioDecodabilityWatch.DEBOUNCE_MS - 1); scope.runCurrent()
        assertFalse(fired())
        scope.advanceTimeBy(1); scope.runCurrent()
        assertTrue(fired())
    }

    @Test fun `AUDIO-003 - a capability flap that settles within the window changes nothing`() {
        val scope = TestScope(StandardTestDispatcher())
        val flag = MutableStateFlow(false)
        val fired = watch(scope, flag)
        repeat(5) {
            flag.value = true; scope.runCurrent()
            scope.advanceTimeBy(1_500); scope.runCurrent()
            flag.value = false; scope.runCurrent()
            scope.advanceTimeBy(1_000); scope.runCurrent()
        }
        assertFalse(fired())
    }

    // ---- AUDIO-008 ----

    @Test fun `AUDIO-008 - the Movies-Series player answers the HUD's stereo recovery (the interface default was a no-op)`() {
        val player = mockk<OwnTVPlayer>(relaxed = true)
        every { player.stereoRecoveryAvailable() } returns true
        val engine = MpvPlaybackEngine(player)
        assertTrue(engine.stereoRecoveryAvailable())
        engine.recoverAudioAsStereo()
        verify(exactly = 1) { player.recoverAudioAsStereo() }
    }

    @Test fun `AUDIO-008 - the session override is stereo only while in force, never written, and bounded to one rebuild`() {
        val s = StereoRecoverySession()
        assertFalse(s.forceStereo(SurroundMode.AUTO))
        assertTrue(s.isAvailable(featureEnabled = true, mode = SurroundMode.AUTO, tuned = true, hasAudioTrack = true, silencedOnPurpose = false))
        assertTrue(s.begin())
        assertFalse("one at a time", s.begin())
        s.finish(true)
        assertTrue(s.forceStereo(SurroundMode.SURROUND))
        assertFalse("already stereo: not offered again", s.isAvailable(true, SurroundMode.AUTO, true, true, false))
        assertTrue(s.clear())
        assertFalse(s.forceStereo(SurroundMode.AUTO))
        assertFalse("never offered for Stereo only", s.isAvailable(true, SurroundMode.STEREO, true, true, false))
        assertFalse("never for a muted player", s.isAvailable(true, SurroundMode.AUTO, true, true, silencedOnPurpose = true))
    }

    // ---- AUDIO-012 ----

    @Test fun `AUDIO-012 - Auto and Surround genuinely behave the same today (the copy now says so)`() {
        assertEquals(AudioSinkKind.of(!AudioOutputPolicy.allowsMultichannel(SurroundMode.AUTO)), AudioSinkKind.of(!AudioOutputPolicy.allowsMultichannel(SurroundMode.SURROUND)))
        assertEquals(maxAudioChannelsFor(SurroundMode.AUTO), maxAudioChannelsFor(SurroundMode.SURROUND))
        assertEquals(AudioSinkKind.STEREO_PCM, AudioSinkKind.of(!AudioOutputPolicy.allowsMultichannel(SurroundMode.STEREO)))
        assertEquals("Stereo only stays the only stereo mode", 2, maxAudioChannelsFor(SurroundMode.STEREO))
    }

    // ================= WIRING (source checks) =================

    @Test fun `AUDIO-007 - no Settings text promises the removed automatic fallback, in any locale`() {
        val res = File(File("src/main/res").takeIf(File::isDirectory) ?: File("app/src/main/res").absoluteFile, "")
        val english = File(res, "values/strings_settings.xml").readText()
        val auto = Regex("""name="settings_audio_auto_description">([^<]*)<""").find(english)!!.groupValues[1]
        val surround = Regex("""name="settings_audio_surround_description">([^<]*)<""").find(english)!!.groupValues[1]
        assertFalse(auto.contains("automatically"))
        assertFalse(surround.contains("falls back"))
        assertTrue(surround.contains("same as Auto"))
        assertTrue("the way back to sound is named", auto.contains("Stereo only") && surround.contains("Stereo only"))
        res.listFiles()!!.filter { it.name.startsWith("values") }.forEach { dir ->
            val f = File(dir, "strings_settings.xml")
            if (f.exists()) {
                val t = f.readText()
                assertFalse("${dir.name}: old Auto key (promised a fallback)", t.contains("name=\"settings_surround_auto_description\""))
                assertFalse("${dir.name}: old Surround key", t.contains("name=\"settings_surround_forced_description\""))
            }
        }
        val screen = main("java/tv/own/owntv/features/shell/components/SettingsScreen.kt")
        assertTrue(screen.contains("SurroundMode.AUTO -> stringResource(R.string.settings_audio_auto_description)"))
        assertTrue(screen.contains("SurroundMode.SURROUND -> stringResource(R.string.settings_audio_surround_description)"))
    }

    @Test fun `AUDIO-003 wiring - the Live ViewModel keeps watching for the whole tune and hands over through the bounded ladder`() {
        val vm = main("java/tv/own/owntv/features/live/LiveViewModel.kt")
        val block = vm.substringAfter("if (previewEngine.audioUnsupported.value) { advanceLadder(channel, \"no decodable audio track\"); return@launch }")
            .substringBefore("audioWatch.cancel()")
        assertTrue(block.contains("AudioDecodabilityWatch.awaitPersistentlyUndecodable(previewEngine.audioUnsupported)"))
        assertTrue(block.contains("if (isStill(channel)) advanceLadder(channel, \"audio became undecodable during playback\")"))
        assertTrue("ends with the tune", block.contains("watchExoAfterFirstFrame(channel)"))
    }

    @Test fun `AUDIO-009 wiring - the Live engine uses the decision and re-opens the audio output by toggling the renderer`() {
        val engine = main("java/tv/own/owntv/player/LivePreviewEngine.kt")
        val sel = engine.substringAfter("private fun applyAudioSelection(id: Int) {").substringBefore("override fun selectSubtitle")
        assertTrue(sel.contains("outputPassthrough = audioWatchdog.outputPassthrough"))
        assertTrue(sel.contains("seekable = p.isCurrentMediaItemSeekable"))
        assertTrue(sel.contains("audioEnabled = !audioTrackDisabled"))
        assertTrue(sel.contains(".setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_AUDIO, true).build()"))
        assertTrue("restored to the engine's own state, in a finally (Phase 10I)", sel.contains("} finally {") && sel.contains(".setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_AUDIO, audioTrackDisabled).build()"))
        assertFalse("the seekable-only gate is gone", sel.contains("if (audioWatchdog.passthrough && p.isCurrentMediaItemSeekable)"))
    }

    @Test fun `AUDIO-008 wiring - the session override reaches both VOD engines and ends with the player or a setting change`() {
        val p = main("java/tv/own/owntv/player/OwnTVPlayer.kt")
        assertTrue(p.contains("if (AudioOutputPolicy.allowsMultichannel(effectiveSurround())) MpvAudioChannels.listFor(MpvAudioChannels.outputPcmChannelCounts(context)) else \"stereo\""))
        assertTrue(p.contains("engine.surroundMode = effectiveSurround()"))
        assertTrue(p.contains("featureEnabled = tv.own.owntv.BuildConfig.AUDIO_STEREO_RECOVERY,"))
        assertTrue(p.contains("stereoRecovery.clear() // AUDIO-008: the session ends with the player"))
        assertTrue(p.contains("if (changed) stereoRecovery.clear()"))
        assertTrue("same rebuild as a Surround change, same position", p.substringAfter("fun recoverAudioAsStereo() {").substringBefore("\n    }\n").contains("reloadCurrentInPlace()"))
        // Brand roll-out: approved for all four brands (BP1), declared once in app/brand-features.json.
        BrandFeatureManifest.assertSharedOn("AUDIO_STEREO_RECOVERY")
    }

    @Test fun `Phase 10H review - the tune answer fits the alarm receiver's goAsync budget`() {
        assertTrue(tv.own.owntv.core.notification.ReminderEventBus.AUTOTUNE_ANSWER_TIMEOUT_MS < 10_000L)
    }
}
