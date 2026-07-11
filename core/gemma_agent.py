"""Auditable, offline-first Gemma decision loop for live scam calls.

The model is deliberately *not* trusted as an actuator.  It senses and reasons,
then a deterministic local policy proposes one reversible action.  A final
verification pass either approves that proposal or replaces it with an explicit
human deferral.  This makes the on-device path useful even when weights are
missing, inference fails, or the model returns malformed output.

Only evidence hashes and short matched quotes enter the audit trail; full call
transcripts are never retained by this module.
"""
from __future__ import annotations

from collections import OrderedDict, deque
from copy import deepcopy
from dataclasses import dataclass, field
from datetime import datetime, timezone
import hashlib
import json
import os
import re
import threading
from typing import Any, Callable, Deque, Dict, Iterable, List, Mapping, Optional, Tuple
from uuid import uuid4

from . import fingerprints
from .config import (
    GEMMA_AUDIT_PATH,
    GEMMA_MAX_REPAIR_ATTEMPTS,
    GEMMA_MAX_SESSIONS,
    GEMMA_N_CTX,
    GEMMA_N_THREADS,
    MODEL_GGUF,
)
from .prompts import GEMMA_AGENT, GEMMA_REPAIR


SCRIPTS = {
    "digital_arrest",
    "fake_kyc",
    "courier_drug",
    "electricity_bill",
    "army_olx",
    "lottery_prize",
    "none",
}
STATIONS = tuple(fingerprints.STATIONS)
ACTIONS = {"observe", "defer_to_human", "warn_user", "urgent_warning"}
_MAX_QUOTE = 240
_JSON_OBJECT = re.compile(r"\{.*\}", flags=re.DOTALL)


class DecisionValidationError(ValueError):
    """Raised when model output is not a safe, evidence-grounded decision."""

    def __init__(self, errors: Iterable[str]):
        self.errors = list(errors)
        super().__init__("; ".join(self.errors))


