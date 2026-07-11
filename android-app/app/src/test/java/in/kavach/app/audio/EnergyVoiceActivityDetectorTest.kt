package `in`.kavach.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnergyVoiceActivityDetectorTest {
    @Test
    fun silenceDoesNotProduceUtterance() {
        val utterances = mutableListOf<ShortArray>()
        val detector = EnergyVoiceActivityDetector(onUtterance = utterances::add)

        repeat(30) { detector.process(ShortArray(detector.samplesPerFrame)) }
        detector.flush()

        assertTrue(utterances.isEmpty())
    }

    @Test
    fun speechFollowedBySilenceProducesOneUtterance() {
        val utterances = mutableListOf<ShortArray>()
        val detector = EnergyVoiceActivityDetector(
            trailingSilenceFrames = 3,
            onUtterance = utterances::add,
        )
        val speech = ShortArray(detector.samplesPerFrame) { 2_000 }
        val silence = ShortArray(detector.samplesPerFrame)

        repeat(4) { detector.process(speech) }
        repeat(3) { detector.process(silence) }

        assertEquals(1, utterances.size)
        assertTrue(utterances.single().size >= detector.samplesPerFrame * 7)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsIncorrectFrameSize() {
        val detector = EnergyVoiceActivityDetector(onUtterance = {})
        detector.process(ShortArray(10))
    }
}

