package tv.own.owntv.features.askai

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.askai.auth.AskAiWire

/** Ask AI 2.0 Phase 1: plain commands, action rules, follow-up context and the service's action intent. */
class AskAiAppActionsTest {
    private val scope = AskAiScope(1, isKids = false, hasMovies = true, hasSeries = true, hasLive = true)
    private val kids = scope.copy(isKids = true)

    private fun cmd(text: String) = AskAiCommandRouter.parse(text)

    // ------------------------------------------------------------ plain commands

    @Test
    fun englishCommands() {
        assertEquals(AskAiActionKind.PAUSE, cmd("Pause")?.kind)
        assertEquals(AskAiActionKind.PAUSE, cmd("please pause the movie")?.kind)
        assertEquals(AskAiActionKind.PLAY, cmd("resume")?.kind)
        assertEquals(AskAiActionKind.STOP, cmd("stop")?.kind)
        assertEquals(AskAiActionKind.RESTART, cmd("start over")?.kind)
        assertEquals(AskAiActionKind.NEXT_EPISODE, cmd("next episode")?.kind)
        assertEquals(AskAiActionKind.PREVIOUS_EPISODE, cmd("previous episode")?.kind)
        assertEquals(AskAiAction(AskAiActionKind.SEEK_RELATIVE, seconds = -30), cmd("go back 30 seconds"))
        assertEquals(AskAiAction(AskAiActionKind.SEEK_RELATIVE, seconds = 120), cmd("skip ahead two minutes"))
        assertEquals(AskAiAction(AskAiActionKind.SET_SUBTITLES, language = "off"), cmd("turn off subtitles"))
        assertEquals(AskAiAction(AskAiActionKind.SET_SUBTITLES, language = "es"), cmd("Spanish subtitles"))
        assertEquals(AskAiAction(AskAiActionKind.SET_AUDIO_LANGUAGE, language = "fr"), cmd("switch the audio to French"))
        assertEquals(AskAiAction(AskAiActionKind.VOLUME, volume = AskAiVolume.MUTE), cmd("mute"))
        assertEquals(AskAiAction(AskAiActionKind.VOLUME, volume = AskAiVolume.UP), cmd("turn it up"))
        assertEquals(AskAiAction(AskAiActionKind.OPEN_SECTION, section = AskAiSection.SPORTS), cmd("open sports"))
        assertEquals(AskAiAction(AskAiActionKind.OPEN_SECTION, section = AskAiSection.GUIDE), cmd("Go to the TV guide"))
        assertEquals(AskAiAction(AskAiActionKind.OPEN_SECTION, section = AskAiSection.LIVE), cmd("take me to live TV"))
        assertEquals(AskAiAction(AskAiActionKind.SLEEP_TIMER, minutes = 45), cmd("stop playing in 45 minutes"))
        assertEquals(AskAiAction(AskAiActionKind.SLEEP_TIMER, minutes = 60), cmd("turn off in an hour"))
        assertEquals(AskAiAction(AskAiActionKind.SLEEP_TIMER, minutes = 30), cmd("set a sleep timer for half an hour"))
        assertEquals(AskAiAction(AskAiActionKind.SLEEP_TIMER, minutes = 0), cmd("cancel the sleep timer"))
        assertEquals(AskAiActionKind.CONTINUE_WATCHING, cmd("continue watching")?.kind)
        assertEquals(AskAiActionKind.RUN_DIAGNOSTICS, cmd("run a speed test")?.kind)
        for (q in listOf("check my device", "run diagnostics", "Run a full device check", "what's wrong with my TV?", "revisa mi dispositivo", "ejecuta un diagnóstico", "vérifie mon appareil")) {
            assertEquals(q, AskAiActionKind.CHECK_DEVICE, cmd(q)?.kind)
        }
        for (q in listOf("what's wrong with my subscription", "check my favorites", "test my connection")) assertTrue(q, cmd(q)?.kind != AskAiActionKind.CHECK_DEVICE)
        assertEquals(AskAiActionKind.GO_BACK, cmd("go back")?.kind)
    }

