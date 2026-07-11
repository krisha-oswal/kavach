package `in`.kavach.app.domain

enum class CallRisk {
    BENIGN,
    ELEVATED,
    CRITICAL,
    INTERVENED,
}

data class CallRiskSnapshot(
    val risk: CallRisk,
    val signal: Signal?,
    val observedStations: Set<ScamStation>,
    val consecutiveCriticalConfirmations: Int,
    val callerTrusted: Boolean,
)

