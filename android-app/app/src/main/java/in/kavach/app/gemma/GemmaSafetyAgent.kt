package `in`.kavach.app.gemma

import `in`.kavach.app.asr.WavEncoder
import `in`.kavach.app.domain.ScamStation
import `in`.kavach.app.domain.Signal
import `in`.kavach.app.domain.SignalSource
import org.json.JSONObject
import java.io.Closeable

data class LocalInferenceRequest(
    val prompt: String,
    val audioWav: ByteArray?,
    val transcript: String?,
    val enableThinking: Boolean,
)

data class LocalToolCall(
    val name: String,
    val argumentsJson: String,
)

data class LocalModelResponse(
    val toolCalls: List<LocalToolCall>,
    val text: String = "",
)

interface LocalInferenceBackend : Closeable {
    val isReady: Boolean
    fun initialize()
    fun infer(request: LocalInferenceRequest): LocalModelResponse
    fun resetCall()
}

enum class LocalAgentPhase {
    SENSE,
    DECIDE,
    ACT,
    CHECK,
    HUMAN_REVIEW,
}

data class LocalEvidence(
    val station: ScamStation,
    val tactic: String,
    val evidence: String,
    val confidence: Double,
)

data class LocalCallState(
    val callSequence: Int,
    val turn: Int = 0,
    val phase: LocalAgentPhase = LocalAgentPhase.SENSE,
    val consecutiveCorroboratingHits: Int = 0,
    val awaitingPostActionCheck: Boolean = false,
    val evidence: List<LocalEvidence> = emptyList(),
    val lastAction: String = "none",
)

sealed interface LocalAgentDecision {
    val state: LocalCallState
    val selfChecked: Boolean

    data class EvidenceRecorded(
        val signal: Signal,
        override val state: LocalCallState,
        override val selfChecked: Boolean,
    ) : LocalAgentDecision

    data class Intervene(
        val signal: Signal,
        override val state: LocalCallState,
        override val selfChecked: Boolean,
    ) : LocalAgentDecision

    data class NoSignal(
        val checkCompleted: Boolean,
        override val state: LocalCallState,
        override val selfChecked: Boolean,
    ) : LocalAgentDecision

    data class HumanReview(
        val reason: String,
        override val state: LocalCallState,
        override val selfChecked: Boolean,
    ) : LocalAgentDecision
}

/**
 * Persistent per-call sense → decide → act → check loop.
 *
 * The model can propose tools, but this class owns validation and all action policy. A model
 * output can never directly speak, message family, or otherwise act on the user's behalf.
 */
