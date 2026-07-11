"""Connected brain — real Gemini analysis (PS1). Returns the same dict shape as
brain_offline.analyze(), plus 'explanation'. Raises on any failure so the router
falls straight back to on-device Gemma/rules."""
from . import gemini


def analyze_once(transcript):
    d = gemini.analyst(transcript)          # raises if unavailable / errored
    return {
        "script": d.get("script", "none"),
        "station": d.get("station"),
        "confidence": float(d.get("confidence", 0.0)),
        "quote": "",
        "explanation": d.get("explanation", ""),
        "tactic": d.get("tactic"),
        "_mode": "gemini",
    }
