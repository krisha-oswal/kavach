"""Scam Radar — the platform angle. Every caught script feeds a live tally so Kavach
shows what's circulating, not just the one call. Seeded with realistic weekly baselines
(public I4C-style trends) so the panel is alive from the first call; real catches nudge
the counts and re-rank. In-memory (a real deployment would aggregate across devices)."""
from .events import emit

# name, id, this-week baseline, week-over-week trend %
_BASE = [
    {"id": "digital_arrest", "name": "Digital Arrest", "count": 2412, "trend": 38},
    {"id": "fake_kyc", "name": "KYC / Account Freeze", "count": 1890, "trend": 12},
    {"id": "courier_drug", "name": "Courier / Drug Parcel", "count": 1503, "trend": 21},
    {"id": "army_olx", "name": "Army Buyer (UPI)", "count": 970, "trend": -4},
    {"id": "electricity_bill", "name": "Electricity Cut-off", "count": 640, "trend": 7},
    {"id": "lottery_prize", "name": "Lottery / KBC Prize", "count": 300, "trend": -9},
]
_local = {}   # id -> catches on THIS device this session


def caught(script_id, name):
    _local[script_id] = _local.get(script_id, 0) + 1
    emit("radar", **snapshot(highlight=script_id))


def snapshot(highlight=None):
    rows = []
    for b in _BASE:
        rows.append({**b,
                     "count": b["count"] + _local.get(b["id"], 0) * 1,
                     "local": _local.get(b["id"], 0)})
    rows.sort(key=lambda r: r["trend"], reverse=True)
    return {"rows": rows, "highlight": highlight,
            "caught_here": sum(_local.values())}
