package `in`.kavach.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import `in`.kavach.app.asr.LiveProtocol
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Streams 24 kHz PCM16 model speech and can discard it immediately for voice barge-in. */
class PcmAudioPlayer(
    private val onError: (String) -> Unit = {},
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kavach-live-playback").apply { isDaemon = true }
    }

    @Volatile
    private var audioTrack: AudioTrack? = null

    fun enqueue(pcm16Mono24Khz: ByteArray) {
        if (closed.get() || pcm16Mono24Khz.isEmpty()) return
        if (pcm16Mono24Khz.size % Short.SIZE_BYTES != 0) {
            onError("The live companion sent an incomplete PCM16 audio frame.")
            return
        }

        val chunk = pcm16Mono24Khz.copyOf()
        val chunkGeneration = generation.get()
        runCatching {
            worker.execute {
                if (closed.get() || generation.get() != chunkGeneration) return@execute
                val track = audioTrack ?: createTrack()?.also { audioTrack = it } ?: return@execute
                try {
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                    var offset = 0
                    while (
                        offset < chunk.size &&
                        !closed.get() &&
                        generation.get() == chunkGeneration
                    ) {
                        val written = track.write(
                            chunk,
                            offset,
                            chunk.size - offset,
                            AudioTrack.WRITE_BLOCKING,
                        )
                        if (written <= 0) {
                            onError("Live speech playback failed ($written).")
                            break
                        }
                        offset += written
                    }
                } catch (error: IllegalStateException) {
                    if (!closed.get()) onError(error.message ?: "Live speech playback stopped.")
                }
            }
        }.onFailure { error ->
            if (!closed.get()) onError(error.message ?: "Live speech playback queue stopped.")
        }
    }

    /** Called synchronously on an interruption event so queued model speech cannot leak through. */
    fun interrupt() {
        generation.incrementAndGet()
        audioTrack?.let { track ->
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
                track.flush()
            }.onFailure { error ->
                if (!closed.get()) onError(error.message ?: "Could not interrupt live speech playback.")
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        generation.incrementAndGet()
        val track = audioTrack
        audioTrack = null
        track?.let {
            runCatching {
                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause()
            }
            runCatching { it.flush() }
            runCatching { it.release() }
        }
        worker.shutdownNow()
    }

    private fun createTrack(): AudioTrack? {
        val minimum = AudioTrack.getMinBufferSize(
            LiveProtocol.OUTPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minimum <= 0) {
            onError("This device cannot play 24 kHz live speech.")
            return null
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(LiveProtocol.OUTPUT_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minimum * 2, TARGET_BUFFER_BYTES))
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            onError("Live speech audio output could not be initialized.")
            return null
        }
        return track
    }

    private companion object {
        // 250 ms of mono PCM16 at 24 kHz; enough jitter tolerance without harming barge-in.
        const val TARGET_BUFFER_BYTES = 12_000
    }
}
