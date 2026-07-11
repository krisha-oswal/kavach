"""Scam Radar — the platform angle. Seeded with realistic weekly baselines so the
panel is alive from the first call; real catches on this device nudge and re-rank.
In-memory (a real deployment would aggregate across devices)."""
from .events import emit

_BASE = [
    {"id": "digital_arrest", "name": "Digital arrest", "count": 2412, "trend": 38},
    {"id": "banking_otp", "name": "Banking OTP theft", "count": 1890, "trend": 12},
    {"id": "courier_parcel", "name": "Courier / drug parcel", "count": 1503, "trend": 21},
    {"id": "upi_receive_scam", "name": "UPI receive-money trap", "count": 970, "trend": -4},
    {"id": "lottery_prize", "name": "Lottery / KBC prize", "count": 300, "trend": -9},
]
_local = {}


def caught(script_id, name):
    if script_id:
        _local[script_id] = _local.get(script_id, 0) + 1
    emit("radar", **snapshot(highlight=script_id))


def snapshot(highlight=None):
    rows = [{**b, "count": b["count"] + _local.get(b["id"], 0), "local": _local.get(b["id"], 0)}
            for b in _BASE]
    rows.sort(key=lambda r: r["trend"], reverse=True)
    return {"rows": rows, "highlight": highlight, "caught_here": sum(_local.values())}
