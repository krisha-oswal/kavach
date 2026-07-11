package `in`.kavach.app.intervention

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

class InterventionController(context: Context) : TextToSpeech.OnInitListener {
    private val appContext = context.applicationContext
    private val textToSpeech = TextToSpeech(appContext, this)
    private var speechReady = false
    private var pendingSpeech: PendingSpeech? = null
    private var completion: (() -> Unit)? = null

    init {
        textToSpeech.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        textToSpeech.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                completion?.also { completion = null }?.invoke()
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                completion?.also { completion = null }?.invoke()
            }
        })
    }

    override fun onInit(status: Int) {
        speechReady = status == TextToSpeech.SUCCESS
        if (speechReady) {
            textToSpeech.language = Locale("en", "IN")
            pendingSpeech?.also { pending ->
                pendingSpeech = null
                speak(pending.text, pending.onDone)
            }
        } else {
            pendingSpeech?.onDone?.invoke()
            pendingSpeech = null
        }
    }

    fun vibrateCritical() {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(VibratorManager::class.java).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Vibrator::class.java)
        }
        val pattern = longArrayOf(0, 220, 120, 220, 120, 420)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(pattern, -1)
        }
    }

    fun speakCounter(counter: String, onDone: () -> Unit) {
        val message = "Warning. Kavach has detected a likely scam. $counter"
        if (!speechReady) {
            pendingSpeech = PendingSpeech(message, onDone)
            return
        }
        speak(message, onDone)
    }

    fun close() {
        pendingSpeech = null
        completion = null
        textToSpeech.stop()
        textToSpeech.shutdown()
    }

    private fun speak(text: String, onDone: () -> Unit) {
        completion = onDone
        val result = textToSpeech.speak(text, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE_ID)
        if (result == TextToSpeech.ERROR) {
            completion = null
            onDone()
        }
    }

    private data class PendingSpeech(val text: String, val onDone: () -> Unit)

    private companion object {
        const val UTTERANCE_ID = "kavach_counter_warning"
    }
}

