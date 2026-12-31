package tv.own.owntv.features.askai

import java.text.Normalizer
import java.util.Locale

/**
 * Ask AI 2.0 app control (roadmap §4, contract §5.1). The assistant never sends commands: it names one action from
 * this closed list, with checked parameters, and the app decides whether and how to run it. Plain commands ("pause",
 * "subtitles off", "abre deportes") are recognised on the device by [AskAiCommandRouter] with no assistant call.
 */
enum class AskAiActionKind(
    val wire: String,
    /** Needs something playing on screen (wired with the in-player Ask AI in Phase 3). */
    val needsPlayback: Boolean = false,
    /** Asks "Do it?" first: it stops playback, changes a saved choice or sets something for later. */
    val confirm: Boolean = false,
    /** Allowed on Kids profiles. */
    val kids: Boolean = true,
) {
    OPEN_SECTION("open_section"),
    GO_BACK("go_back"),
    PLAY("play", needsPlayback = true),
    PAUSE("pause", needsPlayback = true),
    SEEK_RELATIVE("seek_relative", needsPlayback = true),
    SEEK_TO("seek_to", needsPlayback = true),
    RESTART("restart", needsPlayback = true),
    NEXT_EPISODE("next_episode", needsPlayback = true),
    PREVIOUS_EPISODE("previous_episode", needsPlayback = true),
    STOP("stop", needsPlayback = true, confirm = true),
    CONTINUE_WATCHING("continue_watching"),
    SET_AUDIO_LANGUAGE("set_audio_language", needsPlayback = true),
    SET_SUBTITLES("set_subtitles", needsPlayback = true),
    SWITCH_ENGINE("switch_engine", needsPlayback = true, confirm = true, kids = false),
    SET_SPEED("set_speed", needsPlayback = true),
    VOLUME("volume", needsPlayback = true),
    PLAY_VERSION("play_version", needsPlayback = true, confirm = true),
    MULTISCREEN_OPEN("multiscreen_open"),
    MULTISCREEN_ADD("multiscreen_add"),
    MULTISCREEN_REMOVE("multiscreen_remove"),
    MULTISCREEN_CLEAR("multiscreen_clear", confirm = true),
    SLEEP_TIMER("sleep_timer", confirm = true),
    RUN_DIAGNOSTICS("run_diagnostics", kids = false),
    /** The device check in the answer panel. Recognised on the device only ([AskAiViewModel.checkDevice]). */
    CHECK_DEVICE("check_device", kids = false),
    /** Reads the latest brand announcement. Recognised on the device only. */
    READ_ANNOUNCEMENT("read_announcement", kids = false),
    /** Same as the remote's CH+ (the next channel in the current list), Live TV only. */
    CHANNEL_UP("channel_up", needsPlayback = true),
    CHANNEL_DOWN("channel_down", needsPlayback = true),
    /** By number (as the remote's digits); a channel named instead is shown as cards to pick from, never tuned blind. */
    TUNE_CHANNEL("tune_channel", needsPlayback = true),
    ;

    companion object {
        fun ofWire(s: String?): AskAiActionKind? = entries.firstOrNull { it.wire == s }
    }
}

enum class AskAiSection(val wire: String) {
    HOME("home"), LIVE("live"), GUIDE("guide"), MOVIES("movies"), SERIES("series"), SPORTS("sports"),
    MULTISCREEN("multiscreen"), FAVORITES("favorites"), SEARCH("search"), DOWNLOADS("downloads"), SETTINGS("settings"),
    ASK_AI("ask_ai");

    companion object {
        fun ofWire(s: String?): AskAiSection? = entries.firstOrNull { it.wire == s }
    }
}

enum class AskAiEngineChoice { MPV, EXO }
enum class AskAiQuality { HD, UHD, DOLBY_VISION }
enum class AskAiVolume { UP, DOWN, MUTE, UNMUTE }