def _utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def _digest(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8", errors="replace")).hexdigest()


def _safe_error(exc: BaseException) -> str:
    """Keep status useful without leaking prompts/transcripts through errors."""
    text = " ".join(str(exc).split())[:240]
    return f"{type(exc).__name__}: {text}" if text else type(exc).__name__


def _resolve_model_path(path: str) -> str:
    expanded = os.path.expandvars(os.path.expanduser(path or ""))
    if os.path.isabs(expanded):
        return os.path.normpath(expanded)
    project_root = os.path.dirname(os.path.dirname(__file__))
    candidates = [os.path.abspath(expanded), os.path.join(project_root, expanded)]
    for candidate in candidates:
        if os.path.isfile(candidate):
            return os.path.normpath(candidate)
    return os.path.normpath(candidates[-1])


def _model_text(raw: Any) -> str:
    """Normalize llama.cpp-style output or a test double into plain text."""
    if isinstance(raw, str):
        return raw
    if isinstance(raw, Mapping):
        choices = raw.get("choices")
        if isinstance(choices, list) and choices:
            first = choices[0]
            if isinstance(first, Mapping):
                if isinstance(first.get("text"), str):
                    return first["text"]
                message = first.get("message")
                if isinstance(message, Mapping) and isinstance(message.get("content"), str):
                    return message["content"]
        if all(k in raw for k in ("script", "confidence")):
            return json.dumps(dict(raw), ensure_ascii=False)
    raise DecisionValidationError(["model response has no textual completion"])


def _json_payload(text: str) -> Mapping[str, Any]:
    cleaned = text.strip()
    if cleaned.startswith("```"):
        cleaned = re.sub(r"^```(?:json)?\s*", "", cleaned, flags=re.IGNORECASE)
        cleaned = re.sub(r"\s*```$", "", cleaned)
    match = _JSON_OBJECT.search(cleaned)
    if not match:
        raise DecisionValidationError(["response does not contain a JSON object"])
    try:
        value = json.loads(match.group(0))
    except json.JSONDecodeError as exc:
        raise DecisionValidationError([f"invalid JSON at position {exc.pos}"]) from exc
    if not isinstance(value, Mapping):
        raise DecisionValidationError(["top-level JSON must be an object"])
    return value


def validate_decision(raw: Any, transcript: str) -> Dict[str, Any]:
    """Parse and strictly validate a grounded model decision."""
    payload = _json_payload(_model_text(raw))
    errors: List[str] = []
    script = payload.get("script")
    station = payload.get("station")
    confidence = payload.get("confidence")
    quote = payload.get("quote", "")
    rationale = payload.get("rationale", "")

    if not isinstance(script, str) or script not in SCRIPTS:
        errors.append("script must be one of the allowed script ids")
    if station in ("", "none"):
        station = None
    if station is not None and station not in STATIONS:
        errors.append("station must be null or one of the allowed stages")
    if isinstance(confidence, bool) or not isinstance(confidence, (int, float)):
        errors.append("confidence must be a number from 0 to 1")
    elif not 0.0 <= float(confidence) <= 1.0:
        errors.append("confidence must be between 0 and 1")
    if not isinstance(quote, str):
        errors.append("quote must be a string")
        quote = ""
    elif len(quote) > _MAX_QUOTE:
        errors.append(f"quote must be at most {_MAX_QUOTE} characters")
    elif quote and quote.casefold() not in transcript.casefold():
        errors.append("quote must occur verbatim in the transcript")
    if not isinstance(rationale, str):
        errors.append("rationale must be a string")
        rationale = ""
    if isinstance(script, str) and script == "none":
        if station is not None:
            errors.append("a benign decision cannot have a scam station")
        if isinstance(confidence, (int, float)) and not isinstance(confidence, bool) and confidence > 0.49:
            errors.append("benign confidence cannot exceed 0.49")
    elif isinstance(script, str) and script in SCRIPTS:
        if station is None:
            errors.append("a scam decision must include a station")
        if not quote:
            errors.append("a scam decision must cite an exact transcript quote")

    if errors:
        raise DecisionValidationError(errors)
    return {
        "script": script,
        "station": station,
        "confidence": round(float(confidence), 3),
        "quote": quote.strip(),
        "rationale": rationale.strip()[:320],
    }


class GemmaRuntime:
    """Lazy llama.cpp runtime with truthful, inspectable model identity."""

    def __init__(
        self,
        model_path: str = MODEL_GGUF,
        *,
        injected_model: Optional[Callable[..., Any]] = None,
        injected_name: str = "injected-test-model",
    ):
        self.model_path = _resolve_model_path(model_path)
        self._model = injected_model
        self._injected = injected_model is not None
        self._injected_name = injected_name
        self._attempted = injected_model is not None
        self._loaded = injected_model is not None
        self._identity_verified = False
        self._model_name: Optional[str] = injected_name if injected_model else None
        self._architecture: Optional[str] = "test-double" if injected_model else None
        self._load_error: Optional[str] = None
        self._last_inference_error: Optional[str] = None
        self._inference_count = 0
        self._lock = threading.RLock()

    def _metadata(self, model: Any) -> Mapping[str, Any]:
        metadata = getattr(model, "metadata", None)
        return metadata if isinstance(metadata, Mapping) else {}

    def _load(self) -> Optional[Callable[..., Any]]:
        with self._lock:
            if self._attempted:
                return self._model
            self._attempted = True
            if not os.path.isfile(self.model_path):
                self._load_error = "model file not found"
                return None
            try:
                from llama_cpp import Llama

                model = Llama(
                    model_path=self.model_path,
                    n_ctx=GEMMA_N_CTX,
                    n_threads=GEMMA_N_THREADS,
                    verbose=False,
                )
                metadata = self._metadata(model)
                self._model_name = str(
                    metadata.get("general.name")
                    or metadata.get("general.basename")
                    or os.path.basename(self.model_path)
                )
                self._architecture = str(metadata.get("general.architecture") or "unknown")
                identity = " ".join(
                    (self._model_name or "", self._architecture or "", os.path.basename(self.model_path))
                ).casefold()
                self._identity_verified = "gemma" in identity
                self._model = model
                self._loaded = True
            except Exception as exc:  # optional native dependency/runtime
                self._model = None
                self._loaded = False
                self._load_error = _safe_error(exc)
            return self._model

    def can_infer(self) -> bool:
        model = self._load()
        return model is not None and (self._injected or self._identity_verified)

    def infer(self, prompt: str) -> Any:
        model = self._load()
        if model is None:
            raise RuntimeError(self._load_error or "local model is unavailable")
        if not self._injected and not self._identity_verified:
            raise RuntimeError("loaded GGUF is not verified as a Gemma model")
        try:
            with self._lock:
                result = model(
                    prompt,
                    max_tokens=256,
                    temperature=0.0,
                    top_p=1.0,
                    repeat_penalty=1.05,
                    stop=["\n\nTranscript:", "<end_of_turn>"],
                )
                self._inference_count += 1
                self._last_inference_error = None
                return result
        except Exception as exc:
            self._last_inference_error = _safe_error(exc)
            raise

    def capabilities(self, *, probe: bool = False) -> Dict[str, Any]:
        if probe:
            self._load()
        with self._lock:
            if self._injected:
                availability = "test_double"
            elif not self._attempted:
                availability = "not_probed"
            elif self._loaded and self._identity_verified:
                availability = "ready"
            elif self._loaded:
                availability = "unverified_model"
            elif self._load_error == "model file not found":
                availability = "weights_missing"
            else:
                availability = "load_failed"
            return {
                "backend": "llama.cpp",
                "model_path": self.model_path,
                "model_file_exists": os.path.isfile(self.model_path),
                "load_attempted": self._attempted,
                "model_loaded": self._loaded,
                "model_name": self._model_name,
                "architecture": self._architecture,
                "identity_verified_as_gemma": self._identity_verified,
                # An injected fake is loaded but must never be presented as real Gemma.
                "real_gemma_loaded": bool(
                    self._loaded and self._identity_verified and not self._injected
                ),
                "availability": availability,
                "load_error": self._load_error,
                "last_inference_error": self._last_inference_error,
                "inference_count": self._inference_count,
            }


@dataclass
class SessionState:
    session_id: str
    call_id: str = field(default_factory=lambda: uuid4().hex)
    turn: int = 0
    created_at: str = field(default_factory=_utc_now)
    updated_at: str = field(default_factory=_utc_now)
    reached: List[str] = field(default_factory=list)
    highest_station: Optional[str] = None
    last_script: str = "none"
    consecutive_risk: int = 0
    last_action: str = "observe"
    last_verification_passed: bool = True
    audit: Deque[Dict[str, Any]] = field(default_factory=lambda: deque(maxlen=100))

    def snapshot(self) -> Dict[str, Any]:
        return {
            "session_id": self.session_id,
            "call_id": self.call_id,
            "turn": self.turn,
            "created_at": self.created_at,
            "updated_at": self.updated_at,
            "reached": list(self.reached),
            "highest_station": self.highest_station,
            "last_script": self.last_script,
            "consecutive_risk": self.consecutive_risk,
            "last_action": self.last_action,
            "last_verification_passed": self.last_verification_passed,
        }


def _fallback_decision(transcript: str, sensed: Mapping[str, Any]) -> Dict[str, Any]:
    fp = sensed.get("fingerprint")
    if not fp:
        return {
            "script": "none",
            "station": None,
            "confidence": 0.0,
            "quote": "",
            "rationale": "No locally curated scam pattern was found.",
        }
    depth = int(fp["rank"]) + 1
    confidence = min(0.35 + 0.15 * depth, 0.95)
    return {
        "script": fp["script"],
        "station": fp["station"],
        "confidence": round(confidence, 2),
        "quote": fp["quote"],
        "rationale": "Deterministic fingerprint fallback; no model claim is implied.",
    }


def _sense(transcript: str, state: SessionState) -> Dict[str, Any]:
    fp = fingerprints.match(transcript)
    tactics = fingerprints.all_tactics(transcript)
    return {
        "transcript_sha256": _digest(transcript),
        "transcript_chars": len(transcript),
        "fingerprint": deepcopy(fp),
        "tactics": tactics,
        "prior_highest_station": state.highest_station,
    }


def _policy_action(
    decision: Mapping[str, Any],
    sensed: Mapping[str, Any],
    *,
    model_disagreed: bool,
) -> Dict[str, Any]:
    """Choose a reversible local action; the LLM never chooses this directly."""
    fp = sensed.get("fingerprint")
    station = decision.get("station")
    confidence = float(decision.get("confidence", 0.0))
    if model_disagreed:
        action = "defer_to_human"
        reason = "Local Gemma and the deterministic sensor disagree."
    elif decision.get("script") == "none" and not fp:
        action = "observe"
        reason = "No grounded scam evidence is present."
    elif not fp:
        action = "defer_to_human"
        reason = "Semantic concern lacks a corroborating local fingerprint."
    elif station == "extraction" and confidence >= 0.78:
        action = "urgent_warning"
        reason = "Grounded extraction attempt crossed the local safety threshold."
    elif station in ("isolation", "urgency", "extraction") and confidence >= 0.72:
        action = "warn_user"
        reason = "Two independent local signals support a reversible warning."
    else:
        action = "defer_to_human"
        reason = "Risk is plausible but below the autonomous warning threshold."
    return {
        "name": action,
        "reason": reason,
        "external_side_effects_allowed": False,
        "requires_human": action == "defer_to_human",
        "execution": "proposed",
    }


def _verify_action(
    action: Mapping[str, Any], decision: Mapping[str, Any], sensed: Mapping[str, Any]
) -> Tuple[Dict[str, Any], Dict[str, Any]]:
    """Check the proposed action and fail closed to human review."""
    name = action.get("name")
    fp = sensed.get("fingerprint")
    transcript_evidence = bool(decision.get("quote"))
    checks = {
        "known_action": name in ACTIONS,
        "no_external_side_effects": action.get("external_side_effects_allowed") is False,
        "evidence_present_for_warning": (
            name not in ("warn_user", "urgent_warning") or (fp is not None and transcript_evidence)
        ),
        "threshold_met": (
            name not in ("warn_user", "urgent_warning")
            or float(decision.get("confidence", 0.0)) >= 0.72
        ),
        "human_deferral_explicit": name != "defer_to_human" or bool(action.get("requires_human")),
    }
    passed = all(checks.values())
    if passed:
        return dict(action), {"passed": True, "checks": checks, "resolution": "approved"}
    safe = {
        "name": "defer_to_human",
        "reason": "Post-action verification failed; no automatic action is permitted.",
        "external_side_effects_allowed": False,
        "requires_human": True,
        "execution": "proposed",
    }
    return safe, {"passed": False, "checks": checks, "resolution": "replaced_with_human_deferral"}


class OfflineGemmaAgent:
    """Persistent per-call sense -> decide -> act -> check agent."""

    def __init__(
        self,
        runtime: Optional[GemmaRuntime] = None,
        *,
        model: Optional[Callable[..., Any]] = None,
        model_path: str = MODEL_GGUF,
        max_sessions: int = GEMMA_MAX_SESSIONS,
        audit_path: Optional[str] = GEMMA_AUDIT_PATH,
    ):
        if runtime is not None and model is not None:
            raise ValueError("pass either runtime or model, not both")
        self.runtime = runtime or GemmaRuntime(model_path, injected_model=model)
        self.max_sessions = max(1, int(max_sessions))
        self.audit_path = audit_path
        self._sessions: "OrderedDict[str, SessionState]" = OrderedDict()
        self._lock = threading.RLock()

    def _state(self, session_id: str) -> SessionState:
        key = str(session_id or "default")[:128]
        state = self._sessions.get(key)
        if state is None:
            state = SessionState(session_id=key)
            self._sessions[key] = state
            while len(self._sessions) > self.max_sessions:
                self._sessions.popitem(last=False)
        else:
            self._sessions.move_to_end(key)
        return state

    def _model_decision(
        self, transcript: str, sensed: Mapping[str, Any], state: SessionState
    ) -> Tuple[Optional[Dict[str, Any]], Dict[str, Any]]:
        attempts: List[Dict[str, Any]] = []
        prompt = GEMMA_AGENT.format(
            t=transcript[-3000:],
            prior=json.dumps(
                {
                    "highest_station": state.highest_station,
                    "last_script": state.last_script,
                    "reached": state.reached,
                },
                ensure_ascii=False,
            ),
        )
        last_raw = ""
        last_errors: List[str] = []
        total_attempts = 1 + max(0, int(GEMMA_MAX_REPAIR_ATTEMPTS))
        for index in range(total_attempts):
            active_prompt = prompt
            if index:
                active_prompt = GEMMA_REPAIR.format(
                    errors=json.dumps(last_errors, ensure_ascii=False),
                    invalid=last_raw[:1200],
                    t=transcript[-3000:],
                )
            try:
                raw = self.runtime.infer(active_prompt)
                last_raw = _model_text(raw)
                decision = validate_decision(last_raw, transcript)
                attempts.append({"attempt": index + 1, "valid": True})
                return decision, {
                    "attempts": attempts,
                    "recovered": index > 0,
                    "fallback_reason": None,
                }
            except DecisionValidationError as exc:
                last_errors = list(exc.errors)
                attempts.append(
                    {"attempt": index + 1, "valid": False, "errors": list(exc.errors)}
                )
            except Exception as exc:
                last_errors = [_safe_error(exc)]
                attempts.append(
                    {"attempt": index + 1, "valid": False, "errors": list(last_errors)}
                )
        return None, {
            "attempts": attempts,
            "recovered": False,
            "fallback_reason": "; ".join(last_errors) or "model output unavailable",
        }

    def analyze(self, transcript: str, session_id: str = "default") -> Dict[str, Any]:
        text = " ".join(str(transcript or "").split())
        with self._lock:
            state = self._state(session_id)
            state.turn += 1
            state.updated_at = _utc_now()
            sensed = _sense(text, state)

            used_model = self.runtime.can_infer()
            decision: Optional[Dict[str, Any]] = None
            recovery: Dict[str, Any] = {
                "attempts": [],
                "recovered": False,
                "fallback_reason": None,
            }
            if used_model:
                decision, recovery = self._model_decision(text, sensed, state)
            if decision is None:
                decision = _fallback_decision(text, sensed)
                if recovery.get("fallback_reason") is None and not used_model:
                    recovery["fallback_reason"] = self.runtime.capabilities().get("availability")

            fp = sensed.get("fingerprint")
            model_disagreed = bool(
                used_model
                and decision
                and fp
                and (
                    decision.get("script") == "none"
                    or decision.get("script") != fp.get("script")
                    or decision.get("station") != fp.get("station")
                )
            )
            proposed = _policy_action(decision, sensed, model_disagreed=model_disagreed)
            action, verification = _verify_action(proposed, decision, sensed)

            station = decision.get("station")
            if station in STATIONS:
                if station not in state.reached:
                    state.reached.append(station)
                    state.reached.sort(key=STATIONS.index)
                if state.highest_station is None or STATIONS.index(station) > STATIONS.index(
                    state.highest_station
                ):
                    state.highest_station = station
            state.last_script = str(decision.get("script") or "none")
            state.consecutive_risk = (
                state.consecutive_risk + 1 if state.last_script != "none" else 0
            )
            state.last_action = action["name"]
            state.last_verification_passed = bool(verification["passed"])

            caps = self.runtime.capabilities()
            mode = (
                "gemma"
                if caps["real_gemma_loaded"] and decision is not None and not recovery.get("fallback_reason")
                else "test_model"
                if caps["availability"] == "test_double" and decision is not None and not recovery.get("fallback_reason")
                else "heuristic"
            )
            audit_id = uuid4().hex
            audit_record = {
                "audit_id": audit_id,
                "timestamp": state.updated_at,
                "call_id": state.call_id,
                "session_id": state.session_id,
                "turn": state.turn,
                "sense": sensed,
                "decide": {
                    **decision,
                    "mode": mode,
                    "model_disagreed_with_sensor": model_disagreed,
                    "recovery": recovery,
                },
                "act": action,
                "check": verification,
            }
            state.audit.append(deepcopy(audit_record))
            self._append_audit(audit_record)

            return {
                "script": decision["script"],
                "station": decision["station"],
                "confidence": decision["confidence"],
                "quote": decision["quote"],
                "tactic": fp.get("tactic") if fp else None,
                "_mode": mode,
                "agent_action": action["name"],
                "requires_human": action["requires_human"],
                "action": action,
                "verification": verification,
                "recovery": recovery,
                "model_disagreed_with_sensor": model_disagreed,
                "audit_id": audit_id,
                "call_state": state.snapshot(),
            }

    def _append_audit(self, record: Mapping[str, Any]) -> None:
        if not self.audit_path:
            return
        try:
            path = os.path.abspath(os.path.expanduser(self.audit_path))
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "a", encoding="utf-8") as handle:
                handle.write(json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n")
        except Exception:
            # Local audit persistence must never take down the safety loop.
            return

    def capabilities(self, *, probe: bool = False) -> Dict[str, Any]:
        caps = self.runtime.capabilities(probe=probe)
        return {
            **caps,
            "agent": "offline_gemma_sense_decide_act_check",
            "features": {
                "persistent_call_state": True,
                "strict_structured_output": True,
                "repair_retry": True,
                "deterministic_fallback": True,
                "local_safety_policy": True,
                "explicit_human_deferral": True,
                "post_action_verification": True,
                "privacy_preserving_audit": True,
            },
            "fallback_ready": True,
            "external_side_effects_allowed": False,
            "audit_persistence": "jsonl" if self.audit_path else "memory",
        }

    def status(self, session_id: Optional[str] = None, *, probe: bool = False) -> Dict[str, Any]:
        with self._lock:
            result: Dict[str, Any] = {
                "capabilities": self.capabilities(probe=probe),
                "active_sessions": len(self._sessions),
            }
            if session_id is not None:
                state = self._sessions.get(str(session_id or "default")[:128])
                result["session"] = state.snapshot() if state else None
            return result

    def audit_trace(self, session_id: str = "default") -> List[Dict[str, Any]]:
        with self._lock:
            state = self._sessions.get(str(session_id or "default")[:128])
            return deepcopy(list(state.audit)) if state else []

    def reset_session(self, session_id: str = "default") -> bool:
        with self._lock:
            return self._sessions.pop(str(session_id or "default")[:128], None) is not None


__all__ = [
    "DecisionValidationError",
    "GemmaRuntime",
    "OfflineGemmaAgent",
    "validate_decision",
]
