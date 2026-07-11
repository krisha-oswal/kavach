"""Post-call Forensic Reveal. When a call ends (intervened), Gemini writes a short,
calm debrief: what it was, how it worked, what to do. Falls back to a templated
report offline so the panel always appears. Emits a 'forensic' event."""
from . import gemini
from .events import emit

_SEV = {"low": "low", "medium": "medium", "high": "high"}


def build(transcript, tactics, script_name, online=False):
    report = None
    if online and gemini.available():
        try:
            d = gemini.forensic(transcript, tactics, script_name)
            report = {
                "verdict": d.get("verdict", "Likely scam call."),
                "summary": d.get("summary", ""),
                "advice": d.get("advice", "Do not share money or codes. Report to 1930."),
                "severity": _SEV.get(str(d.get("severity", "high")).lower(), "high"),
                "mode": "gemini",
            }
        except Exception:
            report = None
    if report is None:
        report = {
            "verdict": f"This was a {script_name or 'scam'} attempt.",
            "summary": "The caller followed a known manipulation script — impersonating "
                       "authority, isolating you, and manufacturing urgency to extract money.",
            "advice": "Never transfer money or share OTP. Report on cybercrime.gov.in or call 1930.",
            "severity": "high",
            "mode": "offline",
        }
    report["playbook"] = tactics
    report["script"] = script_name
    emit("forensic", **report)
    return report