/** One validated action. Only the parameters of [kind] are set ([AskAiActionCheck.valid] says whether they are complete). */
data class AskAiAction(
    val kind: AskAiActionKind,
    val section: AskAiSection? = null,
    /** Seek by, in seconds (negative = back). */
    val seconds: Int? = null,
    /** Seek to, in seconds from the start. */
    val position: Int? = null,
    /** ISO 639-1 code; "off" turns subtitles off. */
    val language: String? = null,
    val engine: AskAiEngineChoice? = null,
    val quality: AskAiQuality? = null,
    val volume: AskAiVolume? = null,
    val speed: Float? = null,
    /** Sleep timer minutes; 0 cancels. */
    val minutes: Int? = null,
    /** Multiscreen channel or continue-watching title. */
    val target: String? = null,
    val tile: Int? = null,
    /** Channel number for [AskAiActionKind.TUNE_CHANNEL]. */
    val number: Int? = null,
) {
    /** Confirmation applies to setting a sleep timer, not to cancelling one. */
    val needsConfirmation: Boolean get() = kind.confirm && !(kind == AskAiActionKind.SLEEP_TIMER && minutes == 0)
}

/** What happened to an action. */
enum class AskAiActionOutcome {
    /** Checked and handed to the app; [DONE] once the app ran it. */
    READY,
    DONE,
    /** Waiting for the customer's OK. */
    CONFIRM,
    CANCELLED,
    /** Not on this profile (Kids) or not allowed from here. */
    NOT_ALLOWED,
    /** Needs something playing. */
    NEEDS_PLAYBACK,
    /** The brand has app control switched off, or this app version cannot do it yet. */
    UNAVAILABLE,
    /** The video playing does not offer it (no track in that language). */
    NOT_OFFERED,
}

object AskAiActionCheck {
    private val LANGUAGE = Regex("^[a-z]{2}$")

    /** Every parameter the action needs is present and in range (the same rules as the service, contract §5.1). */
    fun valid(a: AskAiAction): Boolean = when (a.kind) {
        AskAiActionKind.OPEN_SECTION -> a.section != null
        AskAiActionKind.SEEK_RELATIVE -> a.seconds != null && a.seconds != 0 && a.seconds in -MAX_SEEK..MAX_SEEK
        AskAiActionKind.SEEK_TO -> a.position != null && a.position in 0..MAX_POSITION
        AskAiActionKind.SET_AUDIO_LANGUAGE -> a.language != null && LANGUAGE.matches(a.language)
        AskAiActionKind.SET_SUBTITLES -> a.language != null && (a.language == OFF || LANGUAGE.matches(a.language))
        AskAiActionKind.SET_SPEED -> a.speed != null && a.speed in MIN_SPEED..MAX_SPEED
        AskAiActionKind.VOLUME -> a.volume != null
        AskAiActionKind.PLAY_VERSION -> a.quality != null
        AskAiActionKind.MULTISCREEN_ADD -> !a.target.isNullOrBlank()
        AskAiActionKind.MULTISCREEN_REMOVE -> a.tile != null && a.tile in 1..MAX_TILES
        AskAiActionKind.SLEEP_TIMER -> a.minutes != null && a.minutes in 0..MAX_SLEEP
        AskAiActionKind.TUNE_CHANNEL -> (a.number != null && a.number in 1..MAX_CHANNEL) || !a.target.isNullOrBlank()
        else -> true
    }

    /**
     * Whether an action may run here: the brand's switch, the profile, and (until the in-player Ask AI exists) the
     * absence of playback on the Ask AI screen. Returns [AskAiActionOutcome.READY] or [AskAiActionOutcome.CONFIRM] when it may.
     */
    fun decide(
        a: AskAiAction,
        appControl: Boolean,
        kidsProfile: Boolean,
        playing: Boolean = false,
        runnable: Set<AskAiActionKind> = SCREEN_ACTIONS,
    ): AskAiActionOutcome = when {
        !appControl || !valid(a) -> AskAiActionOutcome.UNAVAILABLE
        kidsProfile && (!a.kind.kids || a.section == AskAiSection.SETTINGS) -> AskAiActionOutcome.NOT_ALLOWED
        a.kind.needsPlayback && !playing -> AskAiActionOutcome.NEEDS_PLAYBACK
        // Never ask "Do it?" for something this screen cannot do (found on the onn: the sleep timer asked first).
        a.kind !in runnable -> AskAiActionOutcome.UNAVAILABLE
        a.needsConfirmation -> AskAiActionOutcome.CONFIRM
        else -> AskAiActionOutcome.READY
    }

