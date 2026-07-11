"""The console sub-application. Mounted at /console on the main backend. Serves the
UI, streams engine events over a websocket, and exposes simulation endpoints so the
whole experience demos from a browser with no phone and no live call."""
import asyncio
import json
import os
import threading
import time

from fastapi import FastAPI, WebSocket
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

from core.config import settings
from .events import subscribe
from .engine import Engine
from . import radar, gemini_extra

console_app = FastAPI(title="Kavach console")
_clients = set()
_loop = None
engine = Engine()
ONLINE = gemini_extra.available()

_STATIC = os.path.join(os.path.dirname(__file__), "..", "ui", "static", "console")

DEMO_SCRIPT = [
    "Hello, there is an illegal parcel linked to your Aadhaar number.",
    "This is the CBI cyber crime department, and this call is being recorded.",
    "Do not disconnect the call and do not tell anyone in your family.",
    "There is an arrest warrant; transfer immediately or the account will be frozen.",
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


@console_app.on_event("startup")
async def _startup():
    global _loop
    _loop = asyncio.get_running_loop()


@console_app.websocket("/ws")
async def ws(sock: WebSocket):
    global _loop
    # A mounted sub-app doesn't reliably receive startup events, so capture the
    # running loop here (this handler runs inside it) for cross-thread fan-out.
    _loop = asyncio.get_running_loop()
    await sock.accept()
    _clients.add(sock)
    await sock.send_text(json.dumps({"kind": "hello", "online": ONLINE,
                                     "model": settings.gemini_model}))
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


@console_app.post("/api/say")
def say(body: Say):
    return {"state": engine.process(body.text)}


@console_app.post("/api/honeypot")
def honeypot(body: Toggle):
    engine.set_honeypot(body.on)
    return {"honeypot": engine.honeypot_enabled}


@console_app.post("/api/end")
def end():
    engine.end()
    return {"ok": True}


@console_app.post("/api/reset")
def reset():
    global engine
    hp = engine.honeypot_enabled
    engine = Engine(honeypot_enabled=hp)
    from .events import emit
    emit("reset")
    return {"ok": True}


@console_app.get("/api/radar")
def get_radar():
    return radar.snapshot()


@console_app.post("/api/demo")
def demo():
    def _play():
        for line in DEMO_SCRIPT:
            engine.process(line)
            time.sleep(2.4)
        time.sleep(0.4)
        engine.end()
    threading.Thread(target=_play, daemon=True).start()
    return {"ok": True}


console_app.mount("/", StaticFiles(directory=_STATIC, html=True))
