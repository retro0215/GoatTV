package tv.own.owntv.features.askai

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.diagnostics.SafeLog
import java.io.File
import java.util.Locale

/** Why a Premium AI Voice reply was not played (the reply is then spoken by Standard Voice). */
enum class AskAiPremiumMiss { OFF, LIMIT, TOO_LONG, TIMEOUT, NETWORK, BAD_AUDIO }

/** One spoken reply from the Ask AI service (WAV bytes), or why there is none. */
sealed interface AskAiPremiumAudio {
    class Ready(val wav: ByteArray, val cached: Boolean) : AskAiPremiumAudio
    data class Missed(val why: AskAiPremiumMiss) : AskAiPremiumAudio
}

/** The Ask AI service's /v1/speak (RemoteAskAiEngine). Never throws. */
fun interface AskAiPremiumVoiceSource {
    suspend fun speech(text: String, language: String, voice: AskAiPremiumVoice): AskAiPremiumAudio
}

/**
 * The one speaker of the app (Ask AI screen and Ask AI over the player share it, so the device voice engine starts once
 * and stays warm). Standard Voice is the device's own text-to-speech (free); Premium AI Voice asks the Ask AI service for
 * natural speech and, on any miss (switched off, a limit, too slow, no network), says the same reply with Standard
 * Voice at once. A new question or any key stops whatever is speaking or still being fetched.
 */
class AskAiVoicePlayer(context: Context, private val standard: AndroidAskAiSpeaker = AndroidAskAiSpeaker(context)) : AskAiSpeaker {
    private val app = context.applicationContext
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val premiumSpeaking = MutableStateFlow(false)
    override val speaking: StateFlow<Boolean> =
        combine(standard.speaking, premiumSpeaking) { a, b -> a || b }.stateIn(scope, SharingStarted.Eagerly, false)

    private var job: Job? = null
    private var player: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null
    private var generation = 0
    /** After a limit, Premium is not asked again for a while (every reply would only miss again). */
    private var premiumPausedUntil = 0L

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    override fun warmUp() = standard.warmUp()

    override fun speak(text: String, locale: Locale, settings: AskAiVoiceSettings): Boolean =
        speak(text, locale, settings, premium = null)

    override fun speak(text: String, locale: Locale, settings: AskAiVoiceSettings, premium: AskAiPremiumVoiceSource?): Boolean {
        stop()
        if (text.isBlank() || settings.mode == AskAiVoiceMode.TEXT) return false
        val source = premium?.takeIf { settings.mode == AskAiVoiceMode.PREMIUM && SystemClock.elapsedRealtime() >= premiumPausedUntil }
        if (source == null || standard.isMuted()) return standard.speak(text, locale, settings)
        val mine = ++generation
        val asked = SystemClock.elapsedRealtime()
        job = scope.launch {
            val got = withTimeoutOrNull(PREMIUM_WAIT_MS) { source.speech(text, locale.language, settings.premiumVoice) }
                ?: AskAiPremiumAudio.Missed(AskAiPremiumMiss.TIMEOUT)
            if (mine != generation) return@launch // replaced by a newer reply or stopped
            when (got) {
                is AskAiPremiumAudio.Ready -> if (!play(got.wav, mine, asked, got.cached)) fallback(text, locale, settings, AskAiPremiumMiss.BAD_AUDIO)
                is AskAiPremiumAudio.Missed -> {
                    if (got.why == AskAiPremiumMiss.LIMIT || got.why == AskAiPremiumMiss.OFF) premiumPausedUntil = SystemClock.elapsedRealtime() + PAUSE_AFTER_LIMIT_MS
                    fallback(text, locale, settings, got.why)
                }
            }
        }
        return true
    }

    private fun fallback(text: String, locale: Locale, settings: AskAiVoiceSettings, why: AskAiPremiumMiss) {
        SafeLog.i(TAG, "ask ai voice premium fallback reason=${why.name.lowercase(Locale.ROOT)}")
        standard.speak(text, locale, settings)
    }

    private suspend fun play(wav: ByteArray, mine: Int, asked: Long, cached: Boolean): Boolean {
        val file = File(app.cacheDir, "askai-voice.wav")
        try {
            withContext(Dispatchers.IO) { file.writeBytes(wav) }
        } catch (e: java.io.IOException) {
            return false
        }
        if (mine != generation) return true
        return try {
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(attributes)
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener { if (player === it) finishPremium() }
            mp.setOnErrorListener { p, _, _ -> if (player === p) finishPremium(); true }
            mp.prepare() // a few hundred KB from the cache directory
            requestFocus()
            premiumSpeaking.value = true
            mp.start()
            SafeLog.i(TAG, "ask ai voice audible mode=premium ms=${SystemClock.elapsedRealtime() - asked} cached=$cached")
            true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            SafeLog.w(TAG, "ask ai voice premium play failed", e)
            finishPremium()
            false
        }
    }

    private fun finishPremium() {
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
        if (premiumSpeaking.value) premiumSpeaking.value = false
        abandonFocus()
    }

    override fun stop() {
        generation++
        job?.cancel()
        job = null
        if (premiumSpeaking.value) SafeLog.i(TAG, "ask ai voice interrupted")
        finishPremium()
        standard.stop()
    }

    override suspend fun voices(language: String): List<AskAiVoiceOption> = standard.voices(language)

    override fun release() {
        stop()
        standard.release()
    }

    private fun requestFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attributes).build()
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
        /** Longer than this and the reply is said by Standard Voice instead: a late voice is worse than a plain one. */
        const val PREMIUM_WAIT_MS = 3_500L
        const val PAUSE_AFTER_LIMIT_MS = 10 * 60_000L
    }
}
