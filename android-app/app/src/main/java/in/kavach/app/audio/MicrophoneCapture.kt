package `in`.kavach.app.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MicrophoneCapture(
    private val context: Context,
    private val onUtterance: (ShortArray) -> Unit,
    private val onFrame: (ShortArray) -> Unit = {},
    private val onError: (String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var recorder: AudioRecord? = null
    private var worker = Executors.newSingleThreadExecutor()
    private val detector = EnergyVoiceActivityDetector(onUtterance = onUtterance)

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running.get()) return true
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            onError("Microphone permission is missing.")
            return false
        }

        if (worker.isShutdown) worker = Executors.newSingleThreadExecutor()
        val minBufferBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufferBytes <= 0) {
            onError("This device cannot initialize 16 kHz microphone capture.")
            return false
        }

        return try {
            val audioRecord = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBufferBytes * 2, FRAME_BYTES * 4))
                .build()

            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord.release()
                onError("Microphone initialization failed.")
                false
            } else {
                recorder = audioRecord
                detector.reset()
                running.set(true)
                audioRecord.startRecording()
                worker.execute { captureLoop(audioRecord) }
                true
            }
        } catch (error: SecurityException) {
            running.set(false)
            onError(error.message ?: "Microphone access was denied.")
            false
        }
    }

    fun stop(flushUtterance: Boolean = false) {
        if (!running.getAndSet(false)) return
        recorder?.let { audioRecord ->
            try {
                audioRecord.stop()
            } catch (_: IllegalStateException) {
                // Recorder was already stopped by the platform.
            }
        }
        worker.shutdown()
        worker.awaitTermination(1, TimeUnit.SECONDS)
        if (flushUtterance) detector.flush() else detector.reset()
        recorder?.release()
        recorder = null
    }

    private fun captureLoop(audioRecord: AudioRecord) {
        val frame = ShortArray(FRAME_SAMPLES)
        while (running.get()) {
            var offset = 0
            while (offset < frame.size && running.get()) {
                val read = audioRecord.read(frame, offset, frame.size - offset, AudioRecord.READ_BLOCKING)
                if (read < 0) {
                    val unexpectedFailure = running.get()
                    running.set(false)
                    if (unexpectedFailure) onError("Microphone read failed ($read).")
                    break
                }
                offset += read
            }
            if (offset == frame.size) {
                // The frame callback is synchronous; the live transport encodes it before return.
                onFrame(frame)
                detector.process(frame)
            }
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_SAMPLES = 480 // 30 ms at 16 kHz, matching WebRTC VAD constraints.
        const val FRAME_BYTES = FRAME_SAMPLES * 2
    }
}