    /**
     * What the Ask AI screen can run in Phase 1 (the shell's dispatcher). Playback actions arrive with the in-player
     * Ask AI (Phase 3); Multiscreen tiles and the sleep timer when the app has them.
     */
    val SCREEN_ACTIONS: Set<AskAiActionKind> = setOf(
        AskAiActionKind.OPEN_SECTION, AskAiActionKind.GO_BACK, AskAiActionKind.CONTINUE_WATCHING,
        AskAiActionKind.MULTISCREEN_OPEN, AskAiActionKind.RUN_DIAGNOSTICS,
    )

    /**
     * What the in-player Ask AI can run (Phase 3): transport, tracks, volume and channels on what is playing, plus the
     * diagnostics. Engine switches, versions, Multiscreen and the sleep timer stay on their own screens for now.
     */
    val PLAYER_ACTIONS: Set<AskAiActionKind> = setOf(
        AskAiActionKind.PLAY, AskAiActionKind.PAUSE, AskAiActionKind.SEEK_RELATIVE, AskAiActionKind.SEEK_TO,
        AskAiActionKind.RESTART, AskAiActionKind.NEXT_EPISODE, AskAiActionKind.PREVIOUS_EPISODE,
        AskAiActionKind.SET_AUDIO_LANGUAGE, AskAiActionKind.SET_SUBTITLES, AskAiActionKind.VOLUME,
        AskAiActionKind.CHANNEL_UP, AskAiActionKind.CHANNEL_DOWN, AskAiActionKind.TUNE_CHANNEL,
    )

    const val MAX_CHANNEL = 99_999
    const val OFF = "off"
    const val TARGET_CHARS = 80
    const val MAX_SEEK = 7_200
    const val MAX_POSITION = 86_400
    const val MAX_SLEEP = 480
    const val MAX_TILES = 4
    const val MIN_SPEED = 0.5f
    const val MAX_SPEED = 2f
}

/**
 * Plain commands in English, Spanish and French, recognised without the assistant (roadmap §2 "local first"). Only
 * short, complete commands match; anything else goes to the assistant as before. Exact titles are matched before this
 * (a film called "Stop" still plays).
 */
object AskAiCommandRouter {
    private const val MAX_CHARS = 60

    private val POLITE_START = Regex(
        "^(please|can you|could you|would you|hey|ok|por favor|puedes|podrias|oye|s il te plait|s il vous plait|peux tu|pouvez vous|tu peux)\\s+",
    )
    private val POLITE_END = Regex("\\s+(please|por favor|s il te plait|s il vous plait|now|ahora|maintenant)$")

    private val LANGUAGES = mapOf(
        "english" to "en", "ingles" to "en", "anglais" to "en",
        "spanish" to "es", "espanol" to "es", "espagnol" to "es", "castellano" to "es",
        "french" to "fr", "frances" to "fr", "francais" to "fr",
        "portuguese" to "pt", "portugues" to "pt", "portugais" to "pt",
        "german" to "de", "aleman" to "de", "allemand" to "de",
        "italian" to "it", "italiano" to "it", "italien" to "it",
        "arabic" to "ar", "arabe" to "ar",
    )
    private val LANG = LANGUAGES.keys.joinToString("|")

