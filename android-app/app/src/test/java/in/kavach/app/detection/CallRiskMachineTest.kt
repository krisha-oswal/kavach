package `in`.kavach.app.detection

import `in`.kavach.app.domain.CallRisk
import `in`.kavach.app.domain.ScamStation
import `in`.kavach.app.domain.Signal
import org.junit.Assert.assertEquals
import org.junit.Test

class CallRiskMachineTest {
    private val detector = FingerprintDetector()

    @Test
    fun escalatesThenIntervenesAfterTwoCriticalConfirmations() {
        val machine = CallRiskMachine()

        assertEquals(CallRisk.ELEVATED, machine.update(signal("illegal parcel")).risk)
        assertEquals(CallRisk.ELEVATED, machine.update(signal("this is the CBI")).risk)
        assertEquals(CallRisk.CRITICAL, machine.update(signal("do not disconnect")).risk)
        assertEquals(CallRisk.INTERVENED, machine.update(signal("transfer immediately")).risk)
    }

    @Test
    fun trustedCallerNeverTriggersIntervention() {
        val machine = CallRiskMachine(trustedCallers = setOf("+91 98765 43210"))

        machine.update(signal("illegal parcel"), "+919876543210")
        machine.update(signal("this is the CBI"), "+919876543210")
        machine.update(signal("do not disconnect"), "+919876543210")
        val result = machine.update(signal("transfer immediately"), "+919876543210")

        assertEquals(CallRisk.CRITICAL, result.risk)
        assertEquals(true, result.callerTrusted)
    }

    @Test
    fun benignGapBreaksConsecutiveCriticalConfirmations() {
        val machine = CallRiskMachine()
        machine.update(signal("illegal parcel"))
        machine.update(signal("this is the CBI"))
        machine.update(signal("do not disconnect"))

        machine.update(null)
        val result = machine.update(signal("transfer immediately"))

        assertEquals(CallRisk.CRITICAL, result.risk)
        assertEquals(1, result.consecutiveCriticalConfirmations)
    }

    @Test
    fun highConfidenceVisualSignalCountsAsCriticalConfirmation() {
        val machine = CallRiskMachine()
        val visualSignal = Signal(
            script = "visual_tell",
            station = ScamStation.ISOLATION,
            confidence = 0.90,
            quote = "The police logo is mirrored.",
            name = "Visual inconsistency",
            counter = "The call setup appears staged.",
        )

        assertEquals(CallRisk.CRITICAL, machine.update(visualSignal).risk)
        assertEquals(CallRisk.INTERVENED, machine.update(visualSignal).risk)
    }

    @Test
    fun upstreamCorroboratedDecisionCanInterveneWithoutRecountingEvidence() {
        val machine = CallRiskMachine()

        val result = machine.updateCorroborated(signal("transfer immediately"))

        assertEquals(CallRisk.INTERVENED, result.risk)
        assertEquals(2, result.consecutiveCriticalConfirmations)
    }

    private fun signal(text: String) = requireNotNull(detector.analyze(text))
}

