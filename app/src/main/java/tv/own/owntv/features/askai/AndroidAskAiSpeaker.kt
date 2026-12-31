package tv.own.owntv.features.askai

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.diagnostics.SafeLog
import java.util.Locale

/**
 * Spoken replies with the device's own text-to-speech engine. The engine starts the first time Ask AI speaks (never at
 * app start), speaks through the assistant audio stream, and lowers other audio only while it talks: the app's own
 * playback and other apps get their full volume back the moment speech ends or is interrupted.
 *
 * Nothing is spoken on a muted TV (or at volume 0), and reply text never goes to the log.
 */
class AndroidAskAiSpeaker(context: Context) : AskAiSpeaker {
    private val app = context.applicationContext
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val _speaking = MutableStateFlow(false)
    override val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private var tts: TextToSpeech? = null
    private var ready = CompletableDeferred<Boolean>()
    /** null while the engine is starting, then whether it started. */
    @Volatile private var started: Boolean? = null
    private var pending: (() -> Unit)? = null
    private var focus: AudioFocusRequest? = null
    private var utterance = 0
    private var warmPending: (() -> Unit)? = null
    @Volatile private var warmed = false
    @Volatile private var spokeAt = 0L

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun engine(): TextToSpeech {
        tts?.let { return it }
        val created = TextToSpeech(app) { status ->
            val ok = status == TextToSpeech.SUCCESS
            if (!ok) SafeLog.w(TAG, "ask ai voice engine unavailable status=$status")
            started = ok
            ready.complete(ok)
            if (ok) (pending ?: warmPending)?.invoke()
            pending = null
            warmPending = null
        }
        created.setAudioAttributes(attributes)
        created.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId == WARM_ID) return
                _speaking.value = true
                if (utteranceId == "askai-$utterance") {
                    SafeLog.i(TAG, "ask ai voice audible mode=standard ms=${android.os.SystemClock.elapsedRealtime() - spokeAt}")
                }
            }
            override fun onDone(utteranceId: String?) { if (utteranceId != WARM_ID) finished(utteranceId) }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { finished(utteranceId) }
            override fun onError(utteranceId: String?, errorCode: Int) { finished(utteranceId) }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { finished(utteranceId) }
        })
        tts = created
        return created
    }

    /**
     * Starts the engine now and loads a voice by speaking one silent word (volume 0, no audio focus, so playback is not
     * lowered). Called when Ask AI opens with spoken replies on — never at app start. The first real reply then starts
     * in well under a second instead of waiting several seconds for the engine and its voice data (measured on the onn).
     */
    override fun warmUp() {
        if (warmed) return
        val engine = try { engine() } catch (e: RuntimeException) { return }
        val go = {
            warmed = true
            val params = android.os.Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0f) }
            try { engine.speak(WARM_TEXT, TextToSpeech.QUEUE_ADD, params, WARM_ID) } catch (e: RuntimeException) { Unit }
            SafeLog.i(TAG, "ask ai voice warm")
        }
        when (started) {
            true -> go()
            false -> Unit
            null -> warmPending = { go() }
        }
    }

    /** The TV is muted or at volume 0: nothing is spoken. */
    fun isMuted(): Boolean = muted()

    override fun speak(text: String, locale: Locale, settings: AskAiVoiceSettings): Boolean {
        if (text.isBlank() || muted()) return false
        val engine = try { engine() } catch (e: RuntimeException) { SafeLog.w(TAG, "ask ai voice engine failed", e); return false }
        val go = { say(engine, text, locale, settings) }
        when (started) {
            true -> return go()
            false -> return false
            null -> Unit
        }
        pending = { go() } // the engine is still starting: speak as soon as it is ready (the latest reply only)
        return true
    }

    private fun say(engine: TextToSpeech, text: String, locale: Locale, settings: AskAiVoiceSettings): Boolean {
        val available = engine.isLanguageAvailable(locale)
        if (available < TextToSpeech.LANG_AVAILABLE) {
            SafeLog.i(TAG, "ask ai voice no_language lang=${locale.language}")
            return false
        }
        engine.language = locale
        settings.voices[locale.language]?.let { name ->
            engine.voices?.firstOrNull { it.name == name && !it.isNetworkConnectionRequired }?.let { engine.voice = it }
        }
        if (settings.localOnly && !engine.voice.installed()) {
            val local = engine.voices.orEmpty()
                .filter { it.locale.language == locale.language && it.installed() }
                .maxByOrNull { it.quality }
            if (local == null || engine.setVoice(local) != TextToSpeech.SUCCESS) {
                SafeLog.i(TAG, "ask ai voice no_local_voice lang=${locale.language}")
                return false
            }
        }
        engine.setSpeechRate(settings.rate.factor)
        requestFocus()
        val id = "askai-${++utterance}"
        spokeAt = android.os.SystemClock.elapsedRealtime()
        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        if (result != TextToSpeech.SUCCESS) { abandonFocus(); return false }
        SafeLog.i(TAG, "ask ai voice speak lang=${locale.language} chars=${text.length} rate=${settings.rate.wire}")
        return true
    }

    /** On this TV and usable without a network. */
    private fun android.speech.tts.Voice?.installed(): Boolean =
        this != null && !isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in features.orEmpty()

    override fun stop() {
        pending = null
        if (_speaking.value) SafeLog.i(TAG, "ask ai voice interrupted")
        tts?.stop()
        _speaking.value = false
        abandonFocus()
    }

    override suspend fun voices(language: String): List<AskAiVoiceOption> {
        val engine = try { engine() } catch (e: RuntimeException) { return emptyList() }
        if (withTimeoutOrNull(INIT_WAIT_MS) { ready.await() } != true) return emptyList()
        return try {
            engine.voices.orEmpty()
                .filter { v ->
                    v.locale.language == language && !v.isNetworkConnectionRequired &&
                        TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in v.features.orEmpty()
                }
                .sortedWith(compareByDescending<android.speech.tts.Voice> { it.quality }.thenBy { it.name })
                .map { AskAiVoiceOption(it.name, language, highQuality = it.quality >= android.speech.tts.Voice.QUALITY_HIGH) }
        } catch (e: RuntimeException) {
            emptyList()
        }
    }

    override fun release() {
        stop()
        tts?.shutdown()
        tts = null
        ready = CompletableDeferred()
        started = null
        warmed = false
    }

    private fun finished(id: String?) {
        if (id != "askai-$utterance") return // an older reply that was replaced
        _speaking.value = false
        abandonFocus()
    }

    private fun muted(): Boolean = try {
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audio.isStreamMute(AudioManager.STREAM_MUSIC)) ||
            audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
    } catch (e: RuntimeException) {
        false
    }

    private fun requestFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attributes)
                    .build()
                focus = request
                audio.requestAudioFocus(request)
            } else {
                @Suppress("DEPRECATION")
                audio.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        } catch (e: RuntimeException) {
            SafeLog.w(TAG, "ask ai voice focus failed", e)
        }
    }

    private fun abandonFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focus?.let { audio.abandonAudioFocusRequest(it) }
                focus = null
            } else {
                @Suppress("DEPRECATION")
                audio.abandonAudioFocus(null)
            }
        } catch (e: RuntimeException) {
            SafeLog.w(TAG, "ask ai voice focus release failed", e)
        }
    }

    private companion object {
        const val TAG = "AskAi"
        const val INIT_WAIT_MS = 4_000L
        const val WARM_ID = "askai-warm"
        const val WARM_TEXT = "ok"
    }
}

