"""The conductor. One transcript line in -> detection, trust, state, and the right
response (warn OR honeypot), plus post-call intelligence (forensic reveal, scam radar,
shareable warning card). Shared by run.py (live mic) and the server (simulation)."""
import threading
import time
import uuid
from . import brain, intervene, evidence, forensic, radar, gemini
from .state_machine import Call, STATIONS
from .honeypot import Honeypot
from .events import emit


class Engine:
    def __init__(self, autonomy=4, honeypot_enabled=False, action_mode="local",
                 session_id=None):
        self.call = Call()
        self.hp = Honeypot()
        self.autonomy = autonomy
        self.honeypot_enabled = honeypot_enabled
        self.action_mode = action_mode
        self.session_id = session_id or uuid.uuid4().hex[:12]
        self.transcript = ""
        self.online = False
        self._finished = False
        self._last_sig = None

    def set_honeypot(self, on):
        self.honeypot_enabled = bool(on)
        if not on and self.hp.active:
            self.hp.disengage()

    def process(self, text, lang="en", online_ok=False):
        if not text:
            return self.call.state
        self.online = online_ok
        self.transcript += " " + text
        emit("heard", text=text, lang=lang)

        sig = brain.analyze(self.transcript, online_ok, session_id=self.session_id)
        return self.process_signal(text="", sig=sig, lang=lang, online_ok=online_ok,
                                   transcript_already_appended=True)

    def process_signal(self, text, sig, lang="en", online_ok=False,
                       transcript_already_appended=False):
        """Apply a pre-computed signal, including Gemini Live tool calls.

        ``process`` remains the batch/offline entry point.  Live audio already has a
        structured signal from Gemini, so routing it back through a second model would
        add latency and can double-count confirmations.  This method gives both paths
        one state/action implementation.
        """
        if text and not transcript_already_appended:
            self.transcript += " " + text
            emit("heard", text=text, lang=lang)
        self.online = bool(online_ok)
        self._last_sig = sig
        state = self.call.update(sig)
        evidence.record(text=text or self.transcript[-500:], lang=lang,
                        station=sig.get("station"),
                        tactic=sig.get("tactic"), trust=self.call.trust, state=state)

        if state == "CRITICAL":
            if self.honeypot_enabled:
                self._honeypot_turn(text, sig)
            elif self.action_mode == "external":
                line = sig.get("counter") or "This appears to be a scam. Please pause the call."
                emit("intervention_request", text=line, script=sig.get("name"),
                     tactic=sig.get("tactic"), severity="critical")
                self.call.state = "INTERVENED"
            else:
                intervene.run_ladder(sig, autonomy=self.autonomy)
                self.call.state = "INTERVENED"
        elif self.hp.active:
            self._honeypot_turn(text, sig)
        return state

    @property
    def last_signal(self):
        return self._last_sig

    def snapshot(self):
        """Serializable state used by the phone and projection UI."""
        return {
            "state": self.call.state,
            "trust": self.call.trust,
            "reached": [s for s in STATIONS if s in self.call.reached],
            "signal": dict(self._last_sig or {}),
        }

    def end(self):
        """Explicit hang-up (honeypot demos) -> finish + release."""
        if self.hp.active:
            self.hp.disengage()
        if self._last_sig and not self._finished:
            self._finish(self._last_sig)

    def _honeypot_turn(self, last_line, sig):
        if not self.hp.active:
            self.hp.engage(script=sig.get("name"))
            emit("speak", text="Kavach has taken the call — stalling the scammer.")
            self._spawn_card(sig)   # start the card early; it is slow
        line = self.hp.next_line(last_line, online=self.online, script=sig.get("script"))
        intervene.speak(line)

    def _finish(self, sig):
        if self._finished:
            return
        self._finished = True
        radar.caught(sig.get("script"), sig.get("name"))
        if self.online:
            threading.Thread(
                target=forensic.build,
                args=(self.transcript, sig.get("tactics", []), sig.get("name")),
                kwargs={"online": True},
                daemon=True,
            ).start()
        else:
            forensic.build(self.transcript, sig.get("tactics", []), sig.get("name"),
                           online=False)
        self._spawn_card(sig)

    def _spawn_card(self, sig):
        if not (self.online and gemini.available()):
            return

        def _job():
            try:
                path = gemini.warning_card(sig.get("quote") or sig.get("name", ""),
                                           sig.get("counter", ""))
                emit("card", url="/" + path.split("static/")[-1] + f"?t={int(time.time())}")
            except Exception:
                pass

        threading.Thread(target=_job, daemon=True).start()