    @Test
    fun spanishCommands() {
        assertEquals(AskAiActionKind.PAUSE, cmd("Pausa")?.kind)
        assertEquals(AskAiAction(AskAiActionKind.SEEK_RELATIVE, seconds = -30), cmd("regresa 30 segundos"))
        assertEquals(AskAiAction(AskAiActionKind.SET_SUBTITLES, language = "off"), cmd("quita los subtítulos"))
        assertEquals(AskAiAction(AskAiActionKind.SET_SUBTITLES, language = "en"), cmd("pon subtítulos en inglés"))
        assertEquals(AskAiAction(AskAiActionKind.SET_AUDIO_LANGUAGE, language = "es"), cmd("cambia el audio a español"))
        assertEquals(AskAiAction(AskAiActionKind.OPEN_SECTION, section = AskAiSection.SPORTS), cmd("Abre deportes"))
        assertEquals(AskAiAction(AskAiActionKind.OPEN_SECTION, section = AskAiSection.GUIDE), cmd("ve a la guía"))
        assertEquals(AskAiAction(AskAiActionKind.VOLUME, volume = AskAiVolume.UP), cmd("sube el volumen"))
        assertEquals(AskAiActionKind.NEXT_EPISODE, cmd("siguiente episodio")?.kind)
        assertEquals(AskAiAction(AskAiActionKind.SLEEP_TIMER, minutes = 45), cmd("apaga en 45 minutos"))
        assertEquals(AskAiActionKind.CONTINUE_WATCHING, cmd("sigue viendo")?.kind)
    }

    @Test
    fun frenchCommands() {
        assertEquals(AskAiActionKind.PAUSE, cmd("Mets en pause")?.kind)
        assertEquals(AskAiAction(AskAiActionKind.SEEK_RELATIVE, seconds = -30), cmd("recule de 30 secondes"))
        assertEquals(AskAiAction(AskAiActionKind.SET_SUBTITLES, language = "off"), cmd("enlève les sous-titres"))
        assertEquals(AskAiAction(AskAiActionKind.SET_SUBTITLES, language = "fr"), cmd("sous-titres en français"))
        assertEquals(AskAiAction(AskAiActionKind.SET_AUDIO_LANGUAGE, language = "en"), cmd("mets l'audio en anglais"))
        assertEquals(AskAiAction(AskAiActionKind.OPEN_SECTION, section = AskAiSection.SPORTS), cmd("ouvre les sports"))
        assertEquals(AskAiAction(AskAiActionKind.VOLUME, volume = AskAiVolume.MUTE), cmd("coupe le son"))
        assertEquals(AskAiActionKind.NEXT_EPISODE, cmd("épisode suivant")?.kind)
        assertEquals(AskAiAction(AskAiActionKind.SLEEP_TIMER, minutes = 30), cmd("arrête dans 30 minutes"))
    }

    @Test
    fun questionsAndRequestsAreNotCommands() {
        listOf(
            "find me a funny movie",
            "is the Lakers game on tonight",
            "when does my subscription end",
            "my video keeps buffering",
            "what should I watch after Breaking Bad",
            "stop making scary movies",
            "open the pod bay doors",
            "play Inception",
            "go back to the future",
            "skip ahead 99 hours",
            "pon una película de acción",
            "un film d'horreur",
            "",
        ).forEach { assertNull(it, cmd(it)) }
        assertNull("long text goes to the assistant", cmd("pause " + "x".repeat(80)))
    }

    // ------------------------------------------------------------ rules

