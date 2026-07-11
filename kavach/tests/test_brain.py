from __future__ import annotations

from types import SimpleNamespace

from core import brain
from core.fingerprints import match


def test_fingerprints_ignore_benign_text() -> None:
    assert match("Hello beta, khana khaya?") is None


def test_fingerprints_detect_isolation() -> None:
    signal = match("This is CBI. Do not disconnect the call.")

    assert signal is not None
    assert signal.script == "digital_arrest"
    assert signal.station == "isolation"


def test_brain_falls_back_when_model_is_unavailable(monkeypatch) -> None:
    def fail(*_args, **_kwargs):
        raise FileNotFoundError("test model missing")

    monkeypatch.setattr(brain.offline_brain, "analyze", fail)
    signal, used_model = brain.analyze("Do not tell anyone and stay on the call")

    assert signal is not None
    assert signal.source == "transcript"
    assert used_model is False


def test_auto_mode_falls_back_from_online_to_offline(monkeypatch) -> None:
    preliminary = match("This is CBI, do not disconnect")
    assert preliminary is not None

    monkeypatch.setattr(brain, "settings", SimpleNamespace(mode="auto", gemini_api_key="test-key"))
    monkeypatch.setattr(
        brain.online_brain,
        "analyze",
        lambda *_args: (_ for _ in ()).throw(ConnectionError("offline")),
    )
    monkeypatch.setattr(brain.offline_brain, "analyze", lambda *_args: preliminary)

    signal, used_model = brain.analyze("This is CBI, do not disconnect")

    assert signal == preliminary
    assert used_model is True