    private val SECTIONS = linkedMapOf(
        "tv guide|program guide|guide|epg|guia de television|guia de tv|guia de programacion|guia|guide tv|guide des programmes" to AskAiSection.GUIDE,
        "live tv|live channels|live|channels|tv en vivo|en vivo|canales|tv en direct|direct|chaines" to AskAiSection.LIVE,
        "home|home screen|inicio|accueil" to AskAiSection.HOME,
        "movies|films|peliculas" to AskAiSection.MOVIES,
        "series|shows|tv shows" to AskAiSection.SERIES,
        "sports|sport|deportes" to AskAiSection.SPORTS,
        "multiscreen|multi screen|multiview|multipantalla|multi pantalla|multi ecran|multiecran" to AskAiSection.MULTISCREEN,
        "favorites|favourites|favoritos|favoris" to AskAiSection.FAVORITES,
        "search|buscar|busqueda|recherche" to AskAiSection.SEARCH,
        "downloads|descargas|telechargements" to AskAiSection.DOWNLOADS,
        "settings|ajustes|configuracion|parametres|reglages" to AskAiSection.SETTINGS,
    )
    private val SECTION_WORDS = SECTIONS.keys.joinToString("|")

    private val NUMBERS = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "un" to 1, "una" to 1, "uno" to 1, "une" to 1,
        "two" to 2, "dos" to 2, "deux" to 2, "three" to 3, "tres" to 3, "trois" to 3, "four" to 4, "cuatro" to 4, "quatre" to 4,
        "five" to 5, "cinco" to 5, "cinq" to 5, "ten" to 10, "diez" to 10, "dix" to 10,
        "fifteen" to 15, "quince" to 15, "quinze" to 15, "twenty" to 20, "veinte" to 20, "vingt" to 20,
        "thirty" to 30, "treinta" to 30, "trente" to 30, "forty" to 40, "cuarenta" to 40, "quarante" to 40,
        "forty five" to 45, "cuarenta y cinco" to 45, "quarante cinq" to 45, "fifty" to 50, "cincuenta" to 50, "cinquante" to 50,
        "sixty" to 60, "sesenta" to 60, "soixante" to 60, "ninety" to 90, "noventa" to 90, "quatre vingt dix" to 90,
    )
    private val NUM = "\\d{1,4}|" + NUMBERS.keys.sortedByDescending { it.length }.joinToString("|")
    private const val SEC = "seconds?|secs?|segundos?|secondes?"
    private const val MIN = "minutes?|mins?|minutos?"
    private const val HOUR = "hours?|horas?|heures?"
    private val AMOUNT = "($NUM) ($SEC|$MIN|$HOUR)"
    private val HALF_HOUR = Regex("^(half an hour|media hora|une demi heure|demi heure)$")

    private fun r(p: String) = Regex("^(?:$p)$")

    private val PAUSE = r("pause|pause it|pause (the )?(movie|show|video|this)|pausa|pausar|pausalo|pon(lo)? (en )?pausa|mets en pause|mettre en pause|fais pause")
    private val PLAY = r("play|play it|hit play|press play|resume|unpause|keep playing|resume (the )?(movie|show|video|playback)|reanudar|reanuda|dale play|reproduce|reproducir|continua la reproduccion|reprends|reprendre|reprends la lecture|relance|lecture|lance la lecture")
    private val STOP = r("stop|stop (playing|playback|the (movie|show|video))|detener|detenlo|para la reproduccion|arrete|arrete la lecture")
    private val RESTART = r("restart|start over|start (it )?(again|over|from the beginning)|desde el principio|empieza de nuevo|reinicia|recommence|depuis le debut")
    private val NEXT = r("next episode|play (the )?next episode|skip to (the )?next episode|siguiente episodio|el siguiente episodio|proximo episodio|episode suivant|l episode suivant|prochain episode")
    private val PREVIOUS = r("previous episode|the previous episode|last episode|episodio anterior|el episodio anterior|episode precedent|l episode precedent")
    private val BACK_BY = r("(go back|rewind|skip back|jump back|back|regresa|retrocede|regresar|retroceder|atras|recule|reculer|reviens en arriere)( by| de| unos| por)? $AMOUNT")
    private val FORWARD_BY = r("(skip|skip ahead|skip forward|fast forward|forward|jump ahead|go forward|adelanta|avanza|adelantar|avanzar|salta|avance|avancer|saute)( by| de| unos| por)? $AMOUNT")
    private val SUBS_OFF = r("(turn )?(the )?(subtitles|captions|subs) off|turn off (the )?(subtitles|captions|subs)|(no|hide) (subtitles|captions)|(quita|quitar|apaga|desactiva) (los )?subtitulos|sin subtitulos|(enleve|desactive|coupe|retire) (les )?sous titres|sans sous titres")
    private val SUBS_LANG = r("(turn on |show |put on |use )?($LANG) (subtitles|captions|subs)( on)?|(subtitles|captions) (in|to) ($LANG)|(pon|activa|poner|activar) (los )?subtitulos (en )?($LANG)|subtitulos en ($LANG)|(active|mets|affiche) (les )?sous titres (en )?($LANG)|sous titres en ($LANG)")
    private val AUDIO_LANG = r("(switch |change |set |put )?(the )?audio (to|in) ($LANG)|($LANG) audio|(cambia|pon|cambiar|poner) (el )?audio (a|en) ($LANG)|audio en ($LANG)|(mets|passe|change) (l )?audio en ($LANG)")
    private val MUTE = r("mute|mute it|silencio|silenciar|quita el sonido|coupe le son|muet|silence")
    private val UNMUTE = r("unmute|sound on|activa el sonido|quita el silencio|remets le son|reactive le son")
    private val LOUDER = r("louder|volume up|turn (it )?up|turn up the volume|sube el volumen|mas volumen|subele|monte le son|plus fort|augmente le volume")
    private val QUIETER = r("quieter|softer|volume down|turn (it )?down|turn down the volume|baja el volumen|menos volumen|bajale|baisse le son|moins fort|baisse le volume")
    private val OPEN = r("(open|go to|take me to|show me|show|switch to|abre|abrir|ve a|ir a|llevame a|muestrame|ouvre|va a|aller a|affiche|montre moi)( the| la| el| los| las| le| les| l)?( section( de| des)?| seccion( de)?)?( )?($SECTION_WORDS)( section| tab| page| seccion)?")
    private val SLEEP_IN = r("(stop|turn off|shut off|sleep|turn the tv off|stop playing|apaga|apagar|detener|para|arrete|eteins|coupe)( playing| playback| the tv| it| la tv| la reproduccion| la lecture| la tele)? (in|en|dans) (.+)")
    private val SLEEP_FOR = r("(set )?(a )?sleep timer (for )?(.+)|(pon )?(un )?temporizador (de )?(.+)|(mets )?(un )?minuteur (de )?(.+)")
    private val SLEEP_CANCEL = r("(cancel|turn off|stop|remove) (the )?sleep timer|(cancela|quita|desactiva) el temporizador|(annule|desactive) (le |la )?(minuteur|minuterie)( de mise en veille)?")
    private val CONTINUE = r("continue watching|resume watching|keep watching|keep watching what i was watching|pick up where i left off|sigue viendo|seguir viendo|continua viendo|continuar viendo|continuer a regarder|reprendre ma lecture|reprends ou j en etais")
    private val DIAGNOSTICS = r("run (a )?(speed test|connection test)|test my (internet|connection)|speed test|prueba de velocidad|haz una prueba de velocidad|prueba mi conexion|test de vitesse|fais un test de vitesse|teste ma connexion")
    private val CHECK_DEVICE = r("(run |start |do )?(a |the |full |my )*(device check|diagnostics?|diagnostic check)|(check|diagnose|test) (my |this |the )(device|tv|tv box|box|app|player|streaming device)|what s wrong with (my |this |the )(device|tv|tv box|box|app)|(haz |ejecuta |inicia )?(un |el )?diagnostico|(revisa|revisar|comprueba|diagnostica) (mi |este |esta |el |la )(dispositivo|televisor|tv|tele|aplicacion|app)|(lance |fais |lancer |faire )?(un |le )?diagnostic|(verifie|verifier|teste|diagnostique) (mon |cet |cette |ma |l )(appareil|televiseur|tv|tele|application|appli)")
    private val READ_ANNOUNCEMENT = r("(read|play|tell me|show|show me|what s|what is|is there)( me)?( the| my| any| a)?( latest| last| newest| new| recent)? (announcement|notification|news from support|message from support)s?|(lee|leeme|dime|muestra|muestrame|cual es|hay)( el| la| mi| algun| alguna)?( ultimo| ultima| nuevo| nueva)? (anuncio|aviso|notificacion)s?( mas reciente| nuevo| nueva)?|(lis|lis moi|montre|montre moi|quelle est|quel est|y a t il)( l| la| le| ma| une| un)?( derniere| dernier| nouvelle)? ?(annonce|notification|avis)s?")
    private val CHANNEL_UP = r("channel up|next channel|(go )?up (a|one) channel|canal siguiente|siguiente canal|el siguiente canal|sube (de |el )?canal|chaine suivante|la chaine suivante|chaine plus")
    private val CHANNEL_DOWN = r("channel down|previous channel|(go )?down (a|one) channel|canal anterior|el canal anterior|baja (de |el )?canal|chaine precedente|la chaine precedente|chaine moins")
    private val TUNE = r("(go to |switch to |change to |tune to |put on |turn to |watch |pon |ponme |cambia a |cambiar a |ve al |mets |passe sur |va sur )?(the |el |la )?(channel|canal|chaine) (.+)")
    private val GO_BACK = r("go back|back|regresa|volver|atras|retour|reviens")

    /** Lowercase, no accents or punctuation, single spaces, polite words removed. */
    fun normalize(text: String): String {
        val folded = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        var s = folded.replace(Regex("['’\\-]"), " ").replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()
        repeat(2) { s = s.replace(POLITE_START, "").replace(POLITE_END, "").trim() }
        return s
    }

    /** The action for a plain command, or null to ask the assistant. */
    fun parse(text: String): AskAiAction? {
        if (text.length > MAX_CHARS) return null
        val s = normalize(text)
        if (s.isEmpty()) return null
        PAUSE.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.PAUSE) }
        PLAY.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.PLAY) }
        STOP.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.STOP) }
        RESTART.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.RESTART) }
        NEXT.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.NEXT_EPISODE) }
        PREVIOUS.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.PREVIOUS_EPISODE) }
        BACK_BY.matchEntire(s)?.let { m -> seconds(m.groupValues.takeLast(2))?.let { return AskAiAction(AskAiActionKind.SEEK_RELATIVE, seconds = -it) } }
        FORWARD_BY.matchEntire(s)?.let { m -> seconds(m.groupValues.takeLast(2))?.let { return AskAiAction(AskAiActionKind.SEEK_RELATIVE, seconds = it) } }
        SUBS_OFF.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.SET_SUBTITLES, language = AskAiActionCheck.OFF) }
        SUBS_LANG.matchEntire(s)?.let { m -> language(m)?.let { return AskAiAction(AskAiActionKind.SET_SUBTITLES, language = it) } }
        AUDIO_LANG.matchEntire(s)?.let { m -> language(m)?.let { return AskAiAction(AskAiActionKind.SET_AUDIO_LANGUAGE, language = it) } }
        MUTE.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.VOLUME, volume = AskAiVolume.MUTE) }
        UNMUTE.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.VOLUME, volume = AskAiVolume.UNMUTE) }
        LOUDER.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.VOLUME, volume = AskAiVolume.UP) }
        QUIETER.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.VOLUME, volume = AskAiVolume.DOWN) }
        SLEEP_CANCEL.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.SLEEP_TIMER, minutes = 0) }
        (SLEEP_IN.matchEntire(s) ?: SLEEP_FOR.matchEntire(s))?.let { m ->
            minutes(m.groupValues.drop(1).lastOrNull { it.isNotBlank() })?.let { return AskAiAction(AskAiActionKind.SLEEP_TIMER, minutes = it) }
        }
        CONTINUE.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.CONTINUE_WATCHING) }
        DIAGNOSTICS.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.RUN_DIAGNOSTICS) }
        CHECK_DEVICE.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.CHECK_DEVICE) }
        READ_ANNOUNCEMENT.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.READ_ANNOUNCEMENT) }
        CHANNEL_UP.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.CHANNEL_UP) }
        CHANNEL_DOWN.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.CHANNEL_DOWN) }
        TUNE.matchEntire(s)?.let { m ->
            val what = m.groupValues.last().trim()
            val n = what.replace(" ", "").toIntOrNull()
            return if (n != null) AskAiAction(AskAiActionKind.TUNE_CHANNEL, number = n.takeIf { it in 1..AskAiActionCheck.MAX_CHANNEL })
                .takeIf { it.number != null }
            else AskAiAction(AskAiActionKind.TUNE_CHANNEL, target = what.take(AskAiActionCheck.TARGET_CHARS))
        }
        OPEN.matchEntire(s)?.let { m -> section(m)?.let { return AskAiAction(AskAiActionKind.OPEN_SECTION, section = it) } }
        GO_BACK.matchEntire(s)?.let { return AskAiAction(AskAiActionKind.GO_BACK) }
        return null
    }

    private fun number(word: String): Int? = word.toIntOrNull() ?: NUMBERS[word]

    /** "30 seconds", "two minutes", "1 hour" in seconds. */
    private fun seconds(parts: List<String>): Int? {
        val n = number(parts[0]) ?: return null
        val unit = parts[1]
        val s = when {
            Regex("^($SEC)$").matches(unit) -> n
            Regex("^($MIN)$").matches(unit) -> n * 60
            else -> n * 3600
        }
        return s.takeIf { it in 1..AskAiActionCheck.MAX_SEEK }
    }

    /** "45 minutes", "an hour", "half an hour" in minutes. */
    private fun minutes(amount: String?): Int? {
        val a = amount?.trim() ?: return null
        if (HALF_HOUR.matches(a)) return 30
        val m = Regex("^($NUM) ($MIN|$HOUR)$").matchEntire(a) ?: return null
        val n = number(m.groupValues[1]) ?: return null
        val min = if (Regex("^($MIN)$").matches(m.groupValues[2])) n else n * 60
        return min.takeIf { it in 1..AskAiActionCheck.MAX_SLEEP }
    }

    private fun language(m: MatchResult): String? = m.groupValues.drop(1).firstNotNullOfOrNull { LANGUAGES[it] }

    private fun section(m: MatchResult): AskAiSection? {
        val word = m.groupValues.drop(1).lastOrNull { g -> SECTIONS.keys.any { k -> k.split('|').contains(g) } } ?: return null
        return SECTIONS.entries.first { (k, _) -> k.split('|').contains(word) }.value
    }
}