    @Test
    fun theRulesDecideWhatRuns() {
        val sports = AskAiAction(AskAiActionKind.OPEN_SECTION, section = AskAiSection.SPORTS)
        assertEquals(AskAiActionOutcome.READY, AskAiActionCheck.decide(sports, appControl = true, kidsProfile = false))
        assertEquals("brand switch off", AskAiActionOutcome.UNAVAILABLE, AskAiActionCheck.decide(sports, appControl = false, kidsProfile = false))
        val pause = AskAiAction(AskAiActionKind.PAUSE)
        assertEquals(AskAiActionOutcome.NEEDS_PLAYBACK, AskAiActionCheck.decide(pause, true, false))
        val all = AskAiActionKind.entries.toSet()
        assertEquals(AskAiActionOutcome.READY, AskAiActionCheck.decide(pause, true, false, playing = true, runnable = all))
        assertEquals(AskAiActionOutcome.CONFIRM, AskAiActionCheck.decide(AskAiAction(AskAiActionKind.STOP), true, false, playing = true, runnable = all))
        assertEquals(AskAiActionOutcome.CONFIRM, AskAiActionCheck.decide(AskAiAction(AskAiActionKind.SLEEP_TIMER, minutes = 30), true, false, runnable = all))
        assertEquals("cancelling a timer asks nothing", AskAiActionOutcome.READY, AskAiActionCheck.decide(AskAiAction(AskAiActionKind.SLEEP_TIMER, minutes = 0), true, false, runnable = all))
        assertEquals(AskAiActionOutcome.CONFIRM, AskAiActionCheck.decide(AskAiAction(AskAiActionKind.MULTISCREEN_CLEAR), true, false, runnable = all))
        assertEquals("never asks first for what this screen cannot do", AskAiActionOutcome.UNAVAILABLE,
            AskAiActionCheck.decide(AskAiAction(AskAiActionKind.SLEEP_TIMER, minutes = 30), true, false))
    }

    @Test
    fun kidsCannotOpenSettingsChangeThePlayerOrRunDiagnostics() {
        val settings = AskAiAction(AskAiActionKind.OPEN_SECTION, section = AskAiSection.SETTINGS)
        assertEquals(AskAiActionOutcome.NOT_ALLOWED, AskAiActionCheck.decide(settings, true, kidsProfile = true))
        assertEquals(AskAiActionOutcome.NOT_ALLOWED, AskAiActionCheck.decide(AskAiAction(AskAiActionKind.RUN_DIAGNOSTICS), true, true))
        assertEquals(AskAiActionOutcome.NOT_ALLOWED, AskAiActionCheck.decide(AskAiAction(AskAiActionKind.SWITCH_ENGINE, engine = AskAiEngineChoice.MPV), true, true, playing = true))
        assertEquals(AskAiActionOutcome.READY, AskAiActionCheck.decide(AskAiAction(AskAiActionKind.OPEN_SECTION, section = AskAiSection.MOVIES), true, true))
    }

    @Test
    fun incompleteOrOutOfRangeActionsAreNeverValid() {
        assertFalse(AskAiActionCheck.valid(AskAiAction(AskAiActionKind.OPEN_SECTION)))
        assertFalse(AskAiActionCheck.valid(AskAiAction(AskAiActionKind.SEEK_RELATIVE, seconds = 0)))
        assertFalse(AskAiActionCheck.valid(AskAiAction(AskAiActionKind.SEEK_RELATIVE, seconds = 9_000)))
        assertFalse(AskAiActionCheck.valid(AskAiAction(AskAiActionKind.SET_AUDIO_LANGUAGE, language = "off")))
        assertFalse(AskAiActionCheck.valid(AskAiAction(AskAiActionKind.SET_SPEED, speed = 3f)))
        assertFalse(AskAiActionCheck.valid(AskAiAction(AskAiActionKind.MULTISCREEN_REMOVE, tile = 5)))
        assertFalse(AskAiActionCheck.valid(AskAiAction(AskAiActionKind.SLEEP_TIMER, minutes = 600)))
        assertTrue(AskAiActionCheck.valid(AskAiAction(AskAiActionKind.SET_SUBTITLES, language = "off")))
    }

    // ------------------------------------------------------------ the service's action intent

    @Test
    fun theServiceActionIntentIsCheckedAgainOnTheDevice() {
        val ok = AskAiWire.intentOf(JSONObject("""{"kind":"action","action":"open_section","section":"sports"}"""))
        assertEquals(AskAiIntent.Action(AskAiAction(AskAiActionKind.OPEN_SECTION, section = AskAiSection.SPORTS)), ok)
        val seek = AskAiWire.intentOf(JSONObject("""{"kind":"action","action":"seek_relative","seconds":-30,"section":null}"""))
        assertEquals(AskAiIntent.Action(AskAiAction(AskAiActionKind.SEEK_RELATIVE, seconds = -30)), seek)
        val speed = AskAiWire.intentOf(JSONObject("""{"kind":"action","action":"set_speed","speed":1.5}"""))
        assertEquals(1.5f, (speed as AskAiIntent.Action).action.speed)
        listOf(
            """{"kind":"action","action":"format_disk"}""",
            """{"kind":"action","action":"open_section","section":"admin"}""",
            """{"kind":"action","action":"seek_relative","seconds":99999}""",
            """{"kind":"action","action":"volume","volume":"max"}""",
        ).forEach {
            assertEquals(it, AskAiIntent.Unsupported(UnsupportedReason.UNCLEAR), AskAiWire.intentOf(JSONObject(it)))
        }
    }

