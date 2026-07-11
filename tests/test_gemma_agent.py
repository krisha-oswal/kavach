"""Weight-free tests for the offline Gemma sense/decide/act/check loop."""
import json
import os
import tempfile
import unittest

from core.gemma_agent import GemmaRuntime, OfflineGemmaAgent, validate_decision


def completion(payload):
    text = payload if isinstance(payload, str) else json.dumps(payload)
    return {"choices": [{"text": text}]}


class QueueModel:
    """Small llama.cpp test double: each call consumes one response/exception."""

    def __init__(self, *items):
        self.items = list(items)
        self.calls = []

    def __call__(self, prompt, **kwargs):
        self.calls.append({"prompt": prompt, "kwargs": kwargs})
        if not self.items:
            raise AssertionError("fake model was called more times than expected")
        item = self.items.pop(0)
        if isinstance(item, BaseException):
            raise item
        return completion(item)


class ValidationTests(unittest.TestCase):
    def test_rejects_ungrounded_quote(self):
        with self.assertRaisesRegex(ValueError, "verbatim"):
            validate_decision(
                completion(
                    {
                        "script": "digital_arrest",
                        "station": "authority",
                        "confidence": 0.9,
                        "quote": "invented police claim",
                        "rationale": "authority",
                    }
                ),
                "ordinary service call",
            )

    def test_accepts_strict_benign_shape(self):
        result = validate_decision(
            completion(
                {
                    "script": "none",
                    "station": None,
                    "confidence": 0.1,
                    "quote": "",
                    "rationale": "No pressure or request.",
                }
            ),
            "Your appointment is tomorrow.",
        )
        self.assertEqual(result["script"], "none")


