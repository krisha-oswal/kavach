"""Local speech-to-text via faster-whisper. Fully offline. Only imported by
run.py (live mode). Interface: transcribe(audio_f32) -> (text, language)."""
from faster_whisper import WhisperModel
from .config import WHISPER_SIZE

_model = WhisperModel(WHISPER_SIZE, device="cpu", compute_type="int8")


def transcribe(audio_f32, lang=None):
    segments, info = _model.transcribe(audio_f32, language=lang,
                                       beam_size=1, vad_filter=False)
    text = " ".join(s.text.strip() for s in segments).strip()
    return text, info.language
