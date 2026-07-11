"""Model-independent detection contract shared by every Python brain."""

from __future__ import annotations

from dataclasses import asdict, dataclass


STATIONS = {"hook", "authority", "isolation", "urgency"}


@dataclass(frozen=True, slots=True)
class Signal:
    script: str
    station: str
    confidence: float
    quote: str
    name: str
    counter: str
    source: str = "transcript"
    # Enrichment (optional, backward-compatible): a plain-language read of the
    # manipulation and a short tactic label. Empty by default so every existing
    # construction and the Android JSON contract keep working unchanged.
    explanation: str = ""
    tactic: str = ""

    def __post_init__(self) -> None:
        if self.station not in STATIONS:
            raise ValueError(f"Unknown scam station: {self.station}")
        if not 0.0 <= self.confidence <= 1.0:
            raise ValueError("confidence must be between 0 and 1")
        if not self.quote.strip():
            raise ValueError("quote must not be blank")

    def to_dict(self) -> dict[str, str | float]:
        return asdict(self)

