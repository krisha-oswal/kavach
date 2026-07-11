"""End-to-end phone-protocol smoke test for Gemini 3.1 Flash Live.

Usage: python scripts/live_audio_smoke.py path/to/16k-mono.wav
The local Kavach server must already be running. The script streams Android-sized
30 ms PCM frames in real time and verifies transcription plus a risk signal.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import time
import wave
from contextlib import suppress

import websockets


async def run(path: str, url: str) -> int:
    with wave.open(path, "rb") as wav:
        if (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) != (16000, 1, 2):
            raise SystemExit("WAV must be PCM16, mono, 16 kHz")
        audio = wav.readframes(wav.getnframes())

    transcripts: list[str] = []
    signals: list[dict] = []
    audio_bytes = 0
    intervention_seen = False
    intervention_at: float | None = None
    server_errors: list[str] = []
    started = time.monotonic()
    async with websockets.connect(url, max_size=4 * 1024 * 1024) as ws:
        await ws.send(json.dumps({"type": "start", "sample_rate": 16000, "language": "auto"}))

        async def send_audio() -> None:
            # 30 ms = 480 samples = 960 bytes at PCM16/16 kHz/mono.
            for offset in range(0, len(audio), 960):
                await ws.send(audio[offset: offset + 960])
                await asyncio.sleep(0.03)
            # A file stream actually pauses here. Flush cached Live VAD while
            # keeping the socket open long enough to receive tool-result audio.
            await ws.send(json.dumps({"type": "audio_stream_end"}))

        producer = asyncio.create_task(send_audio())
        deadline = started + max(35.0, len(audio) / 32000.0 + 25.0)
        while time.monotonic() < deadline:
            timeout = max(0.1, deadline - time.monotonic())
            try:
                message = await asyncio.wait_for(ws.recv(), timeout=timeout)
            except asyncio.TimeoutError:
                break
            except websockets.ConnectionClosed as exc:
                print(f"socket closed: code={exc.code} reason={exc.reason or 'none'}")
                break
            if isinstance(message, bytes):
                audio_bytes += len(message)
                continue
            payload = json.loads(message)
            kind = payload.get("type")
            if kind == "mode":
                print(f"mode={payload.get('mode')} model={payload.get('model')}")
            elif kind == "transcript" and payload.get("text"):
                transcripts.append(payload["text"])
                print(f"heard(final={bool(payload.get('final'))}):", payload["text"])
            elif kind == "signal":
                signals.append(payload)
                signal = payload.get("signal") or {}
                if payload.get("state") == "INTERVENED":
                    intervention_seen = True
                    intervention_at = intervention_at or time.monotonic()
                print(
                    "signal:", payload.get("state"), signal.get("station"),
                    signal.get("tactic"), signal.get("mode"),
                )
            elif kind == "intervention":
                intervention_seen = True
                intervention_at = intervention_at or time.monotonic()
                print("intervention:", payload.get("action"), payload.get("text"))
            elif kind == "error":
                server_errors.append(str(payload.get("message") or "unknown error"))
                print("server error:", server_errors[-1])
            if producer.done() and intervention_seen and audio_bytes:
                break
            if (
                producer.done()
                and intervention_at is not None
                and time.monotonic() - intervention_at >= 8.0
            ):
                break

        if not producer.done():
            producer.cancel()
        with suppress(asyncio.CancelledError, websockets.ConnectionClosed):
            await producer

    elapsed = time.monotonic() - started
    print(
        f"summary: {len(transcripts)} final transcript(s), {len(signals)} signal(s), "
        f"{audio_bytes} model-audio bytes, {elapsed:.1f}s"
    )
    if not transcripts:
        print("FAIL: no Live input transcription")
        return 2
    if not signals:
        print("FAIL: no validated Live risk signal")
        return 3
    if not any((s.get("signal") or {}).get("mode") == "gemini_live" for s in signals):
        print("FAIL: signal came only from fallback, not Gemini Live")
        return 4
    if intervention_seen and not audio_bytes:
        print("FAIL: intervention was requested but no Gemini Live warning audio arrived")
        return 5
    if server_errors:
        print("FAIL: Live session reported a recoverable server error")
        return 6
    print("PASS: continuous audio -> Gemini 3.1 Live -> validated signal + warning audio")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("wav")
    parser.add_argument("--url", default="ws://127.0.0.1:8000/v1/live")
    args = parser.parse_args()
    return asyncio.run(run(args.wav, args.url))


if __name__ == "__main__":
    raise SystemExit(main())
