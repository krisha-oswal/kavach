"""Risk state machine. Fuses three signals into one call state:
  - station reached (how far into the script),
  - the Trust Meter (how much manipulation has stacked),
  - a 2-hit confirmation guard (kills false positives).
Emits rich 'state' events the UI renders as the subway map + trust gauge."""
from . import trust
from .config import CONFIRM_HITS, CRITICAL_TRUST
from .events import emit

STATIONS = ["hook", "authority", "isolation", "urgency", "extraction"]
INTERVENE_FROM = STATIONS.index("isolation")


class Call:
    def __init__(self, caller="unknown"):
        self.caller = caller
        self.state = "BENIGN"
        self.streak = 0
        self.reached = set()
        self.trust = 100

    def update(self, sig):
        st = sig.get("station")
        if st:
            self.reached.add(st)
        idx = STATIONS.index(st) if st in STATIONS else -1

        # trust decays with every distinct tactic seen so far
        self.trust = trust.score(sig.get("tactics", []))

        deep = idx >= INTERVENE_FROM
        hostile = self.trust <= CRITICAL_TRUST
        critical_now = deep and (hostile or sig.get("confidence", 0) >= 0.75)
        self.streak = self.streak + 1 if critical_now else 0

        if self.state == "BENIGN" and idx >= 0:
            self.state = "ELEVATED"
        if self.streak >= CONFIRM_HITS and self.state != "INTERVENED":
            self.state = "CRITICAL"

        emit("state",
             state=self.state,
             station=st,
             reached=[s for s in STATIONS if s in self.reached],
             script=sig.get("name"),
             tactic=sig.get("tactic"),
             explanation=sig.get("explanation"),
             tactics=sig.get("tactics", []),
             trust=self.trust,
             band=trust.band(self.trust),
             mode=sig.get("mode", "offline"))
        return self.state
