"""Gemini 3.1 Flash Live bridge for the Android guardian.

The phone sends 16 kHz mono PCM16 frames over a local WebSocket.  This module
forwards them immediately to Gemini Live (30 ms frames, no turn-sized buffering),
relays input transcription and model audio, and validates structured risk tool calls
before they are allowed to change Kavach's state.

The API key stays on the companion backend; it is never embedded in the APK.
"""

from __future__ import annotations

import asyncio
import json
import os
import time
import uuid
from contextlib import suppress
from typing import Any

from google import genai
from google.genai import types

from . import brain_offline, config, fingerprints
from .brain import Signal
from .engine import Engine


LIVE_SYSTEM_INSTRUCTION = """You are Kavach, a live safety observer on an Indian
phone call. Listen continuously to the audible conversation in Hindi, Hinglish, or
English. You are not a general voice assistant.

Scam calls progress through these stages: hook, authority, isolation, urgency,
extraction. Call report_scam_signal whenever clear audible evidence materially changes
the stage or manipulation tactic. Use the caller's words as evidence. Acoustic stress
or urgency may corroborate language but must never be the sole reason for a scam flag.

False-positive rules:
- Ordinary greetings, legitimate appointments, delivery coordination, and bank calls
  without coercion, secrecy, OTP/PIN requests, remote-access requests, or transfer
  demands are not scams.
- Never invent a stage or quote. Confidence below 0.55 is observation-only.
- A consequential intervention requires isolation/extraction evidence or repeated,
  corroborating signals. Kavach's local state machine makes the final decision.

After a tool response: if speak_now is true, immediately say exactly the supplied
counter in a calm, firm voice, then wait. If speak_now is false, stay silent and keep
listening. If the person speaks while you respond, stop immediately and listen; they
must be able to interrupt you. Never ask for private information and never impersonate
police, a bank, or a government agency."""


SCRIPTS = [
    "digital_arrest",
    "fake_kyc",
    "courier_drug",
    "electricity_bill",
    "army_olx",
    "lottery_prize",
    "other_scam",
]
STATIONS = ["hook", "authority", "isolation", "urgency", "extraction"]


def _risk_tool() -> types.Tool:
    declaration = types.FunctionDeclaration(
        name="report_scam_signal",
        description=(
            "Record a material scam-risk signal heard in the live call. Call again only "
            "when the stage, tactic, or evidence changes."
        ),
        behavior=types.Behavior.BLOCKING,
        parameters_json_schema={
            "type": "object",
            "properties": {
                "script": {"type": "string", "enum": SCRIPTS},
                "station": {"type": "string", "enum": STATIONS},
                "confidence": {"type": "number", "minimum": 0, "maximum": 1},
                "tactic": {"type": "string", "maxLength": 80},
                "evidence": {"type": "string", "maxLength": 220},
                "explanation": {"type": "string", "maxLength": 220},
                "counter": {"type": "string", "maxLength": 180},
            },
            "required": [
                "script",
                "station",
                "confidence",
                "tactic",
                "evidence",
                "explanation",
            ],
        },
        response_json_schema={
            "type": "object",
            "properties": {
                "accepted": {"type": "boolean"},
                "reason": {"type": "string"},
                "duplicate": {"type": "boolean"},
                "state": {"type": "string"},
                "trust": {"type": "number"},
                "speak_now": {"type": "boolean"},
                "counter": {"type": "string"},
            },
            "required": ["accepted", "speak_now"],
        },
    )
    return types.Tool(function_declarations=[declaration])


def live_config() -> types.LiveConnectConfig:
    """Configuration supported by the event's latest 3.1 Live preview model."""
    return types.LiveConnectConfig(
        response_modalities=[types.Modality.AUDIO],
        input_audio_transcription=types.AudioTranscriptionConfig(),
        output_audio_transcription=types.AudioTranscriptionConfig(),
        realtime_input_config={
            "automatic_activity_detection": {
                "disabled": False,
                "prefix_padding_ms": 40,
                "silence_duration_ms": 450,
            },
            "activity_handling": "START_OF_ACTIVITY_INTERRUPTS",
        },
        system_instruction=LIVE_SYSTEM_INSTRUCTION,
        tools=[_risk_tool()],
        temperature=0.1,
    )


