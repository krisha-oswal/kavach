"""Honeypot mode — Kavach's offensive twist. Instead of only warning the victim,
Kavach PICKS UP as a rambling elderly persona and burns the scammer's most valuable
resource: minutes. Persona is dynamic (Gemini) when connected, scripted when offline."""
import time
from . import gemini
from .events import emit

_STALLS = [
    "Haan haan beta, ek minute... yeh cooker ki seeti baj rahi hai. Aap phir se boliye?",
    "Sorry beta, network thoda kharab hai. Aap kaun se department se bol rahe the?",
    "Arre main toh chashma dhoondh rahi hoon, aap dheere dheere batao na.",
    "Ek second, padosi ka kutta bhaunk raha hai... haan boliye, kitna paisa?",
    "Beta mera number kaise mila aapko? Bahut acchi Hindi bolte ho aap.",
    "Ruko ruko, main pen leke aati hoon... aap bank ka naam phir se boliye?",
    "Aap itni jaldi mein kyun ho beta? Chai piyoge? Number toh galat nahi hai na?",
]


class Honeypot:
    def __init__(self):
        self.active = False
        self.started = None
        self.i = 0

    def engage(self, script=None):
        self.active = True
        self.started = time.time()
        self.i = 0
        emit("honeypot", status="engaged", script=script)

    def disengage(self):
        wasted = self.wasted_seconds()
        self.active = False
        emit("honeypot", status="released", wasted=wasted)
        return wasted

    def wasted_seconds(self):
        return int(time.time() - self.started) if self.started else 0

    def next_line(self, last_scammer_line="", online=False, script=None):
        line = None
        if online and gemini.available():
            try:
                line = gemini.honeypot_reply(last_scammer_line, script or "a scam")
            except Exception:
                line = None
        if not line:
            line = _STALLS[self.i % len(_STALLS)]
            self.i += 1
        emit("honeypot", status="stall", line=line, wasted=self.wasted_seconds())
        return line
