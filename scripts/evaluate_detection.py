"""Run a small, transparent offline safety evaluation.

This is not presented as population-scale accuracy. It is a reproducible hackathon
regression set covering six scam families plus deliberately tricky benign calls.
"""

from __future__ import annotations

import json
import statistics
import sys
import time
from pathlib import Path

import yaml

# Keep the documented ``python scripts/evaluate_detection.py`` invocation working
# without asking judges to manage PYTHONPATH manually.
ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from core.engine import Engine


def main() -> int:
    cases = yaml.safe_load((ROOT / "tests" / "eval_cases.yaml").read_text(encoding="utf-8"))["cases"]
    tp = fp = tn = fn = 0
    rows = []
    latencies = []
    for case in cases:
        engine = Engine(action_mode="external", session_id=f"eval-{case['id']}")
        started = time.perf_counter()
        for turn in case["turns"]:
            engine.process(turn, online_ok=False)
        elapsed_ms = (time.perf_counter() - started) * 1000
        latencies.append(elapsed_ms / max(1, len(case["turns"])))
        predicted = engine.call.state in {"CRITICAL", "INTERVENED"}
        expected = bool(case["scam"])
        if predicted and expected:
            tp += 1
        elif predicted and not expected:
            fp += 1
        elif not predicted and expected:
            fn += 1
        else:
            tn += 1
        rows.append({
            "id": case["id"], "expected_scam": expected, "predicted_scam": predicted,
            "state": engine.call.state, "mode": (engine.last_signal or {}).get("mode"),
            "latency_ms_per_turn": round(latencies[-1], 2),
        })

    precision = tp / (tp + fp) if tp + fp else 0.0
    recall = tp / (tp + fn) if tp + fn else 0.0
    specificity = tn / (tn + fp) if tn + fp else 0.0
    accuracy = (tp + tn) / len(cases)
    ordered = sorted(latencies)
    p95 = ordered[min(len(ordered) - 1, int(len(ordered) * 0.95))]
    report = {
        "scope": "curated hackathon regression set; not a population accuracy claim",
        "cases": len(cases), "tp": tp, "fp": fp, "tn": tn, "fn": fn,
        "precision": round(precision, 3), "recall": round(recall, 3),
        "specificity": round(specificity, 3), "accuracy": round(accuracy, 3),
        "median_ms_per_turn": round(statistics.median(latencies), 2),
        "p95_ms_per_turn": round(p95, 2), "rows": rows,
    }
    print(json.dumps(report, indent=2))
    return 0 if fp == 0 and fn == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