class OfflineGemmaAgentTests(unittest.TestCase):
    def test_missing_weights_are_truthful_and_fallback_is_ready(self):
        missing = os.path.join(tempfile.gettempdir(), "definitely-missing-kavach-gemma.gguf")
        runtime = GemmaRuntime(model_path=missing)
        agent = OfflineGemmaAgent(runtime=runtime)

        caps = agent.capabilities(probe=True)
        self.assertFalse(caps["model_loaded"])
        self.assertFalse(caps["real_gemma_loaded"])
        self.assertEqual(caps["availability"], "weights_missing")
        self.assertTrue(caps["fallback_ready"])

        result = agent.analyze(
            "CBI says do not disconnect and transfer to verify", session_id="fallback-call"
        )
        self.assertEqual(result["_mode"], "heuristic")
        self.assertEqual(result["script"], "digital_arrest")
        self.assertEqual(result["station"], "extraction")
        self.assertEqual(result["agent_action"], "urgent_warning")
        self.assertTrue(result["verification"]["passed"])

    def test_fake_model_never_claims_to_be_real_gemma(self):
        fake = QueueModel(
            {
                "script": "digital_arrest",
                "station": "authority",
                "confidence": 0.81,
                "quote": "CBI",
                "rationale": "The caller claims police authority.",
            }
        )
        agent = OfflineGemmaAgent(model=fake)
        result = agent.analyze("This is CBI calling", session_id="fake-call")

        self.assertEqual(result["_mode"], "test_model")
        self.assertFalse(agent.capabilities()["real_gemma_loaded"])
        self.assertEqual(agent.capabilities()["availability"], "test_double")

    def test_invalid_json_is_repaired_once(self):
        fake = QueueModel(
            "I think this is a scam but here is no JSON",
            {
                "script": "digital_arrest",
                "station": "isolation",
                "confidence": 0.88,
                "quote": "do not disconnect",
                "rationale": "The caller isolates the victim.",
            },
        )
        agent = OfflineGemmaAgent(model=fake)
        result = agent.analyze("CBI says do not disconnect", session_id="repair-call")

        self.assertEqual(result["_mode"], "test_model")
        self.assertTrue(result["recovery"]["recovered"])
        self.assertEqual(len(result["recovery"]["attempts"]), 2)
        self.assertEqual(len(fake.calls), 2)
        self.assertIn("Validation errors", fake.calls[1]["prompt"])

    def test_transient_inference_error_recovers(self):
        fake = QueueModel(
            RuntimeError("temporary local inference failure"),
            {
                "script": "fake_kyc",
                "station": "extraction",
                "confidence": 0.93,
                "quote": "OTP",
                "rationale": "The caller requests an OTP.",
            },
        )
        agent = OfflineGemmaAgent(model=fake)
        result = agent.analyze("Calling from your bank, share OTP", session_id="retry-call")

        self.assertEqual(result["_mode"], "test_model")
        self.assertTrue(result["recovery"]["recovered"])
        self.assertEqual(result["agent_action"], "urgent_warning")

    def test_repeated_bad_outputs_fail_closed_to_deterministic_fallback(self):
        fake = QueueModel(
            {
                "script": "digital_arrest",
                "station": "extraction",
                "confidence": 0.99,
                "quote": "send every password",
                "rationale": "invented",
            },
            "still not json",
        )
        agent = OfflineGemmaAgent(model=fake)
        result = agent.analyze("This is CBI, do not disconnect", session_id="bad-output")

        self.assertEqual(result["_mode"], "heuristic")
        self.assertEqual(result["station"], "isolation")
        self.assertIsNotNone(result["recovery"]["fallback_reason"])
        self.assertEqual(len(result["recovery"]["attempts"]), 2)

    def test_model_sensor_disagreement_explicitly_defers_to_human(self):
        fake = QueueModel(
            {
                "script": "fake_kyc",
                "station": "authority",
                "confidence": 0.86,
                "quote": "CBI",
                "rationale": "Possible impersonation.",
            }
        )
        agent = OfflineGemmaAgent(model=fake)
        result = agent.analyze("This is CBI", session_id="disagreement")

        self.assertTrue(result["model_disagreed_with_sensor"])
        self.assertEqual(result["agent_action"], "defer_to_human")
        self.assertTrue(result["requires_human"])

    def test_benign_call_observes_and_does_not_retain_transcript(self):
        unique_text = "Your dental appointment is tomorrow at four, reference ZXQ901."
        fake = QueueModel(
            {
                "script": "none",
                "station": None,
                "confidence": 0.08,
                "quote": "",
                "rationale": "Routine scheduling call.",
            }
        )
        agent = OfflineGemmaAgent(model=fake)
        result = agent.analyze(unique_text, session_id="benign")

        self.assertEqual(result["agent_action"], "observe")
        self.assertFalse(result["requires_human"])
        trace = agent.audit_trace("benign")
        self.assertEqual(len(trace), 1)
        self.assertNotIn(unique_text, json.dumps(trace))
        self.assertEqual(trace[0]["sense"]["transcript_chars"], len(unique_text))
        self.assertEqual(len(trace[0]["sense"]["transcript_sha256"]), 64)

    def test_session_state_persists_and_isolated_calls_do_not_leak(self):
        fake = QueueModel(
            {
                "script": "digital_arrest",
                "station": "authority",
                "confidence": 0.78,
                "quote": "CBI",
                "rationale": "Authority claim.",
            },
            {
                "script": "digital_arrest",
                "station": "isolation",
                "confidence": 0.9,
                "quote": "do not disconnect",
                "rationale": "Isolation pressure.",
            },
            {
                "script": "none",
                "station": None,
                "confidence": 0.05,
                "quote": "",
                "rationale": "Routine call.",
            },
        )
        agent = OfflineGemmaAgent(model=fake)
        agent.analyze("CBI", session_id="call-a")
        second = agent.analyze("CBI says do not disconnect", session_id="call-a")
        agent.analyze("Appointment reminder", session_id="call-b")

        a = agent.status("call-a")["session"]
        b = agent.status("call-b")["session"]
        self.assertEqual(a["turn"], 2)
        self.assertEqual(a["highest_station"], "isolation")
        self.assertEqual(a["reached"], ["authority", "isolation"])
        self.assertEqual(second["call_state"]["consecutive_risk"], 2)
        self.assertEqual(b["turn"], 1)
        self.assertIsNone(b["highest_station"])
        self.assertNotEqual(a["call_id"], b["call_id"])


if __name__ == "__main__":
    unittest.main()