def live_available() -> bool:
    return bool(config.USE_GEMINI and config.GEMINI_KEY and config.LIVE_MODEL)


def capability_snapshot() -> dict[str, Any]:
    local = {}
    with suppress(Exception):
        local = brain_offline.capabilities()
    # This object is returned over HTTP to the judge projection.  Runtime status is
    # useful there; a workstation's absolute path (and a stale private .env value)
    # is not.  Keep the internal capability object unchanged for diagnostics.
    local.pop("model_path", None)
    local["role"] = "optional_desktop_fallback"
    litert_path = os.path.abspath(config.GEMMA_LITERT_MODEL)
    return {
        "gemini_live": live_available(),
        "live_model": config.LIVE_MODEL,
        "live_api_version": "v1alpha",
        "input_audio": "pcm_s16le/16000/mono",
        "output_audio": "pcm_s16le/24000/mono",
        "barge_in": True,
        "gemma": local,
        "gemma_android": {
            "model_id": "litert-community/gemma-4-E2B-it-litert-lm",
            "model_file": os.path.basename(litert_path),
            "model_file_exists": os.path.isfile(litert_path),
            "runtime": "LiteRT-LM",
            "entirely_offline": True,
        },
    }


class LiveGuardianSession:
    def __init__(self, websocket, *, model: str | None = None):
        self.websocket = websocket
        self.model = model or config.LIVE_MODEL
        self.session_id = uuid.uuid4().hex[:12]
        self.engine = Engine(action_mode="external", session_id=self.session_id)
        self._client_send_lock = asyncio.Lock()
        self._gemini_send_lock = asyncio.Lock()
        self._closed = asyncio.Event()
        self._transcript = ""
        self._latest_text = ""
        self._tool_epoch = 0
        self._tool_since_transcript = False
        self._last_tool_signature: tuple[Any, ...] | None = None
        self._last_tool_time = 0.0
        self._fallback_tasks: set[asyncio.Task] = set()

    async def send_json(self, payload: dict[str, Any]) -> None:
        async with self._client_send_lock:
            await self.websocket.send_text(json.dumps(payload, ensure_ascii=False))

    async def send_audio(self, pcm24k: bytes) -> None:
        async with self._client_send_lock:
            await self.websocket.send_bytes(pcm24k)

    async def run(self) -> None:
        if not live_available():
            await self.send_json({
                "type": "error",
                "message": "Gemini Live is not configured; switching to the local path.",
                "recoverable": True,
            })
            await self.websocket.close(code=1013)
            return

        # Avoid google-genai selecting an unrelated ambient key.
        os.environ.pop("GOOGLE_API_KEY", None)
        client = genai.Client(
            api_key=config.GEMINI_KEY,
            http_options=types.HttpOptions(api_version="v1alpha"),
        )
        try:
            async with client.aio.live.connect(model=self.model, config=live_config()) as live:
                await self.send_json({
                    "type": "mode",
                    "mode": "gemini_live",
                    "model": self.model,
                    "session_id": self.session_id,
                })
                await self.send_json({
                    "type": "audio_format",
                    "encoding": "pcm_s16le",
                    "sample_rate": 24000,
                    "channels": 1,
                })
                upstream = asyncio.create_task(self._phone_to_gemini(live))
                downstream = asyncio.create_task(self._gemini_to_phone(live))
                done, pending = await asyncio.wait(
                    {upstream, downstream}, return_when=asyncio.FIRST_COMPLETED
                )
                for task in pending:
                    task.cancel()
                for task in pending:
                    with suppress(asyncio.CancelledError):
                        await task
                for task in done:
                    exc = task.exception()
                    if exc:
                        raise exc
                if not self._closed.is_set():
                    raise RuntimeError("Gemini Live stream ended unexpectedly")
        except Exception as exc:
            if not self._closed.is_set():
                with suppress(Exception):
                    detail = str(exc).replace(str(config.GEMINI_KEY or ""), "[redacted]")[:240]
                    await self.send_json({
                        "type": "error",
                        "message": f"Live session ended: {type(exc).__name__}: {detail}",
                        "recoverable": True,
                    })
                # A proper retryable close lets Android switch to its bounded local
                # path immediately and reconnect without reporting a protocol crash.
                with suppress(Exception):
                    await self.websocket.close(
                        code=1013,
                        reason="Gemini Live unavailable; retrying",
                    )
        finally:
            self._closed.set()
            for task in self._fallback_tasks:
                task.cancel()
            self.engine.end()
            with suppress(Exception):
                await self.websocket.close(code=1000)

    async def _phone_to_gemini(self, live) -> None:
        while not self._closed.is_set():
            message = await self.websocket.receive()
            kind = message.get("type")
            if kind == "websocket.disconnect":
                self._closed.set()
                return
            audio = message.get("bytes")
            if audio is not None:
                if not audio or len(audio) > 32_000:
                    continue
                async with self._gemini_send_lock:
                    await live.send_realtime_input(
                        audio=types.Blob(data=audio, mime_type="audio/pcm;rate=16000")
                    )
                continue
            raw = message.get("text")
            if not raw:
                continue
            try:
                payload = json.loads(raw)
            except json.JSONDecodeError:
                continue
            command = payload.get("type")
            if command == "stop":
                async with self._gemini_send_lock:
                    await live.send_realtime_input(audio_stream_end=True)
                self._closed.set()
                return
            if command == "audio_stream_end":
                # Required by the Live API when a mic/file stream pauses for more
                # than a second. Unlike ``stop``, this flushes VAD without ending
                # the bidirectional session, so warning audio can still arrive.
                async with self._gemini_send_lock:
                    await live.send_realtime_input(audio_stream_end=True)
                continue
            if command == "activity_start":
                async with self._gemini_send_lock:
                    await live.send_realtime_input(activity_start=types.ActivityStart())
            elif command == "activity_end":
                async with self._gemini_send_lock:
                    await live.send_realtime_input(activity_end=types.ActivityEnd())

    async def _gemini_to_phone(self, live) -> None:
        while not self._closed.is_set():
            received_any = False
            async for message in live.receive():
                received_any = True
                await self._handle_live_message(live, message)
                if self._closed.is_set():
                    return
            if not received_any:
                await asyncio.sleep(0.01)

    async def _handle_live_message(self, live, message) -> None:
        content = message.server_content
        if content:
            if content.interrupted:
                await self.send_json({"type": "interruption", "interrupted": True})

            transcript = content.input_transcription
            if transcript and transcript.text:
                # Gemini 3.1 Flash Live currently emits one complete transcription per
                # VAD utterance but may omit the optional ``finished`` field. Treat an
                # omitted flag as final; only an explicit false remains interim.
                finished = transcript.finished is not False
                await self.send_json({
                    "type": "transcript",
                    "text": transcript.text,
                    "final": finished,
                })
                if finished:
                    self._latest_text = transcript.text.strip()
                    if self._latest_text:
                        self._transcript = (self._transcript + " " + self._latest_text).strip()
                        if self._tool_since_transcript:
                            self._tool_since_transcript = False
                        else:
                            self._schedule_local_fallback(self._latest_text, self._tool_epoch)

            output = content.output_transcription
            if output and output.text:
                await self.send_json({
                    "type": "intervention",
                    "text": output.text,
                    "action": "live_audio",
                    "severity": "critical",
                    "final": bool(output.finished),
                })

            if content.model_turn:
                for part in content.model_turn.parts or []:
                    inline = part.inline_data
                    if inline and inline.data and (inline.mime_type or "").startswith("audio/"):
                        await self.send_audio(inline.data)

        if message.tool_call and message.tool_call.function_calls:
            responses = []
            for call in message.tool_call.function_calls:
                response = await self._handle_tool_call(call)
                responses.append(types.FunctionResponse(
                    id=call.id,
                    name=call.name,
                    response=response,
                ))
            if responses:
                async with self._gemini_send_lock:
                    await live.send_tool_response(function_responses=responses)

    async def _handle_tool_call(self, call) -> dict[str, Any]:
        if call.name != "report_scam_signal":
            return {"accepted": False, "reason": "tool not allowlisted", "speak_now": False}
        args = dict(call.args or {})
        signal = self._validated_signal(args)
        if signal is None:
            return {"accepted": False, "reason": "invalid risk signal", "speak_now": False}

        signature = (signal.get("station"), signal.get("tactic"), signal.get("quote"))
        now = time.monotonic()
        if signature == self._last_tool_signature and now - self._last_tool_time < 4.0:
            return {"accepted": True, "duplicate": True, "speak_now": False}
        self._last_tool_signature = signature
        self._last_tool_time = now
        self._tool_epoch += 1
        self._tool_since_transcript = True

        self.engine.process_signal(
            text=self._latest_text,
            sig=signal,
            lang="auto",
            online_ok=True,
        )
        snapshot = self.engine.snapshot()
        await self.send_json({"type": "signal", **snapshot})
        speak_now = snapshot["state"] == "INTERVENED"
        counter = signal.get("counter") or "Rukiye. Yeh scam ho sakta hai. Call rok dijiye."
        if speak_now:
            await self.send_json({
                "type": "intervention",
                "text": counter,
                # Android gives native Live audio a short lead, then speaks this
                # exact counter with local TTS if audio is interrupted/unavailable.
                "action": "speak",
                "severity": "critical",
            })
        return {
            "accepted": True,
            "state": snapshot["state"],
            "trust": snapshot["trust"],
            "speak_now": speak_now,
            "counter": counter,
        }

    def _validated_signal(self, args: dict[str, Any]) -> Signal | None:
        station = str(args.get("station", "")).strip().lower()
        script = str(args.get("script", "")).strip().lower()
        tactic = str(args.get("tactic", "")).strip()[:80]
        evidence = str(args.get("evidence", "")).strip()[:220]
        explanation = str(args.get("explanation", "")).strip()[:220]
        try:
            confidence = max(0.0, min(float(args.get("confidence", 0)), 1.0))
        except (TypeError, ValueError):
            return None
        if station not in STATIONS or script not in SCRIPTS or not tactic or not explanation:
            return None
        if confidence < 0.45:
            return None

        fp = fingerprints.match(self._transcript)
        tactics = fingerprints.all_tactics(self._transcript)
        if tactic and tactic not in tactics:
            tactics.append(tactic)
        name = fp.get("name") if fp else script.replace("_", " ").title()
        counter = str(args.get("counter", "")).strip()[:180]
        if not counter and fp:
            counter = fp.get("counter", "")
        if not counter:
            counter = "Pause the call. Do not share an OTP, PIN, or transfer money."
        return Signal(
            script=script,
            name=name,
            station=station,
            confidence=confidence,
            quote=evidence or (fp.get("quote", "") if fp else self._latest_text[:180]),
            counter=counter,
            tactic=tactic,
            explanation=explanation,
            tactics=tactics,
            mode="gemini_live",
        )

    def _schedule_local_fallback(self, text: str, tool_epoch: int) -> None:
        task = asyncio.create_task(self._local_fallback(text, tool_epoch))
        self._fallback_tasks.add(task)
        task.add_done_callback(self._fallback_tasks.discard)

    async def _local_fallback(self, text: str, tool_epoch: int) -> None:
        # Give the Live tool call a short lead. If it does not arrive, the offline agent
        # still protects the user; the UI reports the real source rather than pretending.
        await asyncio.sleep(0.9)
        if self._closed.is_set() or self._tool_epoch != tool_epoch:
            return
        await asyncio.to_thread(self.engine.process, text, "auto", False)
        signal = self.engine.last_signal
        if signal and signal.get("station"):
            await self.send_json({"type": "signal", **self.engine.snapshot()})
