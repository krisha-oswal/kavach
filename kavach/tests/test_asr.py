from __future__ import annotations

import io
import wave

import numpy as np
import pytest

from core.asr import decode_pcm16_wav


def make_wav(samples: np.ndarray, sample_rate: int = 16_000) -> bytes:
    output = io.BytesIO()
    with wave.open(output, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(sample_rate)
        wav.writeframes(samples.astype("<i2").tobytes())
    return output.getvalue()


def test_decode_pcm16_wav() -> None:
    samples, sample_rate = decode_pcm16_wav(make_wav(np.array([0, 16_384, -16_384])))

    assert sample_rate == 16_000
    assert samples.tolist() == pytest.approx([0.0, 0.5, -0.5])


def test_decode_rejects_wrong_sample_rate() -> None:
    with pytest.raises(ValueError, match="16000 Hz"):
        decode_pcm16_wav(make_wav(np.array([0]), sample_rate=8_000))

