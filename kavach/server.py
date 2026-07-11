"""Local-only API used by the Android hackathon client."""

from __future__ import annotations

from fastapi import FastAPI, HTTPException, Query, Request
from pydantic import BaseModel, Field
from starlette.concurrency import run_in_threadpool

from core.asr import asr
from core.brain import analyze as analyze_transcript


app = FastAPI(title="Kavach local backend", version="0.1.0")

# The demo / operator console (Trust Meter, playbook, honeypot, forensic, radar).
# Mounted at /console; shares the same enriched brain + scam_scripts.yaml as the
# Android client. Optional — a failed import must never take the phone API down.
try:
    from console.app import console_app
    app.mount("/console", console_app)
except Exception as _console_error:  # pragma: no cover
    import logging
    logging.getLogger(__name__).warning("Console UI unavailable: %s", _console_error)


class AnalyzeRequest(BaseModel):
    transcript: str = Field(min_length=1, max_length=4_000)


@app.get("/health")
def health() -> dict[str, str]:
    return {"status": "ok"}


@app.post("/v1/transcribe")
async def transcribe(
    request: Request,
    language: str | None = Query(default=None, min_length=2, max_length=8),
) -> dict[str, str | float | None]:
    content_type = request.headers.get("content-type", "").split(";", 1)[0]
    if content_type != "audio/wav":
        raise HTTPException(status_code=415, detail="Expected Content-Type: audio/wav")

    payload = await request.body()
    if not payload or len(payload) > 10 * 1024 * 1024:
        raise HTTPException(status_code=413, detail="Audio payload must be between 1 byte and 10 MB")

    try:
        result = await run_in_threadpool(asr.transcribe_wav, payload, language)
    except ValueError as error:
        raise HTTPException(status_code=400, detail=str(error)) from error

    return {
        "transcript": result.text,
        "language": result.language,
        "duration_seconds": result.duration_seconds,
    }


@app.post("/v1/analyze")
async def analyze(request: AnalyzeRequest) -> dict:
    signal, used_model = await run_in_threadpool(analyze_transcript, request.transcript)
    return {
        "signal": signal.to_dict() if signal else None,
        "used_model": used_model,
    }
