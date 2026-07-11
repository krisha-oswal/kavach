"""Post-call Forensic Reveal. Gemini writes a calm debrief; falls back to a
templated report offline so the panel always appears. Emits a 'forensic' event."""
from . import gemini_extra
from .events import emit


def build(transcript, tactics, script_name, online=True):
    report = None
    if online and gemini_extra.available():
        try:
            d = gemini_extra.forensic(transcript, tactics, script_name)
            report = {
                "verdict": d.get("verdict", "Likely scam call."),
                "summary": d.get("summary", ""),
                "advice": d.get("advice", "Do not share money or codes. Report to 1930."),
                "severity": str(d.get("severity", "high")).lower(),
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
