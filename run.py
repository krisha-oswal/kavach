"""LIVE mode: real microphone -> whisper -> engine -> UI. Needs sounddevice,
webrtcvad, faster-whisper (and Gemma for full reasoning). Point the mic at the
speakerphone. UI at http://localhost:8000."""
import threading
import uvicorn
import requests

from core import audio, asr
from core.engine import Engine
from core.config import PORT

engine = None


def online_ping():
    try:
        return requests.get("https://clients3.google.com/generate_204", timeout=1).ok
    except Exception:
        return False


def _ui():
    # share the same engine instance the server uses
    import ui.server as server
    global engine
    engine = server.engine
    uvicorn.run(server.app, host="0.0.0.0", port=PORT, log_level="warning")


def main():
    t = threading.Thread(target=_ui, daemon=True)
    t.start()
    import time
    time.sleep(1.5)
    print(f"Kavach live — UI on http://localhost:{PORT}. Listening (Ctrl-C to stop).")
    for utt in audio.utterances():
        text, lang = asr.transcribe(utt)
        if not text:
            continue
        engine.process(text, lang=lang, online_ok=online_ping())


if __name__ == "__main__":
    main()
