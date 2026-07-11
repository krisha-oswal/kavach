"""The console conductor. One transcript line in -> shared-brain analysis (with
Gemini explanation + tactic), trust, state, and the right response (warn OR
honeypot), plus post-call intelligence (forensic reveal, scam radar, warning card).
Reuses core.brain so the console and the Android app share one brain and one
scam-script file."""
import os
import threading
import time

from core.brain import analyze as brain_analyze

from . import forensic, radar, gemini_extra, trust
from .state import Call
from .honeypot import Honeypot
from .events import emit

_CARD_PATH = os.path.join(os.path.dirname(__file__), "..", "ui", "static", "console", "card.png")


class Engine:
    def __init__(self, honeypot_enabled=False):
        self.call = Call()
        self.hp = Honeypot()
        self.honeypot_enabled = honeypot_enabled
        self.transcript = ""
        self.tactics = []
        self._finished = False
        self._last = None

    def set_honeypot(self, on):
        self.honeypot_enabled = bool(on)
        if not on and self.hp.active:
            self.hp.disengage()

    def process(self, text):
        if not text:
            return self.call.state
        self.transcript += " " + text
        emit("heard", text=text)

        signal, _used = brain_analyze(self.transcript)
        if signal is None:
            return self.call.state
        self._last = signal
        if signal.tactic and signal.tactic not in self.tactics:
            self.tactics.append(signal.tactic)

        state, _ = self.call.update(signal)

        if state in ("CRITICAL", "INTERVENED"):
            if self.honeypot_enabled:
                self._honeypot_turn(text, signal)
            elif state == "INTERVENED":
                emit("speak", text="Rukiye. " + signal.counter)
                self._finish(signal)
        elif self.hp.active:
            self._honeypot_turn(text, signal)
        return state

    def end(self):
        if self.hp.active:
            self.hp.disengage()
        if self._last and not self._finished:
            self._finish(self._last)

    def _honeypot_turn(self, last_line, signal):
        if not self.hp.active:
            self.hp.engage(script=signal.name)
            emit("speak", text="Kavach has taken the call — stalling the scammer.")
            self._spawn_card(signal)
        line = self.hp.next_line(last_line, script=signal.script)
        emit("speak", text=line)

    def _finish(self, signal):
        if self._finished:
            return
        self._finished = True
        radar.caught(signal.script, signal.name)
        forensic.build(self.transcript, self.tactics, signal.name,
                       online=gemini_extra.available())
        self._spawn_card(signal)

    def _spawn_card(self, signal):
        if not gemini_extra.available():
            return

        def _job():
            try:
                path = gemini_extra.warning_card(signal.quote or signal.name,
                                                 signal.counter, _CARD_PATH)
                emit("card", url=f"/console/{os.path.basename(path)}?t={int(time.time())}")
            except Exception:
                pass

        threading.Thread(target=_job, daemon=True).start()
