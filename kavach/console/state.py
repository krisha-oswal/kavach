"""Console risk state — mirrors the Android CallRiskMachine so the console and the
phone agree: CRITICAL once three stations are seen (or a very strong signal), and
INTERVENED after two consecutive critical confirmations. Emits a rich 'state' event."""
from . import trust
from .events import emit

STATIONS = ["hook", "authority", "isolation", "urgency"]


class Call:
    def __init__(self):
        self.state = "BENIGN"
        self.streak = 0
        self.stations = set()

    def update(self, signal):
        self.stations.add(signal.station)
        t = trust.score(self.stations)
        critical = len(self.stations) >= 3 or signal.confidence >= 0.85
        if critical:
            self.streak += 1
            new = "INTERVENED" if self.streak >= 2 else "CRITICAL"
        else:
            self.streak = 0
            new = "ELEVATED"
        if self.state == "INTERVENED":
            new = "INTERVENED"
        self.state = new
        emit("state",
             state=self.state,
             station=signal.station,
             reached=[s for s in STATIONS if s in self.stations],
             script=signal.name,
             tactic=signal.tactic,
             explanation=signal.explanation,
             trust=t,
             band=trust.band(t),
             mode=signal.source)
        return self.state, t
