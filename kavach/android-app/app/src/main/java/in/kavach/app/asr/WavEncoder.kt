package `in`.kavach.app.asr

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

object WavEncoder {
    fun pcm16Mono(samples: ShortArray, sampleRate: Int = 16_000): ByteArray {
        require(sampleRate > 0)
        val pcmBytes = samples.size * 2
        val output = ByteArrayOutputStream(44 + pcmBytes)
        DataOutputStream(output).use { stream ->
            stream.writeBytes("RIFF")
            stream.writeIntLe(36 + pcmBytes)
            stream.writeBytes("WAVE")
            stream.writeBytes("fmt ")
            stream.writeIntLe(16)
            stream.writeShortLe(1) // PCM
            stream.writeShortLe(1) // mono
            stream.writeIntLe(sampleRate)
            stream.writeIntLe(sampleRate * 2)
            stream.writeShortLe(2)
            stream.writeShortLe(16)
            stream.writeBytes("data")
            stream.writeIntLe(pcmBytes)
            samples.forEach { stream.writeShortLe(it.toInt()) }
        }
        return output.toByteArray()
    }

    private fun DataOutputStream.writeIntLe(value: Int) {
        writeByte(value)
        writeByte(value ushr 8)
        writeByte(value ushr 16)
        writeByte(value ushr 24)
    }

    private fun DataOutputStream.writeShortLe(value: Int) {
        writeByte(value)
        writeByte(value ushr 8)
    }
}
