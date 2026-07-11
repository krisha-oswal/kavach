"""The cheap pass: substring-match the transcript against known scam scripts.
Near-zero cost; decides whether to wake the reasoning model."""
import os
import yaml

_PATH = os.path.join(os.path.dirname(os.path.dirname(__file__)), "scam_scripts.yaml")
_S = yaml.safe_load(open(_PATH, encoding="utf-8"))
STATIONS = _S["meta"]["stations"]
_TACTICS = _S.get("tactics", {})
_OVERRIDES = _S.get("tactic_overrides", {})
_BENIGN_OVERRIDES = tuple(_S.get("meta", {}).get("benign_overrides", ()))


def _has_benign_override(text):
    return any(phrase in text[-360:] for phrase in _BENIGN_OVERRIDES)


def tactic_for(station, text):
    """Return the manipulation tactic label for a matched line."""
    t = text.lower()
    for kw, label in _OVERRIDES.items():
        if kw in t:
            return label
    return _TACTICS.get(station, "Suspicious")


def match(text):
    """Best {script,name,station,rank,quote,counter,tactic} in the transcript, or None.
    'Best' = the furthest-along station reached, which is the current threat level."""
    t = text.lower()
    # Only recent, explicit safety language can cancel the cheap sensor. Gemini/Gemma
    # still see the full call, but this prevents stale words such as "OTP" from
    # accumulating two false confirmations after a legitimate caller says not to share.
    if _has_benign_override(t):
        return None
    best = None
    for sc in _S["scripts"]:
        for station, markers in sc["markers"].items():
            for m in markers:
                if m in t:
                    rank = STATIONS.index(station)
                    if best is None or rank > best["rank"]:
                        best = {
                            "script": sc["id"], "name": sc["name"],
                            "station": station, "rank": rank,
                            "quote": m, "counter": sc["counter"],
                            "tactic": tactic_for(station, t),
                        }
    return best


def all_tactics(text):
    """Every distinct tactic present so far — drives the Trust Meter decay."""
    t = text.lower()
    if _has_benign_override(t):
        return []
    found = []
    for sc in _S["scripts"]:
        for station, markers in sc["markers"].items():
            for m in markers:
                if m in t:
                    lab = tactic_for(station, m)
                    if lab not in found:
                        found.append(lab)
    return found