class GemmaSafetyAgent(
    private val backend: LocalInferenceBackend,
) : Closeable {
    private var sequence = 1
    private var state = LocalCallState(callSequence = sequence)

    val snapshot: LocalCallState
        @Synchronized get() = state

    @Synchronized
    fun initialize() {
        if (!backend.isReady) backend.initialize()
    }

    @Synchronized
    fun analyze(pcmSamples: ShortArray?, transcript: String? = null): LocalAgentDecision {
        require((pcmSamples != null && pcmSamples.isNotEmpty()) || !transcript.isNullOrBlank()) {
            "Local analysis requires audio or a transcript."
        }
        check(backend.isReady) { "Gemma 4 local inference is not ready." }

        val wasChecking = state.awaitingPostActionCheck
        state = state.copy(
            turn = state.turn + 1,
            phase = if (wasChecking) LocalAgentPhase.CHECK else LocalAgentPhase.SENSE,
        )
        val audio = pcmSamples?.let { WavEncoder.pcm16Mono(it) }
        val firstRequest = LocalInferenceRequest(
            prompt = promptFor(state, transcript, retryReason = null),
            audioWav = audio,
            transcript = transcript?.trim()?.takeIf(String::isNotEmpty),
            enableThinking = false,
        )

        val first = runCatching { validate(backend.infer(firstRequest), transcript) }
            .getOrElse { Validation.Invalid(it.message ?: "Local inference failed") }
        val requiresSelfCheck = when (first) {
            is Validation.Invalid -> true
            is Validation.SignalCall -> first.evidence.confidence < SELF_CHECK_CONFIDENCE
            else -> false
        }
        val validated = if (requiresSelfCheck) {
            state = state.copy(phase = LocalAgentPhase.DECIDE)
            val reason = when (first) {
                is Validation.Invalid -> first.reason
                is Validation.SignalCall -> "confidence ${first.evidence.confidence} needs corroboration"
                else -> "ambiguous output"
            }
            val retry = LocalInferenceRequest(
                prompt = promptFor(state, transcript, retryReason = reason),
                audioWav = audio,
                transcript = transcript?.trim()?.takeIf(String::isNotEmpty),
                enableThinking = true,
            )
            runCatching { validate(backend.infer(retry), transcript) }
                .getOrElse { Validation.Invalid(it.message ?: "Self-check failed") }
        } else {
            first
        }

        return apply(validated, wasChecking, selfChecked = requiresSelfCheck)
    }

    @Synchronized
    fun resetCall() {
        backend.resetCall()
        sequence += 1
        state = LocalCallState(callSequence = sequence)
    }

    override fun close() {
        backend.close()
    }

    private fun apply(
        validation: Validation,
        wasChecking: Boolean,
        selfChecked: Boolean,
    ): LocalAgentDecision = when (validation) {
        is Validation.Invalid -> defer("Gemma output was not safe to execute: ${validation.reason}", selfChecked)

        is Validation.HumanReviewCall -> defer(validation.reason, selfChecked)

        is Validation.NoSignalCall -> {
            state = state.copy(
                phase = LocalAgentPhase.SENSE,
                consecutiveCorroboratingHits = 0,
                awaitingPostActionCheck = false,
                lastAction = if (wasChecking) "post_action_check_clear" else "no_signal",
            )
            LocalAgentDecision.NoSignal(wasChecking, state, selfChecked)
        }

        is Validation.InterventionCall -> {
            val latest = state.evidence.lastOrNull()
            if (state.consecutiveCorroboratingHits < REQUIRED_HITS || latest == null) {
                defer("Gemma requested intervention without two corroborating hits.", selfChecked)
            } else {
                intervene(latest, selfChecked)
            }
        }

        is Validation.SignalCall -> {
            val evidence = validation.evidence
            if (evidence.confidence < MINIMUM_ACTIONABLE_CONFIDENCE) {
                defer(
                    "Gemma remained uncertain after self-check (${formatConfidence(evidence.confidence)}).",
                    selfChecked,
                )
            } else {
                val duplicate = state.evidence.lastOrNull()?.evidence?.normalizedEvidence() ==
                    evidence.evidence.normalizedEvidence()
                val hits = if (duplicate) {
                    state.consecutiveCorroboratingHits
                } else {
                    state.consecutiveCorroboratingHits + 1
                }
                val history = (state.evidence + evidence).takeLast(MAX_EVIDENCE_HISTORY)
                state = state.copy(
                    phase = LocalAgentPhase.DECIDE,
                    consecutiveCorroboratingHits = hits,
                    evidence = history,
                    lastAction = if (duplicate) "duplicate_evidence_ignored" else "evidence_recorded",
                )
                if (!duplicate && hits >= REQUIRED_HITS) {
                    intervene(evidence, selfChecked)
                } else {
                    LocalAgentDecision.EvidenceRecorded(evidence.toSignal(), state, selfChecked)
                }
            }
        }
    }

    private fun intervene(evidence: LocalEvidence, selfChecked: Boolean): LocalAgentDecision.Intervene {
        state = state.copy(
            phase = LocalAgentPhase.ACT,
            awaitingPostActionCheck = true,
            lastAction = "reviewed_spoken_warning",
        )
        return LocalAgentDecision.Intervene(evidence.toSignal(), state, selfChecked)
    }

    private fun defer(reason: String, selfChecked: Boolean): LocalAgentDecision.HumanReview {
        state = state.copy(
            phase = LocalAgentPhase.HUMAN_REVIEW,
            awaitingPostActionCheck = false,
            lastAction = "human_review_required",
        )
        return LocalAgentDecision.HumanReview(reason.take(MAX_REASON_LENGTH), state, selfChecked)
    }

    private fun validate(response: LocalModelResponse, transcript: String?): Validation {
        if (response.toolCalls.size != 1) {
            return Validation.Invalid("expected exactly one tool call, got ${response.toolCalls.size}")
        }
        val call = response.toolCalls.single()
        val arguments = runCatching { JSONObject(call.argumentsJson) }.getOrElse {
            return Validation.Invalid("tool arguments are not a JSON object")
        }
        return when (call.name) {
            TOOL_RECORD_SIGNAL -> validateSignal(arguments, transcript)
            TOOL_NO_SIGNAL -> {
                if (!arguments.hasExactKeys(setOf("reason"))) {
                    Validation.Invalid("record_no_signal has unexpected or missing fields")
                } else {
                    val reason = arguments.strictString("reason", MAX_REASON_LENGTH)
                    if (reason == null) Validation.Invalid("record_no_signal reason is invalid")
                    else Validation.NoSignalCall(reason)
                }
            }

            TOOL_INTERVENE -> {
                if (!arguments.hasExactKeys(setOf("reason", "severity"))) {
                    Validation.Invalid("request_safety_intervention has unexpected or missing fields")
                } else if (state.consecutiveCorroboratingHits < REQUIRED_HITS) {
                    Validation.Invalid("intervention requested without two corroborating hits")
                } else {
                    val reason = arguments.strictString("reason", MAX_REASON_LENGTH)
                    val severity = arguments.strictString("severity", 16)?.lowercase()
                    if (reason == null || severity !in ALLOWED_SEVERITIES) {
                        Validation.Invalid("intervention arguments are invalid")
                    } else {
                        Validation.InterventionCall(reason, requireNotNull(severity))
                    }
                }
            }

            TOOL_HUMAN_REVIEW -> {
                if (!arguments.hasExactKeys(setOf("reason"))) {
                    Validation.Invalid("request_human_review has unexpected or missing fields")
                } else {
                    arguments.strictString("reason", MAX_REASON_LENGTH)
                        ?.let(Validation::HumanReviewCall)
                        ?: Validation.Invalid("human-review reason is invalid")
                }
            }

            else -> Validation.Invalid("tool '${call.name}' is not allowlisted")
        }
    }

    private fun validateSignal(arguments: JSONObject, transcript: String?): Validation {
        if (!arguments.hasExactKeys(setOf("stage", "tactic", "evidence", "confidence"))) {
            return Validation.Invalid("record_scam_signal has unexpected or missing fields")
        }
        val stage = when (arguments.strictString("stage", 24)?.uppercase()) {
            "HOOK" -> ScamStation.HOOK
            "AUTHORITY" -> ScamStation.AUTHORITY
            "ISOLATION" -> ScamStation.ISOLATION
            "URGENCY" -> ScamStation.URGENCY
            "EXTRACTION" -> ScamStation.EXTRACTION
            else -> return Validation.Invalid("unknown scam stage")
        }
        val tactic = arguments.strictString("tactic", MAX_TACTIC_LENGTH)
            ?: return Validation.Invalid("tactic is invalid")
        val evidence = arguments.strictString("evidence", MAX_EVIDENCE_LENGTH)
            ?: return Validation.Invalid("evidence is invalid")
        val confidence = arguments.strictFiniteDouble("confidence")
            ?: return Validation.Invalid("confidence must be a finite number")
        if (confidence !in 0.0..1.0) return Validation.Invalid("confidence is outside 0..1")

        val transcriptText = transcript?.normalizedEvidence().orEmpty()
        val normalizedEvidence = evidence.normalizedEvidence()
        if (normalizedEvidence.isEmpty()) return Validation.Invalid("evidence contains no words")
        if (transcriptText.isNotEmpty() && normalizedEvidence !in transcriptText) {
            return Validation.Invalid("quoted evidence is not present in the supplied transcript")
        }
        return Validation.SignalCall(LocalEvidence(stage, tactic, evidence, confidence))
    }

    private fun promptFor(
        state: LocalCallState,
        transcript: String?,
        retryReason: String?,
    ): String = buildString {
        append("Analyze only the current opted-in call window. ")
        append("Use exactly one registered tool. Never act directly. ")
        append("Call state: turn=").append(state.turn)
        append(", hits=").append(state.consecutiveCorroboratingHits)
        append(", phase=").append(state.phase.name)
        append(", awaiting_check=").append(state.awaitingPostActionCheck).append(". ")
        if (state.evidence.isNotEmpty()) {
            append("Prior validated evidence: ")
            state.evidence.takeLast(3).joinTo(this, separator = " | ") {
                "${it.station}:${it.tactic}:${it.evidence.take(100)}"
            }
            append(". ")
        }
        transcript?.takeIf(String::isNotBlank)?.let {
            append("Transcript: ").append(it.take(1_500)).append(". ")
        }
        retryReason?.let {
            append("SELF-CHECK REQUIRED because ").append(it.take(200)).append(". ")
            append("Re-evaluate conservatively and request human review if uncertainty remains. ")
        }
        append("A warning is allowed only after two distinct corroborating hits; otherwise record evidence only.")
    }

    private sealed interface Validation {
        data class SignalCall(val evidence: LocalEvidence) : Validation
        data class NoSignalCall(val reason: String) : Validation
        data class InterventionCall(val reason: String, val severity: String) : Validation
        data class HumanReviewCall(val reason: String) : Validation
        data class Invalid(val reason: String) : Validation
    }

    private fun LocalEvidence.toSignal() = Signal(
        script = "gemma4_local_guardian",
        station = station,
        confidence = confidence,
        quote = evidence,
        name = tactic,
        counter = "Pause. Do not pay, share credentials, or install anything. Verify independently.",
        source = SignalSource.MODEL,
        tactic = tactic,
        explanation = "Gemma 4 identified this manipulation on-device from the opted-in call window.",
    )

    private companion object {
        const val TOOL_RECORD_SIGNAL = "record_scam_signal"
        const val TOOL_NO_SIGNAL = "record_no_signal"
        const val TOOL_INTERVENE = "request_safety_intervention"
        const val TOOL_HUMAN_REVIEW = "request_human_review"
        const val REQUIRED_HITS = 2
        const val SELF_CHECK_CONFIDENCE = 0.82
        const val MINIMUM_ACTIONABLE_CONFIDENCE = 0.65
        const val MAX_EVIDENCE_HISTORY = 8
        const val MAX_EVIDENCE_LENGTH = 240
        const val MAX_TACTIC_LENGTH = 80
        const val MAX_REASON_LENGTH = 240
        val ALLOWED_SEVERITIES = setOf("elevated", "critical")

        fun formatConfidence(value: Double) = "${(value * 100).toInt()}%"
    }
}

private fun JSONObject.hasExactKeys(expected: Set<String>): Boolean {
    val keys = keys().asSequence().toSet()
    return keys == expected && expected.none(::isNull)
}

private fun JSONObject.strictString(key: String, maxLength: Int): String? {
    if (!has(key) || isNull(key) || opt(key) !is String) return null
    return getString(key).trim().takeIf { it.isNotEmpty() && it.length <= maxLength }
}

private fun JSONObject.strictFiniteDouble(key: String): Double? {
    if (!has(key) || isNull(key) || opt(key) !is Number) return null
    return getDouble(key).takeIf(Double::isFinite)
}

private fun String.normalizedEvidence(): String =
    lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
