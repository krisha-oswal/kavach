package `in`.kavach.app.detection

import `in`.kavach.app.domain.CallRisk
import `in`.kavach.app.domain.CallRiskSnapshot
import `in`.kavach.app.domain.ScamStation
import `in`.kavach.app.domain.Signal

/**
 * Stateful false-positive guard.
 *
 * A call reaches CRITICAL only after three different scam-script stations are
 * observed (or one exceptionally strong multimodal/model signal). Intervention
 * requires two consecutive critical confirmations and is disabled for trusted
 * callers.
 */
class CallRiskMachine(
    trustedCallers: Collection<String> = emptySet(),
    private val confirmationsRequired: Int = 2,
) {
    private val trustedCallers = trustedCallers.map(::normalizePhone).filter(String::isNotBlank).toSet()
    private val stations = linkedSetOf<ScamStation>()
    private var consecutiveCritical = 0
    private var risk = CallRisk.BENIGN

    init {
        require(confirmationsRequired > 0) { "confirmationsRequired must be positive" }
    }

    fun update(signal: Signal?, callerNumber: String? = null): CallRiskSnapshot {
        val callerTrusted = callerNumber?.let(::normalizePhone) in trustedCallers

        if (signal == null) {
            consecutiveCritical = 0
            return snapshot(null, callerTrusted)
        }

        stations += signal.station
        val criticalEvidence = stations.size >= 3 || signal.confidence >= 0.85

        if (criticalEvidence) {
            consecutiveCritical += 1
            risk = if (!callerTrusted && consecutiveCritical >= confirmationsRequired) {
                CallRisk.INTERVENED
            } else {
                CallRisk.CRITICAL
            }
        } else {
            consecutiveCritical = 0
            risk = CallRisk.ELEVATED
        }

        return snapshot(signal, callerTrusted)
    }

    /**
     * Accepts an intervention decision from an upstream agent that has already validated two
     * distinct corroborating observations. Trusted-caller protection still applies here.
     */
    fun updateCorroborated(signal: Signal, callerNumber: String? = null): CallRiskSnapshot {
        val callerTrusted = callerNumber?.let(::normalizePhone) in trustedCallers
        stations += signal.station
        consecutiveCritical = confirmationsRequired
        risk = if (callerTrusted) CallRisk.CRITICAL else CallRisk.INTERVENED
        return snapshot(signal, callerTrusted)
    }

    fun reset() {
        stations.clear()
        consecutiveCritical = 0
        risk = CallRisk.BENIGN
    }

    private fun snapshot(signal: Signal?, callerTrusted: Boolean) = CallRiskSnapshot(
        risk = risk,
        signal = signal,
        observedStations = stations.toSet(),
        consecutiveCriticalConfirmations = consecutiveCritical,
        callerTrusted = callerTrusted,
    )

    private companion object {
        fun normalizePhone(value: String): String = value.filter(Char::isDigit)
    }
}

