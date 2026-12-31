package tv.own.owntv.features.askai

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.player.NavState
import tv.own.owntv.player.PlaybackEngine
import tv.own.owntv.player.TrackOption

/** Ask AI 2.0 Phase 3: Ask AI over the player — channel commands, player rules, actions on the engine, indicators. */
class AskAiPlayerOverlayTest {
    private val scope = AskAiScope(1, isKids = false, hasMovies = true, hasSeries = true, hasLive = true)
    private fun cmd(text: String) = AskAiCommandRouter.parse(text)

    // ------------------------------------------------------------ channel commands (EN / ES / FR)

    @Test
    fun channelUpAndDownInThreeLanguages() {
        listOf("channel up", "next channel", "canal siguiente", "sube de canal", "chaîne suivante").forEach {
            assertEquals(it, AskAiActionKind.CHANNEL_UP, cmd(it)?.kind)
        }
        listOf("channel down", "previous channel", "canal anterior", "baja de canal", "chaîne précédente").forEach {
            assertEquals(it, AskAiActionKind.CHANNEL_DOWN, cmd(it)?.kind)
        }
    }

    @Test
    fun aBarePlayIsAPlayerCommand_inThreeLanguages() {
        // Found on the onn: a bare "play" went to the cloud (3.5 s) while "pause" answered on the TV in 0.1 s.
        listOf("play", "play it", "press play", "reproducir", "reproduce", "lecture", "lance la lecture").forEach {
            assertEquals(it, AskAiActionKind.PLAY, cmd(it)?.kind)
        }
        // A title after "play" is still a title, never the bare command.
        assertEquals(null, cmd("play groundhog day")?.takeIf { it.kind == AskAiActionKind.PLAY })
    }

    @Test
    fun tuneByNumberOrName() {
        assertEquals(AskAiAction(AskAiActionKind.TUNE_CHANNEL, number = 205), cmd("channel 205"))
        assertEquals(AskAiAction(AskAiActionKind.TUNE_CHANNEL, number = 205), cmd("go to channel 205"))
        assertEquals(AskAiAction(AskAiActionKind.TUNE_CHANNEL, number = 7), cmd("pon el canal 7"))
        assertEquals(AskAiAction(AskAiActionKind.TUNE_CHANNEL, number = 12), cmd("mets la chaîne 12"))
        assertEquals(AskAiAction(AskAiActionKind.TUNE_CHANNEL, target = "espn"), cmd("switch to channel ESPN"))
        assertNull("out of range goes to the assistant", cmd("channel 1234567"))
        // Sections still win: "open live channels" is the Live section, not a channel called "s".
        assertEquals(AskAiActionKind.OPEN_SECTION, cmd("open live tv")?.kind)
    }

    // ------------------------------------------------------------ rules

    @Test
    fun overThePlayerPlaybackActionsRunAndOthersSaySo() {
        val pause = AskAiAction(AskAiActionKind.PAUSE)
        assertEquals(AskAiActionOutcome.READY, AskAiActionCheck.decide(pause, true, false, playing = true, runnable = AskAiActionCheck.PLAYER_ACTIONS))
        assertEquals(AskAiActionOutcome.NEEDS_PLAYBACK, AskAiActionCheck.decide(pause, true, false))
        val engine = AskAiAction(AskAiActionKind.SWITCH_ENGINE, engine = AskAiEngineChoice.MPV)
        assertEquals("never asks first for what it cannot run", AskAiActionOutcome.UNAVAILABLE,
            AskAiActionCheck.decide(engine, true, false, playing = true, runnable = AskAiActionCheck.PLAYER_ACTIONS))
        assertEquals(AskAiActionOutcome.UNAVAILABLE, AskAiActionCheck.decide(AskAiAction(AskAiActionKind.CHANNEL_UP), false, false, playing = true, runnable = AskAiActionCheck.PLAYER_ACTIONS))
    }

    @Test
    fun overThePlayerACommandBeatsATitleOfTheSameName() = runTest {
        val engine = FakeEngine(caps = setOf("appControl"))
        val s = AskAiSession(engine, FakeCatalog(library = listOf(movie("Pause", 7))), FakeSubscription())
        val a = s.ask("pause", scope, online = true, place = AskAiPlace.PLAYER)
        assertEquals(AskAiAnswer.Action(AskAiAction(AskAiActionKind.PAUSE), AskAiActionOutcome.READY), a)
        assertTrue("the screen keeps the title first", s.ask("pause", scope, online = true) is AskAiAnswer.TitleMatches)
        assertTrue(engine.interpreted.isEmpty())
    }

