package tv.own.owntv.features.askai

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import org.json.JSONArray
import tv.own.owntv.core.diagnostics.SafeLog
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * GoatTV Test only: writes the voice comparison's fixed sample sentences (assets/askai-voice-samples/scripts.json) with
 * this TV's own Standard Voice to the app's external files folder, two local voices per language, for the Premium vs
 * Standard listening page. Sent by adb (`am broadcast`), guarded by the DUMP permission that only the shell and the
 * system hold. Never in a customer APK; it speaks nothing aloud and sends nothing anywhere.
 */
class AskAiVoiceSampleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pending = goAsync()
        val out = File(app.getExternalFilesDir(null), "voice-samples").apply { mkdirs() }
        val scripts = JSONArray(app.assets.open("askai-voice-samples/scripts.json").bufferedReader().use { it.readText() })
        lateinit var tts: TextToSpeech
        tts = TextToSpeech(app) { status ->
            if (status != TextToSpeech.SUCCESS) { SafeLog.w(TAG, "voice samples: engine unavailable"); pending.finish(); return@TextToSpeech }
            tts.voices.orEmpty().filter { it.locale.language in setOf("en", "es", "fr") }.sortedBy { it.name }.forEach {
                SafeLog.i(TAG, "voice samples: voice ${it.name} network=${it.isNetworkConnectionRequired} features=${it.features.orEmpty().sorted()}")
            }
            val jobs = mutableListOf<Triple<String, Voice?, String>>() // file name, voice (null: language default), text
            for (i in 0 until scripts.length()) {
                val s = scripts.getJSONObject(i)
                val lang = s.getString("lang")
                val voices = voicesFor(tts, lang)
                if (voices.isEmpty()) jobs += Triple("android-a-${s.getString("id")}.wav", null, s.getString("text"))
                voices.forEachIndexed { v, voice ->
                    jobs += Triple("android-${if (v == 0) "a" else "b"}-${s.getString("id")}.wav", voice, s.getString("text"))
                }
            }
            val left = AtomicInteger(jobs.size)
            val names = StringBuilder()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) = done()
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = done()
                private fun done() {
                    if (left.decrementAndGet() == 0) {
                        File(out, "voices.txt").writeText(names.toString())
                        SafeLog.i(TAG, "voice samples: done ${jobs.size} files")
                        tts.shutdown()
                        pending.finish()
                    }
                }
            })
            if (jobs.isEmpty()) { tts.shutdown(); pending.finish(); return@TextToSpeech }
            jobs.forEach { (name, voice, text) ->
                if (voice != null) {
                    tts.voice = voice
                } else {
                    tts.language = Locale.forLanguageTag(if (name.endsWith("-es.wav")) "es-US" else "fr-FR")
                }
                names.append(name).append('\t').append(tts.voice?.name ?: "default").append('\n')
                tts.setSpeechRate(1.0f)
                tts.synthesizeToFile(text, null, File(out, name), name)
            }
        }
    }

    private fun voicesFor(tts: TextToSpeech, lang: String): List<Voice> = tts.voices.orEmpty()
        .filter { it.locale.language == lang && !it.isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty() }
        .sortedWith(compareBy<Voice>({ it.locale.country != defaultCountry(lang) }, { -it.quality }, { it.name }))
        .take(2)

    private fun defaultCountry(lang: String) = when (lang) { "en" -> "US"; "es" -> "US"; "fr" -> "FR"; else -> Locale.getDefault().country }

    private companion object { const val TAG = "AskAi" }
}
