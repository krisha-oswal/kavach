"""The dual-brain router. Cheap fingerprint pass first; if it fires, spend a
reasoning pass — Gemini when connected (rich: confidence + explanation + tactic),
on-device Gemma/rules when not. Same Signal either way; pull the network and the
same analyze() keeps working. That is the airplane-mode beat, in one function."""
from . import fingerprints, brain_offline, gemini


class Signal(dict):
    pass


def _fallback_explanation(fp):
    return f"The caller is using {fp['tactic'].lower()} — a scripted move, not a real emergency."


def analyze(transcript, online_ok=False, session_id="default"):
    fp = fingerprints.match(transcript)
    if fp is None:
        return Signal(script="none", name=None, station=None, confidence=0.0,
                      quote="", counter="", tactic=None, explanation=None,
                      tactics=fingerprints.all_tactics(transcript), mode="idle")

    explanation = None
    if online_ok and gemini.available():
        try:
            d = brain_online.analyze_once(transcript)
            explanation = d.get("explanation")
        except Exception:
            d = brain_offline.analyze(transcript, session_id=session_id)
    else:
        d = brain_offline.analyze(transcript, session_id=session_id)

    if not explanation:
        explanation = _fallback_explanation(fp)

    station = d.get("station") if d.get("station") in fingerprints.STATIONS else fp["station"]
    return Signal(
        script=fp["script"], name=fp["name"], station=station,
        confidence=max(d.get("confidence", 0), 0.5),
        quote=d.get("quote") or fp["quote"], counter=fp["counter"],
        tactic=d.get("tactic") or fp["tactic"], explanation=explanation,
        tactics=fingerprints.all_tactics(transcript),
        mode=d.get("_mode", "gemma"),
    )


# late import to avoid cycle
from . import brain_online  # noqa: E402
