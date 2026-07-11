"""Environment-backed settings shared by Kavach modules."""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

try:
    from dotenv import load_dotenv
except ImportError:  # Allows basic repository checks before dependencies are installed.
    load_dotenv = None


ROOT_DIR = Path(__file__).resolve().parents[1]
if load_dotenv is not None:
    load_dotenv(ROOT_DIR / ".env")


def _csv(name: str) -> tuple[str, ...]:
    return tuple(item.strip() for item in os.getenv(name, "").split(",") if item.strip())


@dataclass(frozen=True, slots=True)
class Settings:
    mode: str = os.getenv("KAVACH_MODE", "offline").lower()
    gguf_model_path: Path = ROOT_DIR / os.getenv("GGUF_MODEL_PATH", "models/gemma.gguf")
    whisper_model: str = os.getenv("WHISPER_MODEL", "small")
    whisper_device: str = os.getenv("WHISPER_DEVICE", "cpu")
    whisper_compute_type: str = os.getenv("WHISPER_COMPUTE_TYPE", "int8")
    gemini_api_key: str = os.getenv("GEMINI_API_KEY", "")
    # gemini-3.5-flash gives the richest structured read + plain-language
    # explanation; thinking is disabled at call sites for speed + reliability.
    gemini_model: str = os.getenv("GEMINI_MODEL", "gemini-3.5-flash")
    gemini_live_model: str = os.getenv("GEMINI_LIVE_MODEL", "")
    gemini_vision_model: str = os.getenv("GEMINI_VISION_MODEL", "")
    trusted_callers: tuple[str, ...] = _csv("TRUSTED_CALLERS")
    family_phone_number: str = os.getenv("FAMILY_PHONE_NUMBER", "")

    def __post_init__(self) -> None:
        if self.mode not in {"offline", "online", "auto"}:
            raise ValueError("KAVACH_MODE must be one of: offline, online, auto")


settings = Settings()