/** Voice choices in the device's preferences (not per profile: it is how this TV talks). */
class PrefsAskAiVoiceStore(context: Context) : AskAiVoiceStore {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val state = MutableStateFlow(read())
    override val settings: StateFlow<AskAiVoiceSettings> = state.asStateFlow()

    override fun update(change: (AskAiVoiceSettings) -> AskAiVoiceSettings) {
        val next = change(state.value)
        prefs.edit()
            .putString(KEY_MODE, next.mode.wire)
            .putBoolean(KEY_ENABLED, next.enabled) // read by builds before the three voice modes
            .putString(KEY_RATE, next.rate.wire)
            .putString(KEY_PREMIUM_VOICE, next.premiumVoice.wire)
            .putBoolean(KEY_HOLD_OK, next.holdOkShortcut)
            .putString(KEY_VOICES, next.voices.entries.joinToString(SEPARATOR) { "${it.key}=${it.value}" })
            .apply()
        state.value = next
    }

    private fun read() = AskAiVoiceSettings(
        // Spoken replies turned on before the three modes existed are Standard Voice (the default when turned on).
        mode = AskAiVoiceMode.of(prefs.getString(KEY_MODE, null))
            ?: if (prefs.getBoolean(KEY_ENABLED, false)) AskAiVoiceMode.STANDARD else AskAiVoiceMode.TEXT,
        premiumVoice = AskAiPremiumVoice.of(prefs.getString(KEY_PREMIUM_VOICE, null)),
        holdOkShortcut = prefs.getBoolean(KEY_HOLD_OK, false),
        rate = AskAiVoiceRate.of(prefs.getString(KEY_RATE, null)),
        voices = prefs.getString(KEY_VOICES, null).orEmpty().split(SEPARATOR)
            .mapNotNull { it.split('=', limit = 2).takeIf { p -> p.size == 2 && p[0].isNotBlank() && p[1].isNotBlank() } }
            .associate { it[0] to it[1] },
    )

    private companion object {
        const val FILE = "ask_ai_voice"
        const val KEY_ENABLED = "enabled"
        const val KEY_MODE = "mode"
        const val KEY_PREMIUM_VOICE = "premium_voice"
        const val KEY_HOLD_OK = "hold_ok_shortcut"
        const val KEY_RATE = "rate"
        const val KEY_VOICES = "voices"
        const val SEPARATOR = ";"
    }
}
