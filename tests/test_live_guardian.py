from __future__ import annotations

import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from core import config
from core.brain import Signal
from core.engine import Engine
from core.live_guardian import LiveGuardianSession, capability_snapshot, live_config


class _Socket:
    async def send_text(self, _text):
        pass

    async def send_bytes(self, _data):
        pass


class LiveGuardianTests(unittest.TestCase):
    def test_latest_event_model_is_locked(self):
        self.assertEqual(config.LIVE_MODEL, "gemini-3.1-flash-live-preview")
        caps = capability_snapshot()
        self.assertEqual(caps["live_model"], "gemini-3.1-flash-live-preview")
        self.assertTrue(caps["barge_in"])
        self.assertNotIn("model_path", caps["gemma"])
        self.assertEqual(
            caps["gemma_android"]["model_file"],
            "gemma-4-E2B-it.litertlm",
        )
        self.assertNotIn("model_path", caps["gemma_android"])

    def test_live_config_has_audio_transcription_and_tool(self):
        cfg = live_config()
        self.assertIsNotNone(cfg.input_audio_transcription)
        self.assertIsNotNone(cfg.output_audio_transcription)
        self.assertEqual(str(cfg.response_modalities[0].value), "AUDIO")
        names = [
            decl.name
            for tool in cfg.tools
            for decl in (tool.function_declarations or [])
        ]
        self.assertIn("report_scam_signal", names)

    def test_live_tool_arguments_are_strictly_validated(self):
        session = LiveGuardianSession(_Socket())
        session._transcript = "This is CBI. Do not disconnect or tell your family."
        session._latest_text = "Do not disconnect or tell your family."
        signal = session._validated_signal({
            "script": "digital_arrest",
            "station": "isolation",
            "confidence": 0.94,
            "tactic": "Captivity Pressure",
            "evidence": "do not disconnect",
            "explanation": "The caller is preventing independent verification.",
        })
        self.assertIsNotNone(signal)
        self.assertEqual(signal["mode"], "gemini_live")
        self.assertEqual(signal["station"], "isolation")
        self.assertIsNone(session._validated_signal({
            "script": "digital_arrest",
            "station": "not-a-stage",
            "confidence": 0.99,
            "tactic": "x",
            "explanation": "x",
        }))

    def test_external_engine_requires_corroboration_then_requests_action(self):
        with tempfile.TemporaryDirectory() as tmp, patch(
            "core.evidence.LOG", str(Path(tmp) / "evidence.jsonl")
        ):
            engine = Engine(action_mode="external", session_id="live-test")
            first = Signal(
                script="digital_arrest", name="Digital Arrest", station="isolation",
                confidence=0.9, quote="do not disconnect", counter="Pause the call.",
                tactic="Captivity Pressure", explanation="Isolation tactic.",
                tactics=["Authority Impersonation", "Captivity Pressure"],
                mode="gemini_live",
            )
            second = Signal(
                **{**first, "station": "urgency", "quote": "arrest in two hours",
                   "tactic": "Fear Induction", "tactics": [
                       "Authority Impersonation", "Captivity Pressure", "Fear Induction"
                   ]}
            )
            self.assertEqual(engine.process_signal("line one", first, online_ok=True), "ELEVATED")
            self.assertEqual(engine.process_signal("line two", second, online_ok=True), "CRITICAL")
            self.assertEqual(engine.snapshot()["state"], "INTERVENED")


if __name__ == "__main__":
    unittest.main()
