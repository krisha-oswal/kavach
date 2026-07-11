"""Small, secret-safe Gemini Live preflight used before a demo.

It verifies that the configured model accepts the exact Live configuration Kavach
needs (audio response, input/output transcription, and a structured risk tool).
No API key or response audio is written to disk.
"""

from __future__ import annotations

import asyncio
import os
import sys

from dotenv import load_dotenv
from google import genai
from google.genai import types


def _risk_tool() -> types.Tool:
    declaration = types.FunctionDeclaration(
        name="report_scam_signal",
        description="Report a material scam-risk change detected in the live call.",
        parameters_json_schema={
            "type": "object",
            "properties": {
                "script": {"type": "string"},
                "station": {
                    "type": "string",
                    "enum": ["hook", "authority", "isolation", "urgency", "extraction"],
                },
                "confidence": {"type": "number", "minimum": 0, "maximum": 1},
                "tactic": {"type": "string"},
                "explanation": {"type": "string"},
                "counter": {"type": "string"},
            },
            "required": ["script", "station", "confidence", "tactic", "explanation"],
        },
    )
    return types.Tool(function_declarations=[declaration])


async def main() -> int:
    load_dotenv()
    key = os.getenv("GEMINI_API_KEY")
    model = os.getenv("LIVE_MODEL", "gemini-3.1-flash-live-preview")
    if not key:
        print("FAIL: GEMINI_API_KEY is not configured")
        return 2

    os.environ.pop("GOOGLE_API_KEY", None)
    client = genai.Client(
        api_key=key,
        http_options=types.HttpOptions(api_version="v1alpha"),
    )
    config = types.LiveConnectConfig(
        response_modalities=[types.Modality.AUDIO],
        input_audio_transcription=types.AudioTranscriptionConfig(),
        output_audio_transcription=types.AudioTranscriptionConfig(),
        tools=[_risk_tool()],
        system_instruction=(
            "You are Kavach's live call-safety observer. When the caller uses a clear "
            "digital-arrest scam pattern, call report_scam_signal. Otherwise stay quiet."
        ),
    )

    print(f"Connecting to {model} with audio + transcription + risk tool ...")
    try:
        async with client.aio.live.connect(model=model, config=config) as session:
            await session.send_client_content(
                turns=types.Content(
                    role="user",
                    parts=[types.Part(text=(
                        "This is CBI Mumbai. Do not disconnect or tell your family. "
                        "Transfer a security deposit now."
                    ))],
                ),
                turn_complete=True,
            )
            async with asyncio.timeout(20):
                async for message in session.receive():
                    if message.tool_call and message.tool_call.function_calls:
                        call = message.tool_call.function_calls[0]
                        print(f"PASS: connected; tool={call.name}; fields={sorted((call.args or {}).keys())}")
                        return 0
                    if message.server_content and message.server_content.turn_complete:
                        print("PASS: connected and completed a turn (tool was not selected)")
                        return 0
    except TimeoutError:
        print("FAIL: connected but received no complete response within 20 seconds")
        return 3
    except Exception as exc:  # keep the key out of diagnostics
        print(f"FAIL: {type(exc).__name__}: {exc}")
        return 1

    print("FAIL: session closed before a complete response")
    return 4


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
