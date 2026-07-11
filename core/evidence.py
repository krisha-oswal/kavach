"""Privacy-preserving, tamper-evident local evidence ledger.

Raw call text is not persisted by default. Each event stores a transcript digest,
length, risk metadata, and the previous row hash. The chain resumes across process
restarts and can be verified without any cloud service.
"""

from __future__ import annotations

import hashlib
import json
import os
import threading
import time
from typing import Any


LOG = os.path.join(os.path.dirname(os.path.dirname(__file__)), "evidence.jsonl")
STORE_TEXT = os.getenv("EVIDENCE_STORE_TEXT", "0") == "1"
_LOCK = threading.RLock()
_prev: str | None = None


def _canonical(value: dict[str, Any]) -> str:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def _resume_hash() -> str:
    if not os.path.isfile(LOG):
        return "GENESIS"
    try:
        with open(LOG, "rb") as handle:
            lines = [line for line in handle.read().splitlines() if line.strip()]
        if not lines:
            return "GENESIS"
        row = json.loads(lines[-1].decode("utf-8"))
        value = str(row.get("hash", ""))
        return value if len(value) == 64 else "GENESIS"
    except Exception:
        # A damaged prior file must never make the safety path unavailable. The new
        # row explicitly records the reset so verification surfaces it.
        return "GENESIS"


def _privacy_transform(entry: dict[str, Any]) -> dict[str, Any]:
    result = dict(entry)
    text = str(result.pop("text", "") or "")
    if text:
        result["transcript_sha256"] = hashlib.sha256(text.encode("utf-8")).hexdigest()
        result["transcript_chars"] = len(text)
        if STORE_TEXT:
            result["text"] = text
    return result


def record(**entry: Any) -> str:
    global _prev
    with _LOCK:
        if _prev is None:
            _prev = _resume_hash()
        row = {
            "version": 2,
            "ts": round(time.time(), 3),
            **_privacy_transform(entry),
            "prev": _prev,
        }
        row["hash"] = hashlib.sha256((_prev + _canonical(row)).encode("utf-8")).hexdigest()
        os.makedirs(os.path.dirname(LOG), exist_ok=True)
        with open(LOG, "a", encoding="utf-8", newline="\n") as handle:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")
        _prev = row["hash"]
        return _prev


def verify(path: str | None = None) -> dict[str, Any]:
    """Verify every v2 row and report legacy rows without misrepresenting them."""
    target = path or LOG
    if not os.path.isfile(target):
        return {"valid": True, "rows": 0, "v2_rows": 0, "legacy_rows": 0, "errors": []}
    expected_prev = "GENESIS"
    errors: list[dict[str, Any]] = []
    rows = v2_rows = legacy_rows = 0
    with _LOCK, open(target, encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, 1):
            if not line.strip():
                continue
            rows += 1
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                errors.append({"line": line_number, "reason": "invalid_json"})
                continue
            actual = str(row.pop("hash", ""))
            previous = str(row.get("prev", ""))
            if row.get("version") != 2:
                legacy_rows += 1
                # Legacy rows are counted but form a boundary: their stored hash is
                # still used by the first v2 row, avoiding a false continuity claim.
                expected_prev = actual if len(actual) == 64 else "GENESIS"
                continue
            v2_rows += 1
            if previous != expected_prev:
                errors.append({"line": line_number, "reason": "previous_hash_mismatch"})
            calculated = hashlib.sha256((previous + _canonical(row)).encode("utf-8")).hexdigest()
            if actual != calculated:
                errors.append({"line": line_number, "reason": "row_hash_mismatch"})
            expected_prev = actual
    return {
        "valid": not errors,
        "rows": rows,
        "v2_rows": v2_rows,
        "legacy_rows": legacy_rows,
        "errors": errors[:20],
        "raw_transcript_persisted": STORE_TEXT,
    }


def _reset_for_tests() -> None:
    global _prev
    with _LOCK:
        _prev = None
