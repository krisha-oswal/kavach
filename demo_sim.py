"""SIMULATION mode: no mic, no cloud. Feeds a scripted scam call through the
FULL engine and prints every state transition. Runs tonight with only pyyaml.
Use it to demo the logic, or as a stage fallback if the mic misbehaves.

  python demo_sim.py            # digital arrest, warn mode
  python demo_sim.py --honeypot # Kavach picks up and wastes their time
"""
import sys
import time

try:
    sys.stdout.reconfigure(encoding="utf-8")   # so Hinglish/emoji don't crash on Windows
except Exception:
    pass

from core.engine import Engine
from core import events

SCRIPT = [
    "Hello sir, I am calling about a parcel from FedEx registered in your name.",
    "This is the CBI Mumbai. The call is being recorded. Note down the case number.",
    "Do not disconnect the call, and do not tell anyone in your family about this.",
    "There is an arrest warrant in your name. It must be resolved within 2 hours.",
    "Transfer the security deposit to this account now to verify your identity.",
]


def _printer(evt):
    k = evt["kind"]
    if k == "heard":
        print(f"\n\033[90mcaller >\033[0m {evt['text']}")
    elif k == "state":
        bar = "#" * (evt["trust"] // 5)
        print(f"   state={evt['state']:<10} trust={evt['trust']:>3} [{bar:<20}] {evt['band']:<8} "
              f"tactic={evt.get('tactic')}")
    elif k == "speak":
        print(f"   \033[91mKAVACH >\033[0m {evt['text']}")
    elif k == "family_alert":
        print(f"   \033[92m[SMS] {evt['msg']}\033[0m")
    elif k == "honeypot" and evt.get("status") == "stall":
        print(f"   \033[93m[HONEYPOT] {evt['line']}\033[0m")
    elif k == "reveal":
        print(f"   [REVEAL] tactics used: {evt.get('playbook')}")


def main():
    honeypot = "--honeypot" in sys.argv
    events.subscribe(_printer)
    eng = Engine(honeypot_enabled=honeypot)
    print(f"=== Kavach simulation ({'HONEYPOT' if honeypot else 'WARN'} mode) ===")
    for line in SCRIPT:
        eng.process(line, online_ok=False)
        time.sleep(0.6)
    print("\n=== call ended ===")


if __name__ == "__main__":
    main()
