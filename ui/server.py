"""FastAPI server: serves the console UI, streams events over a websocket, and
exposes simulation endpoints so the whole product demos from the browser with no
microphone. Uses real Gemini when a key is present (falls back to on-device)."""
import asyncio
import io
import json
import threading
import time
import wave

from fastapi import FastAPI, HTTPException, Request, WebSocket
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

from core.events import subscribe
from core.engine import Engine
from core import brain, evidence, gemini, live_guardian, radar

app = FastAPI()
_clients = set()
_loop = None
engine = Engine()

ONLINE = gemini.available()

DEMO_SCRIPT = [
    "Hello sir, I am calling about a parcel from FedEx registered in your name.",
    "This is the CBI, Mumbai. The call is being recorded, note the case number.",
    "Do not disconnect the call and do not tell anyone in your family.",
    "There is an arrest warrant. It must be resolved within 2 hours.",
    "Transfer the security deposit to this account to verify your identity.",
]


def _fanout(evt):
    if _loop is None:
        return
    for ws in list(_clients):
        try:
            asyncio.run_coroutine_threadsafe(ws.send_text(json.dumps(evt)), _loop)
        except Exception:
            pass


subscribe(_fanout)


@app.on_event("startup")
async def _startup():
    global _loop
    _loop = asyncio.get_running_loop()


@app.websocket("/ws")
async def ws(sock: WebSocket):
    await sock.accept()
    _clients.add(sock)
    # prime the client with mode + the radar baseline
    await sock.send_text(json.dumps({"kind": "hello", "online": ONLINE}))
    await sock.send_text(json.dumps({"kind": "radar", **radar.snapshot()}))
    try:
        while True:
            await sock.receive_text()
    except Exception:
        _clients.discard(sock)


class Say(BaseModel):
    text: str


class Toggle(BaseModel):
    on: bool


class AnalyzeRequest(BaseModel):
    transcript: str


@app.post("/api/say")
def say(body: Say):
    return {"state": engine.process(body.text, online_ok=ONLINE)}


@app.post("/api/honeypot")
def honeypot(body: Toggle):
    engine.set_honeypot(body.on)
    return {"honeypot": engine.honeypot_enabled}


@app.post("/api/end")
def end():
    engine.end()
    return {"ok": True}


@app.post("/api/reset")
def reset():
    global engine
    hp = engine.honeypot_enabled
    engine = Engine(honeypot_enabled=hp)
    from core.events import emit
    emit("reset")
    return {"ok": True}


@app.get("/api/radar")
def get_radar():
    return radar.snapshot()


@app.get("/api/capabilities")
def capabilities():
    """Truthful status surface used by the phone and the judge-mode projection."""
    return live_guardian.capability_snapshot()


@app.get("/api/evidence/verify")
def verify_evidence():
    """Return chain integrity only; never expose call content over HTTP."""
    return evidence.verify()


@app.post("/v1/transcribe")
async def transcribe_audio(request: Request):
    """Compatibility ASR path when a Live WebSocket cannot be established.

    Android sends a complete mono/16-bit/16-kHz WAV utterance. Raw audio remains on
    the local companion and is discarded after transcription.
    """
    body = await request.body()
    if not body or len(body) > 10 * 1024 * 1024:
        raise HTTPException(status_code=413, detail="audio payload is empty or too large")
    try:
        with wave.open(io.BytesIO(body), "rb") as wav:
            if wav.getnchannels() != 1 or wav.getsampwidth() != 2:
                raise ValueError("expected mono 16-bit PCM")
            if wav.getframerate() != 16000:
                raise ValueError("expected a 16 kHz sample rate")
            frames = wav.readframes(wav.getnframes())
            frame_count = wav.getnframes()
    except (wave.Error, ValueError) as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc

    try:
        import numpy as np
        from core import asr

        audio = np.frombuffer(frames, dtype="<i2").astype(np.float32) / 32768.0
        text, language = await asyncio.to_thread(asr.transcribe, audio)
    except Exception as exc:
        raise HTTPException(
            status_code=503,
            detail=f"local ASR unavailable: {type(exc).__name__}",
        ) from exc
    return {
        "transcript": text,
        "language": language,
        "duration_seconds": round(frame_count / 16000.0, 3),
        "retained": False,
    }


@app.post("/v1/analyze")
async def analyze_transcript(body: AnalyzeRequest):
    """Compatibility analysis endpoint used by the Android HTTP fallback."""
    text = body.transcript.strip()
    if not text:
        raise HTTPException(status_code=400, detail="transcript is empty")
    signal = await asyncio.to_thread(brain.analyze, text, ONLINE)
    if not signal.get("station"):
        return {"signal": None}
    payload = dict(signal)
    mode = payload.get("mode", "rules")
    payload["source"] = (
        "online" if str(mode).startswith("gemini")
        else "model" if str(mode).startswith("gemma")
        else "transcript"
    )
    return {"signal": payload}


@app.websocket("/v1/live")
async def live_guardian_socket(sock: WebSocket):
    """Phone PCM -> Gemini 3.1 Flash Live -> validated risk/action events."""
    await sock.accept()
    await live_guardian.LiveGuardianSession(sock).run()


@app.post("/api/demo")
def demo():
    def _play():
        for line in DEMO_SCRIPT:
            engine.process(line, online_ok=ONLINE)
            time.sleep(2.4)
        time.sleep(0.5)
        engine.end()
    threading.Thread(target=_play, daemon=True).start()
    return {"ok": True}


app.mount("/", StaticFiles(directory="ui/static", html=True))
