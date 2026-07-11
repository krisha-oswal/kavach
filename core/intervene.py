"""The intervention ladder: silent -> spoken interjection -> family alert.
TTS is lazy (pyttsx3) so simulation mode runs without it — the spoken line is
always emitted as an event so the UI shows it regardless."""
import requests
from .config import SMS_GATEWAY
from .events import emit

_tts = None
_tts_tried = False


def _voice():
    global _tts, _tts_tried
    if _tts_tried:
        return _tts
    _tts_tried = True
    try:
        import pyttsx3
        _tts = pyttsx3.init()
    except Exception:
        _tts = None
    return _tts


def speak(text):
    emit("speak", text=text)
    v = _voice()
    if v is not None:
        try:
            v.say(text)
            v.runAndWait()
        except Exception:
            pass


def alert_family(msg):
    if SMS_GATEWAY:
        try:
            requests.post(SMS_GATEWAY, json={"text": msg}, timeout=3)
        except Exception:
            pass
    emit("family_alert", msg=msg)


def run_ladder(sig, autonomy=4):
    line = sig.get("counter") or "This looks like a scam. Please hang up."
    if autonomy >= 3:
        speak("Rukiye. " + line)
    if autonomy >= 4:
        alert_family("Possible scam in progress: " + str(sig.get("name")))
    emit("intervened", counter=line, script=sig.get("name"), tactic=sig.get("tactic"))
    return line
