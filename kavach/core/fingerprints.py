"""Cheap first-tier scam phrase matching loaded from scam_scripts.yaml."""

from __future__ import annotations

from functools import lru_cache
from pathlib import Path
import re

import yaml

from .config import ROOT_DIR
from .signal import Signal


# plain-language manipulation label per station (used when a script doesn't
# declare its own `tactic:` in scam_scripts.yaml)
_DEFAULT_TACTIC = {
    "hook": "Pretext / Bait",
    "authority": "Authority Impersonation",
    "isolation": "Isolation & Secrecy Pressure",
    "urgency": "Manufactured Urgency",
}


def _normalize(value: str) -> str:
    return re.sub(r"[^a-z0-9]+", " ", value.lower()).strip()


@lru_cache(maxsize=1)
def _rules(path: Path = ROOT_DIR / "scam_scripts.yaml") -> tuple[dict, ...]:
    with path.open("r", encoding="utf-8") as handle:
        document = yaml.safe_load(handle) or {}

    rules: list[dict] = []
    for script_id, script in document.get("scripts", {}).items():
        for station, details in script.get("stations", {}).items():
            rules.append(
                {
                    "script": script_id,
                    "name": script.get("name", script_id.replace("_", " ").title()),
                    "station": station,
                    "keywords": tuple(details.get("keywords", [])),
                    "counter": details.get("counter", "End the call and verify independently."),
                    "tactic": details.get("tactic", _DEFAULT_TACTIC.get(station, "Suspicious")),
                }
            )
    return tuple(rules)


def match(transcript: str) -> Signal | None:
    normalized = _normalize(transcript)
    if not normalized:
        return None

    candidates: list[tuple[int, int, dict]] = []
    for rule in _rules():
        hits = [keyword for keyword in rule["keywords"] if _normalize(keyword) in normalized]
        if hits:
            candidates.append((len(hits), max(map(len, hits)), rule))
    if not candidates:
        return None

    hit_count, _, rule = max(candidates, key=lambda item: (item[0], item[1]))
    return Signal(
        script=rule["script"],
        station=rule["station"],
        confidence=min(0.50 + (hit_count - 1) * 0.15, 0.90),
        quote=transcript.strip(),
        name=rule["name"],
        counter=rule["counter"],
        source="transcript",
        tactic=rule["tactic"],
    )

