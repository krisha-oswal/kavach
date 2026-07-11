"""In-memory faster-whisper transcription for 16 kHz mono WAV utterances."""

from __future__ import annotations

import io
import threading
import wave
from dataclasses import dataclass

import numpy as np

from .config import settings


@dataclass(frozen=True, slots=True)
class Transcript:
    text: str
    language: str | None
    duration_seconds: float


def decode_pcm16_wav(payload: bytes) -> tuple[np.ndarray, int]:
    try:
        with wave.open(io.BytesIO(payload), "rb") as wav:
            if wav.getnchannels() != 1 or wav.getsampwidth() != 2:
                raise ValueError("Audio must be mono 16-bit PCM WAV")
            sample_rate = wav.getframerate()
            if sample_rate != 16_000:
                raise ValueError("Audio must use a 16000 Hz sample rate")
            pcm = wav.readframes(wav.getnframes())
    except wave.Error as error:
        raise ValueError("Invalid WAV payload") from error

    samples = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0
    return samples, sample_rate


class WhisperAsr:
    def __init__(self) -> None:
        self._model = None
        self._load_lock = threading.Lock()

    def transcribe_wav(self, payload: bytes, language: str | None = None) -> Transcript:
        samples, sample_rate = decode_pcm16_wav(payload)
        if samples.size == 0:
            raise ValueError("Audio payload is empty")

        model = self._get_model()
        segments, info = model.transcribe(
            samples,
            language=language,
            beam_size=1,
            best_of=1,
            vad_filter=False,
            condition_on_previous_text=False,
        )
        text = " ".join(segment.text.strip() for segment in segments if segment.text.strip()).strip()
        detected_language = getattr(info, "language", language)
        return Transcript(
            text=text,
            language=detected_language,
            duration_seconds=samples.size / sample_rate,
        )

    def _get_model(self):
        if self._model is None:
            with self._load_lock:
                if self._model is None:
                    from faster_whisper import WhisperModel

                    self._model = WhisperModel(
                        settings.whisper_model,
                        device=settings.whisper_device,
                        compute_type=settings.whisper_compute_type,
                    )
        return self._model


asr = WhisperAsr()

