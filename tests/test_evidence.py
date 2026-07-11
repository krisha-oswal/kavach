from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from core import evidence


class EvidenceLedgerTests(unittest.TestCase):
    def test_chain_is_valid_and_text_is_not_persisted(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(
            evidence, "LOG", str(Path(tmp) / "evidence.jsonl")
        ), patch.object(evidence, "STORE_TEXT", False):
            evidence._reset_for_tests()
            evidence.record(text="my OTP is 123456", state="ELEVATED")
            evidence.record(text="transfer now", state="CRITICAL")
            result = evidence.verify()
            self.assertTrue(result["valid"])
            self.assertEqual(result["v2_rows"], 2)
            rows = [json.loads(line) for line in Path(evidence.LOG).read_text().splitlines()]
            self.assertNotIn("text", rows[0])
            self.assertEqual(rows[0]["transcript_chars"], len("my OTP is 123456"))
            self.assertNotIn("123456", Path(evidence.LOG).read_text())

    def test_tampering_is_detected(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(
            evidence, "LOG", str(Path(tmp) / "evidence.jsonl")
        ):
            evidence._reset_for_tests()
            evidence.record(text="first", state="ELEVATED")
            path = Path(evidence.LOG)
            row = json.loads(path.read_text())
            row["state"] = "BENIGN"
            path.write_text(json.dumps(row) + "\n", encoding="utf-8")
            result = evidence.verify()
            self.assertFalse(result["valid"])
            self.assertEqual(result["errors"][0]["reason"], "row_hash_mismatch")


if __name__ == "__main__":
    unittest.main()