    @Test
    fun aChannelNamedIsOfferedAsCardsNeverTunedBlind() = runTest {
        val engine = FakeEngine(caps = setOf("appControl"))
        val s = AskAiSession(engine, FakeCatalog(library = listOf(channel("ESPN", 5), channel("ESPN 2", 6))), FakeSubscription())
        val a = s.ask("channel ESPN", scope, online = true, place = AskAiPlace.PLAYER)
        assertTrue(a is AskAiAnswer.Channels)
        assertTrue(a.cards.isNotEmpty())
        val none = s.ask("channel Nothing Like This", scope, online = true, place = AskAiPlace.PLAYER)
        assertTrue(none is AskAiAnswer.NothingFound)
    }

    // ------------------------------------------------------------ actions on the engine

    private class Hooks {
        val zaps = mutableListOf<Int>()
        val tuned = mutableListOf<Int>()
    }

    private fun engine(playing: Boolean = true, live: Boolean = false, volume: Int = 60, position: Long = 600_000L,
                       audio: List<TrackOption> = emptyList(), subs: List<TrackOption> = emptyList(), nav: NavState = NavState(false, false)): PlaybackEngine {
        val e = mockk<PlaybackEngine>(relaxed = true)
        every { e.isPlaying } returns MutableStateFlow(playing)
        every { e.isLiveContent } returns live
        every { e.volume } returns MutableStateFlow(volume)
        every { e.position } returns MutableStateFlow(position)
        every { e.audioTracks() } returns audio
        every { e.textTracks() } returns subs
        every { e.nav } returns MutableStateFlow(nav)
        return e
    }

    private fun control(e: PlaybackEngine, hooks: Hooks = Hooks(), canZap: Boolean = true, canTune: Boolean = true) = AskAiPlayerControl(
        engine = { e },
        channels = {
            AskAiChannelHooks(
                zap = if (canZap) { d -> hooks.zaps += d } else null,
                tuneByNumber = if (canTune) { n -> hooks.tuned += n; n == 205 } else null,
            )
        },
    )

    @Test
    fun pauseAndPlayNeverInvert() = runTest {
        val paused = engine(playing = false)
        assertTrue(control(paused).run(AskAiAction(AskAiActionKind.PAUSE)))
        verify(exactly = 0) { paused.togglePlayPause() }
        assertTrue(control(paused).run(AskAiAction(AskAiActionKind.PLAY)))
        verify(exactly = 1) { paused.togglePlayPause() }
        val playing = engine(playing = true)
        control(playing).run(AskAiAction(AskAiActionKind.PLAY))
        verify(exactly = 0) { playing.togglePlayPause() }
    }

    @Test
    fun seekingOnlyOnFilmsAndSeries() = runTest {
        val film = engine(position = 600_000L)
        assertTrue(control(film).run(AskAiAction(AskAiActionKind.SEEK_RELATIVE, seconds = -30)))
        verify { film.seekBy(-30_000L) }
        assertTrue(control(film).run(AskAiAction(AskAiActionKind.SEEK_TO, position = 60)))
        verify { film.seekBy(60_000L - 600_000L) }
        assertTrue(control(film).run(AskAiAction(AskAiActionKind.RESTART)))
        verify { film.seekBy(-600_000L) }
        val live = engine(live = true)
        assertFalse(control(live).run(AskAiAction(AskAiActionKind.SEEK_RELATIVE, seconds = 30)))
        verify(exactly = 0) { live.seekBy(any()) }
    }

    @Test
    fun tracksByLanguage() = runTest {
        val e = engine(
            audio = listOf(TrackOption("English", 1, selected = true, lang = "eng"), TrackOption("Español", 2, selected = false, lang = "spa")),
            subs = listOf(TrackOption("French", 3, selected = false, lang = "fr")),
        )
        assertTrue(control(e).run(AskAiAction(AskAiActionKind.SET_AUDIO_LANGUAGE, language = "es")))
        verify { e.selectAudio(2) }
        assertTrue(control(e).run(AskAiAction(AskAiActionKind.SET_AUDIO_LANGUAGE, language = "en")))
        verify(exactly = 0) { e.selectAudio(1) } // already playing in English
        assertTrue(control(e).run(AskAiAction(AskAiActionKind.SET_SUBTITLES, language = "fr")))
        verify { e.selectSubtitle(3) }
        assertFalse("no German track: says so", control(e).run(AskAiAction(AskAiActionKind.SET_SUBTITLES, language = "de")))
        assertTrue(control(e).run(AskAiAction(AskAiActionKind.SET_SUBTITLES, language = AskAiActionCheck.OFF)))
        verify { e.disableSubtitles() }
    }