/**
 * The last turns of the conversation, as the service takes them (contract §4.4: at most 4 turns, 600 characters in
 * all), so follow-ups like "the second one" or "in Spanish" are understood. Titles only; nothing about the account.
 */
data class AskAiContextTurn(val user: Boolean, val text: String)

object AskAiContext {
    const val MAX_TURNS = 4
    const val MAX_TURN_CHARS = 200
    const val MAX_CHARS = 600

    fun of(turns: List<AskAiTurn>): List<AskAiContextTurn> {
        val out = ArrayDeque<AskAiContextTurn>()
        var total = 0
        for (t in turns.asReversed()) {
            val text = when (t.role) {
                AskAiRole.USER -> t.text ?: t.moreLike?.let { "more like $it" }
                AskAiRole.ASSISTANT -> t.answer?.let(::summary)
            }?.trim()?.take(MAX_TURN_CHARS)
            if (text.isNullOrEmpty()) continue
            if (total + text.length > MAX_CHARS || out.size == MAX_TURNS) break
            out.addFirst(AskAiContextTurn(t.role == AskAiRole.USER, text))
            total += text.length
        }
        return out.toList()
    }

    /** What the assistant answered, in a few words for the model (not shown to the customer). */
    fun summary(a: AskAiAnswer): String? {
        val titles = a.cards.take(6).joinToString("; ") { c -> c.title + (c.year?.let { " ($it)" } ?: "") }
        return when (a) {
            is AskAiAnswer.Action -> "action ${a.action.kind.wire}: ${a.outcome.name.lowercase(Locale.ROOT)}"
            else -> if (titles.isNotEmpty()) "showed: $titles" else a::class.simpleName?.lowercase(Locale.ROOT)
        }
    }
}
