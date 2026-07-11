"""Stable brain interface with a fingerprint fallback."""

from __future__ import annotations

import logging

from .brain_offline import offline_brain
from .brain_online import online_brain
from .config import settings
from .fingerprints import match
from .signal import Signal


logger = logging.getLogger(__name__)


def analyze(transcript: str) -> tuple[Signal | None, bool]:
    preliminary = match(transcript)
    if preliminary is None:
        return None, False
    use_online = settings.mode in {"online", "auto"} and bool(settings.gemini_api_key)
    if use_online:
        try:
            return online_brain.analyze(transcript, preliminary), True
        except Exception as error:
            logger.warning("Online brain unavailable; falling back offline: %s", error)

    try:
        return offline_brain.analyze(transcript, preliminary), True
    except Exception as error:
        logger.warning("Offline brain unavailable; using fingerprint signal: %s", error)
        return preliminary, False