    @Test
    fun muteIsNeverToggledTheWrongWay() = runTest {
        val loud = engine(volume = 60)
        control(loud).run(AskAiAction(AskAiActionKind.VOLUME, volume = AskAiVolume.UNMUTE))
        verify(exactly = 0) { loud.toggleMute() }
        control(loud).run(AskAiAction(AskAiActionKind.VOLUME, volume = AskAiVolume.MUTE))
        verify(exactly = 1) { loud.toggleMute() }
        control(loud).run(AskAiAction(AskAiActionKind.VOLUME, volume = AskAiVolume.UP))
        verify { loud.adjustVolumeByUser(AskAiPlayerControl.VOLUME_STEP) }
    }

    @Test
    fun channelsMoveLikeTheRemote() = runTest {
        val hooks = Hooks()
        val e = engine(live = true)
        assertTrue(control(e, hooks).run(AskAiAction(AskAiActionKind.CHANNEL_UP)))
        assertTrue(control(e, hooks).run(AskAiAction(AskAiActionKind.CHANNEL_DOWN)))
        assertEquals("CH+ is +1 (the next channel), as the remote's CH+ key", listOf(1, -1), hooks.zaps)
        assertTrue(control(e, hooks).run(AskAiAction(AskAiActionKind.TUNE_CHANNEL, number = 205)))
        assertFalse(control(e, hooks).run(AskAiAction(AskAiActionKind.TUNE_CHANNEL, number = 999)))
        assertFalse("no CH+/- where the remote has none (a film)", control(engine(), Hooks(), canZap = false).run(AskAiAction(AskAiActionKind.CHANNEL_UP)))
    }

    @Test
    fun episodesOnlyWhenThereIsOne() = runTest {
        val e = engine(nav = NavState(hasPrev = false, hasNext = true))
        assertTrue(control(e).run(AskAiAction(AskAiActionKind.NEXT_EPISODE)))
        assertFalse(control(e).run(AskAiAction(AskAiActionKind.PREVIOUS_EPISODE)))
        verify(exactly = 0) { e.previous() }
    }

    // ------------------------------------------------------------ indicators and ducking

    @Test
    fun theThreeIndicators() {
        assertEquals(AskAiOverlayPhase.LISTENING, askAiOverlayPhase(AskAiHearing.Listening(), AskAiStatus.Ready, speaking = false))
        assertEquals(AskAiOverlayPhase.PROCESSING, askAiOverlayPhase(AskAiHearing.Finishing, AskAiStatus.Ready, speaking = false))
        assertEquals(AskAiOverlayPhase.PROCESSING, askAiOverlayPhase(AskAiHearing.Idle, AskAiStatus.Thinking, speaking = false))
        assertEquals(AskAiOverlayPhase.RESPONDING, askAiOverlayPhase(AskAiHearing.Idle, AskAiStatus.Answered(AskAiAnswer.NothingFound()), speaking = true))
        assertEquals(AskAiOverlayPhase.READY, askAiOverlayPhase(AskAiHearing.Idle, AskAiStatus.Ready, speaking = false))
    }

    @Test
    fun quieterOnlyWhileListeningOrSpeaking() {
        assertTrue(askAiOverlayDucks(AskAiHearing.Listening(), speaking = false))
        assertTrue(askAiOverlayDucks(AskAiHearing.Finishing, speaking = false))
        assertTrue(askAiOverlayDucks(AskAiHearing.Idle, speaking = true))
        assertFalse("actions run at the normal level", askAiOverlayDucks(AskAiHearing.Idle, speaking = false))
        assertFalse(askAiOverlayDucks(AskAiHearing.Heard("pause"), speaking = false))
    }

    @Test
    fun recognizerErrorsMapToWhatTheCustomerCanDo() {
        assertEquals(AskAiHearingProblem.NOTHING_HEARD, AskAiSpeechInput.problemOf(android.speech.SpeechRecognizer.ERROR_NO_MATCH))
        assertEquals(AskAiHearingProblem.NO_PERMISSION, AskAiSpeechInput.problemOf(android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS))
        assertEquals(AskAiHearingProblem.NETWORK, AskAiSpeechInput.problemOf(android.speech.SpeechRecognizer.ERROR_NETWORK))
        assertEquals(AskAiHearingProblem.NO_MICROPHONE, AskAiSpeechInput.problemOf(android.speech.SpeechRecognizer.ERROR_AUDIO))
    }
}
