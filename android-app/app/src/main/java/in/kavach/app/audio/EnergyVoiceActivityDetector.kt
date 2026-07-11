package `in`.kavach.app.audio

import kotlin.math.sqrt

/**
 * Lightweight, dependency-free utterance chunker for 16-bit mono PCM frames.
 * It intentionally retains only a short pre-roll and the current utterance.
 */
class EnergyVoiceActivityDetector(
    sampleRate: Int = 16_000,
    frameDurationMs: Int = 30,
    private val speechThresholdRms: Double = 700.0,
    private val speechStartFrames: Int = 2,
    private val trailingSilenceFrames: Int = 20,
    private val preRollFrames: Int = 5,
    maxUtteranceSeconds: Int = 20,
    private val onUtterance: (ShortArray) -> Unit,
) {
    val samplesPerFrame: Int = sampleRate * frameDurationMs / 1_000
    private val maxFrames = maxUtteranceSeconds * 1_000 / frameDurationMs
    private val preRoll = ArrayDeque<ShortArray>()
    private val utterance = mutableListOf<ShortArray>()
    private var voiceFrames = 0
    private var silenceFrames = 0
    private var speaking = false

    init {
        require(sampleRate > 0)
        require(frameDurationMs in setOf(10, 20, 30))
        require(speechThresholdRms > 0)
        require(speechStartFrames > 0)
        require(trailingSilenceFrames > 0)
        require(preRollFrames >= 0)
        require(maxUtteranceSeconds > 0)
    }

    fun process(frame: ShortArray) {
        require(frame.size == samplesPerFrame) {
            "Expected $samplesPerFrame samples, received ${frame.size}"
        }
        val ownedFrame = frame.copyOf()
        val voiced = rms(ownedFrame) >= speechThresholdRms

        if (speaking) {
            utterance += ownedFrame
            silenceFrames = if (voiced) 0 else silenceFrames + 1
            if (silenceFrames >= trailingSilenceFrames || utterance.size >= maxFrames) {
                emitCurrentUtterance()
            }
            return
        }

        addPreRoll(ownedFrame)
        voiceFrames = if (voiced) voiceFrames + 1 else 0
        if (voiceFrames >= speechStartFrames) {
            speaking = true
            utterance += preRoll
            preRoll.clear()
            silenceFrames = 0
        }
    }

    fun flush() {
        if (speaking && utterance.isNotEmpty()) emitCurrentUtterance()
        reset()
    }

    fun reset() {
        preRoll.clear()
        utterance.clear()
        voiceFrames = 0
        silenceFrames = 0
        speaking = false
    }

    private fun emitCurrentUtterance() {
        val samples = ShortArray(utterance.sumOf { it.size })
        var offset = 0
        utterance.forEach { frame ->
            frame.copyInto(samples, destinationOffset = offset)
            offset += frame.size
        }
        if (samples.isNotEmpty()) onUtterance(samples)
        reset()
    }

    private fun addPreRoll(frame: ShortArray) {
        if (preRollFrames == 0) return
        preRoll.addLast(frame)
        while (preRoll.size > preRollFrames) preRoll.removeFirst()
    }

    private fun rms(frame: ShortArray): Double {
        val meanSquare = frame.sumOf { sample ->
            val value = sample.toDouble()
            value * value
        } / frame.size
        return sqrt(meanSquare)
    }
}
