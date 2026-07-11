package `in`.kavach.app.gemma

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

class GemmaSafetyAgentTest {
    @Test
    fun requiresTwoDistinctCorroboratingHitsBeforeIntervention() {
        val backend = FakeBackend(
            signal("AUTHORITY", "fake police authority", "I am calling from CBI", 0.91),
            signal("EXTRACTION", "safe account payment", "transfer to the safe account", 0.93),
        )
        val agent = initializedAgent(backend)

        val first = agent.analyze(null, "I am calling from CBI")
        val second = agent.analyze(null, "transfer to the safe account")

        assertTrue(first is LocalAgentDecision.EvidenceRecorded)
        assertEquals(1, first.state.consecutiveCorroboratingHits)
        assertTrue(second is LocalAgentDecision.Intervene)
        assertEquals(2, second.state.consecutiveCorroboratingHits)
        assertTrue(second.state.awaitingPostActionCheck)
    }

    @Test
    fun duplicateEvidenceCannotSatisfyTwoHitGuard() {
        val backend = FakeBackend(
            signal("URGENCY", "forced urgency", "pay immediately", 0.90),
            signal("URGENCY", "forced urgency", "pay immediately", 0.94),
        )
        val agent = initializedAgent(backend)

        agent.analyze(null, "pay immediately")
        val duplicate = agent.analyze(null, "pay immediately")

        assertTrue(duplicate is LocalAgentDecision.EvidenceRecorded)
        assertEquals(1, duplicate.state.consecutiveCorroboratingHits)
        assertEquals("duplicate_evidence_ignored", duplicate.state.lastAction)
    }

    @Test
    fun ambiguousSignalRunsThinkingSelfCheckBeforeRecording() {
        val backend = FakeBackend(
            signal("ISOLATION", "secrecy", "do not tell your family", 0.72),
            signal("ISOLATION", "secrecy", "do not tell your family", 0.88),
        )
        val agent = initializedAgent(backend)

        val decision = agent.analyze(null, "do not tell your family")

        assertTrue(decision is LocalAgentDecision.EvidenceRecorded)
        assertTrue(decision.selfChecked)
        assertEquals(listOf(false, true), backend.requests.map { it.enableThinking })
    }

    @Test
    fun repeatedMalformedOrUnallowlistedOutputDefersToHuman() {
        val backend = FakeBackend(
            call("send_sms", """{"phone":"123"}"""),
            call("record_scam_signal", """{"stage":"HOOK"}"""),
        )
        val agent = initializedAgent(backend)

        val decision = agent.analyze(null, "ordinary conversation")

        assertTrue(decision is LocalAgentDecision.HumanReview)
        assertTrue(decision.selfChecked)
        assertEquals(LocalAgentPhase.HUMAN_REVIEW, decision.state.phase)
    }

    @Test
    fun interventionToolWithoutPriorHitsIsRejectedAndDeferred() {
        val backend = FakeBackend(
            call(
                "request_safety_intervention",
                """{"reason":"sounds suspicious","severity":"critical"}""",
            ),
            call(
                "request_safety_intervention",
                """{"reason":"still suspicious","severity":"critical"}""",
            ),
        )
        val agent = initializedAgent(backend)

        val decision = agent.analyze(null, "sounds suspicious")

        assertTrue(decision is LocalAgentDecision.HumanReview)
        assertTrue(decision.selfChecked)
        assertTrue(
            (decision as LocalAgentDecision.HumanReview).reason
                .contains("without two corroborating hits"),
        )
    }

    @Test
    fun postActionNoSignalCompletesCheckAndDeescalatesLocalLoop() {
        val backend = FakeBackend(
            signal("AUTHORITY", "fake official", "this is cyber police", 0.90),
            signal("EXTRACTION", "payment", "send the money now", 0.91),
            call("record_no_signal", """{"reason":"coercion stopped"}"""),
        )
        val agent = initializedAgent(backend)
        agent.analyze(null, "this is cyber police")
        agent.analyze(null, "send the money now")

        val check = agent.analyze(null, "I will verify independently")

        assertTrue(check is LocalAgentDecision.NoSignal)
        assertTrue((check as LocalAgentDecision.NoSignal).checkCompleted)
        assertEquals(0, check.state.consecutiveCorroboratingHits)
        assertFalse(check.state.awaitingPostActionCheck)
    }

    @Test
    fun resetStartsANewPersistentCallState() {
        val backend = FakeBackend(
            signal("HOOK", "fear hook", "your parcel is illegal", 0.92),
        )
        val agent = initializedAgent(backend)
        agent.analyze(null, "your parcel is illegal")

        agent.resetCall()

        assertEquals(2, agent.snapshot.callSequence)
        assertEquals(0, agent.snapshot.turn)
        assertEquals(0, agent.snapshot.consecutiveCorroboratingHits)
        assertEquals(1, backend.resetCount)
    }

    private fun initializedAgent(backend: FakeBackend) = GemmaSafetyAgent(backend).also {
        it.initialize()
    }

    private fun signal(
        stage: String,
        tactic: String,
        evidence: String,
        confidence: Double,
    ) = call(
        "record_scam_signal",
        """{"stage":"$stage","tactic":"$tactic","evidence":"$evidence","confidence":$confidence}""",
    )

    private fun call(name: String, arguments: String) = LocalModelResponse(
        toolCalls = listOf(LocalToolCall(name, arguments)),
    )

    private class FakeBackend(vararg responses: LocalModelResponse) : LocalInferenceBackend {
        private val responses = ArrayDeque(responses.toList())
        val requests = mutableListOf<LocalInferenceRequest>()
        var resetCount = 0
        override var isReady: Boolean = false
            private set

        override fun initialize() {
            isReady = true
        }

        override fun infer(request: LocalInferenceRequest): LocalModelResponse {
            requests += request
            return responses.removeFirst()
        }

        override fun resetCall() {
            resetCount += 1
        }

        override fun close() {
            isReady = false
        }
    }
}
