"""The Trust Meter — a caller starts at 100 and loses trust as it progresses
through the scam script's stations. Deterministic (station-weighted) so the gauge
is stable and explainable; the rich per-line tactic/explanation come from Gemini."""

_WEIGHTS = {"hook": 10, "authority": 25, "isolation": 30, "urgency": 35}


def score(stations) -> int:
    return max(0, 100 - sum(_WEIGHTS.get(s, 15) for s in stations))


def band(trust: int) -> str:
    if trust >= 70:
        return "SAFE"
    if trust >= 40:
        return "WATCH"
    if trust >= 20:
        return "RISK"
    return "HOSTILE"
