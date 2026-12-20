package tv.own.owntv.features.askai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tv.own.owntv.core.diagnostics.SafeLog

/** What the in-player microphone is doing. Nothing is heard outside [Listening]. */
sealed interface AskAiHearing {
    data object Idle : AskAiHearing
    /** The microphone is open (only after the customer pressed Speak); [level] 0..1 for the indicator. */
    data class Listening(val level: Float = 0f, val partial: String = "") : AskAiHearing
    /** The customer stopped talking; the recognizer is finishing the words. */
    data object Finishing : AskAiHearing
    data class Heard(val text: String) : AskAiHearing
    data class Failed(val problem: AskAiHearingProblem) : AskAiHearing
}

enum class AskAiHearingProblem {
    /** The TV has no speech recognizer this app may use: typing is offered. */
    NO_RECOGNIZER,
    /** The customer said no to the microphone: typing is offered. */
    NO_PERMISSION,
    NOTHING_HEARD,
    NO_MICROPHONE,
    BUSY,
    NETWORK,
}

/**
 * In-app speech recognition for Ask AI over the player (Phase 3). Unlike the system "speak now" screen used by the full
 * Ask AI screen, [SpeechRecognizer] keeps this app in front, so the playing mpv or ExoPlayer session is never stopped
 * (a covering activity stops the app and releases the player).
 *
 * Privacy: the microphone opens only from [start] (the customer pressed Speak or the remote's voice key), stops by
 * itself at the end of the sentence, and closes on [cancel]. Nothing is recorded or kept; the words go to the TV's
 * own recognizer only, and are never logged.
 */
class AskAiSpeechInput(private val context: Context) {
    private var openedAt = 0L
    private var endedAt = 0L
    private val _hearing = MutableStateFlow<AskAiHearing>(AskAiHearing.Idle)
    val hearing: StateFlow<AskAiHearing> = _hearing.asStateFlow()

    private var recognizer: SpeechRecognizer? = null

    val available: Boolean get() = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Opens the microphone for one sentence in [languageTag] (BCP 47, e.g. "es-US"). Main thread only. */
    fun start(languageTag: String) {
        if (!available) { _hearing.value = AskAiHearing.Failed(AskAiHearingProblem.NO_RECOGNIZER); return }
        if (!hasPermission()) { _hearing.value = AskAiHearing.Failed(AskAiHearingProblem.NO_PERMISSION); return }
        val r = recognizer ?: runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()?.also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        if (r == null) { _hearing.value = AskAiHearing.Failed(AskAiHearingProblem.NO_RECOGNIZER); return }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        _hearing.value = AskAiHearing.Listening()
        runCatching { r.startListening(intent) }.onFailure {
            SafeLog.w(TAG, "ask ai mic start failed")
            _hearing.value = AskAiHearing.Failed(AskAiHearingProblem.NO_RECOGNIZER)
        }
        openedAt = android.os.SystemClock.elapsedRealtime()
        endedAt = 0L
        SafeLog.i(TAG, "ask ai mic open")
    }

    /** Closes the microphone now and forgets what was heard (Back, or the overlay closed). */
    fun cancel() {
        val wasOpen = _hearing.value is AskAiHearing.Listening || _hearing.value is AskAiHearing.Finishing
        runCatching { recognizer?.cancel() }
        _hearing.value = AskAiHearing.Idle
        if (wasOpen) SafeLog.i(TAG, "ask ai mic closed by customer")
    }

    /** The question was taken; back to idle. */
    fun consumed() {
        if (_hearing.value is AskAiHearing.Heard || _hearing.value is AskAiHearing.Failed) _hearing.value = AskAiHearing.Idle
    }

    fun release() {
        runCatching { recognizer?.cancel(); recognizer?.destroy() }
        recognizer = null
        _hearing.value = AskAiHearing.Idle
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {
            val h = _hearing.value as? AskAiHearing.Listening ?: return
            // Typical speech is -2..10 dB here; the indicator only needs a rough level.
            _hearing.value = h.copy(level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            endedAt = android.os.SystemClock.elapsedRealtime()
            if (_hearing.value is AskAiHearing.Listening) _hearing.value = AskAiHearing.Finishing
        }
        override fun onError(error: Int) {
            if (_hearing.value is AskAiHearing.Idle) return // cancelled by the customer
            val problem = problemOf(error)
            SafeLog.i(TAG, "ask ai mic error=$error")
            _hearing.value = AskAiHearing.Failed(problem)
        }
        override fun onResults(results: Bundle?) {
            if (_hearing.value is AskAiHearing.Idle) return
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            val now = android.os.SystemClock.elapsedRealtime()
            // Timing only (never the words): mic open → end of speech → words ready.
            SafeLog.i(TAG, "ask ai mic heard total_ms=${now - openedAt} after_speech_ms=${if (endedAt > 0) now - endedAt else -1}")
            _hearing.value = if (text.isEmpty()) AskAiHearing.Failed(AskAiHearingProblem.NOTHING_HEARD) else AskAiHearing.Heard(text)
        }
        override fun onPartialResults(partialResults: Bundle?) {
            val h = _hearing.value as? AskAiHearing.Listening ?: return
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) _hearing.value = h.copy(partial = text)
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    companion object {
        private const val TAG = "AskAiMic"

        internal fun problemOf(error: Int): AskAiHearingProblem = when (error) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> AskAiHearingProblem.NOTHING_HEARD
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> AskAiHearingProblem.NO_PERMISSION
            SpeechRecognizer.ERROR_AUDIO -> AskAiHearingProblem.NO_MICROPHONE
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> AskAiHearingProblem.BUSY
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> AskAiHearingProblem.NETWORK
            else -> AskAiHearingProblem.NO_RECOGNIZER
        }
    }
}
