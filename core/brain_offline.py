"""Stable facade for Kavach's on-device Gemma safety agent.

Existing callers can keep using ``analyze(transcript)``.  New callers should pass a
per-call ``session_id`` and may inspect ``capabilities()``, ``status()``, and the
privacy-preserving ``audit_trace()``.  ``real_gemma_loaded`` is true only when a
llama.cpp GGUF was loaded and its identity was verified as Gemma; heuristic fallback
is always labelled as such.
"""
from __future__ import annotations

from typing import Any, Dict, List, Optional

from .gemma_agent import GemmaRuntime, OfflineGemmaAgent


_agent = OfflineGemmaAgent()


def analyze(transcript: str, session_id: str = "default") -> Dict[str, Any]:
    """Run one offline sense -> decide -> act -> check turn."""
    return _agent.analyze(transcript, session_id=session_id)


def capabilities(probe: bool = False) -> Dict[str, Any]:
    """Return truthful runtime/agent capabilities; ``probe=True`` tries model load."""
    return _agent.capabilities(probe=probe)


def status(session_id: Optional[str] = None, probe: bool = False) -> Dict[str, Any]:
    """Return runtime status and, when requested, persistent per-call state."""
    return _agent.status(session_id=session_id, probe=probe)


def audit_trace(session_id: str = "default") -> List[Dict[str, Any]]:
    """Return an isolated copy of the bounded audit trace for one call."""
    return _agent.audit_trace(session_id=session_id)


def reset_session(session_id: str = "default") -> bool:
    """Forget one completed call and its in-memory audit records."""
    return _agent.reset_session(session_id=session_id)


def _get_llm():
    """Compatibility shim for diagnostics; prefer ``capabilities`` in new code."""
    return _agent.runtime._load()


def _heuristic(transcript: str) -> Dict[str, Any]:
    """Compatibility helper that guarantees deterministic fallback-only analysis."""
    agent = OfflineGemmaAgent(runtime=GemmaRuntime(model_path="__missing_model__.gguf"))
    return agent.analyze(transcript, session_id="compat-heuristic")


__all__ = [
    "analyze",
    "audit_trace",
    "capabilities",
    "reset_session",
    "status",
]