    // ------------------------------------------------------------ session

    @Test
    fun aPlainCommandNeedsNoAssistantCall() = runTest {
        val engine = FakeEngine(caps = setOf("appControl"))
        val a = AskAiSession(engine, FakeCatalog(), FakeSubscription()).ask("open sports", scope, online = true)
        assertEquals(AskAiAnswer.Action(AskAiAction(AskAiActionKind.OPEN_SECTION, section = AskAiSection.SPORTS), AskAiActionOutcome.READY), a)
        assertTrue(engine.interpreted.isEmpty())
    }

    @Test
    fun aCommandWithAppControlOffSaysSoAndRunsNothing() = runTest {
        val a = AskAiSession(FakeEngine(), FakeCatalog(), FakeSubscription()).ask("pausa", scope, online = true)
        assertEquals(AskAiActionOutcome.UNAVAILABLE, (a as AskAiAnswer.Action).outcome)
    }

    @Test
    fun anExactTitleWinsOverACommand() = runTest {
        val engine = FakeEngine(caps = setOf("appControl"))
        val a = AskAiSession(engine, FakeCatalog(library = listOf(movie("Stop", 7))), FakeSubscription()).ask("stop", scope, online = true)
        assertTrue(a is AskAiAnswer.TitleMatches)
    }

    @Test
    fun theAssistantsActionFollowsTheSameRules() = runTest {
        val settings = AskAiAction(AskAiActionKind.OPEN_SECTION, section = AskAiSection.SETTINGS)
        val engine = FakeEngine(intent = AskAiIntent.Action(settings))
        val s = AskAiSession(engine, FakeCatalog(), FakeSubscription())
        assertEquals(AskAiActionOutcome.NOT_ALLOWED, (s.ask("could you take me where I change things", kids, true) as AskAiAnswer.Action).outcome)
        engine.intent = AskAiIntent.Action(settings, available = false)
        assertEquals(AskAiActionOutcome.UNAVAILABLE, (s.ask("could you take me where I change things", scope, true) as AskAiAnswer.Action).outcome)
    }

    // ------------------------------------------------------------ follow-up context

    @Test
    fun contextKeepsTheLastFourTurnsWithinSixHundredCharacters() {
        val turns = listOf(
            AskAiTurn(AskAiRole.USER, text = "first question"),
            AskAiTurn(AskAiRole.ASSISTANT, answer = AskAiAnswer.Picks(null, listOf(movie("Heat", 1, year = 1995), movie("Ronin", 2)))),
            AskAiTurn(AskAiRole.USER, text = "y".repeat(500)),
            AskAiTurn(AskAiRole.ASSISTANT, answer = AskAiAnswer.Sports(null)),
            AskAiTurn(AskAiRole.USER, moreLike = "Heat"),
            AskAiTurn(AskAiRole.ASSISTANT, answer = AskAiAnswer.Picks(null, listOf(movie("Collateral", 3)))),
        )
        val ctx = AskAiContext.of(turns)
        assertTrue(ctx.size <= AskAiContext.MAX_TURNS)
        assertTrue(ctx.sumOf { it.text.length } <= AskAiContext.MAX_CHARS)
        assertEquals("showed: Collateral", ctx.last().text)
        assertEquals("more like Heat", ctx[ctx.size - 2].text)
        assertFalse(ctx.last().user)
        val two = AskAiContext.of(turns.take(2))
        assertEquals(listOf("first question", "showed: Heat (1995); Ronin"), two.map { it.text })
    }
}
