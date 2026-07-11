package `in`.kavach.app.asr

import org.junit.Assert.assertEquals
import org.junit.Test

class WavEncoderTest {
    @Test
    fun writesValidMonoPcmHeaderAndLittleEndianSamples() {
        val wav = WavEncoder.pcm16Mono(shortArrayOf(0x1234, -2), sampleRate = 16_000)

        assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
        assertEquals("WAVE", wav.copyOfRange(8, 12).decodeToString())
        assertEquals("data", wav.copyOfRange(36, 40).decodeToString())
        assertEquals(48, wav.size)
        assertEquals(0x34, wav[44].toInt() and 0xff)
        assertEquals(0x12, wav[45].toInt() and 0xff)
        assertEquals(0xfe, wav[46].toInt() and 0xff)
        assertEquals(0xff, wav[47].toInt() and 0xff)
    }
}

