"""Microphone capture + voice-activity chunking. Yields one float32 numpy
utterance each time the speaker pauses. Canonical webrtcvad collector.
Only imported by run.py (live mode) — simulation mode never touches the mic."""
import collections
import queue
import numpy as np
import sounddevice as sd
import webrtcvad
from .config import SAMPLE_RATE, FRAME_MS, VAD_LEVEL, SILENCE_MS

_FRAME_SAMPLES = int(SAMPLE_RATE * FRAME_MS / 1000)   # 480 @ 16k / 30ms
_FRAME_BYTES = _FRAME_SAMPLES * 2                      # int16


def _mic_frames():
    q = queue.Queue()

    def _cb(indata, frames, t, status):
        q.put(bytes(indata))

    with sd.RawInputStream(samplerate=SAMPLE_RATE, blocksize=_FRAME_SAMPLES,
                           dtype="int16", channels=1, callback=_cb):
        while True:
            yield q.get()


def utterances():
    vad = webrtcvad.Vad(VAD_LEVEL)
    pad = int(SILENCE_MS / FRAME_MS)
    ring = collections.deque(maxlen=pad)
    triggered, voiced = False, []
    for frame in _mic_frames():
        if len(frame) != _FRAME_BYTES:
            continue
        speech = vad.is_speech(frame, SAMPLE_RATE)
        if not triggered:
            ring.append((frame, speech))
            if len([f for f, s in ring if s]) > 0.9 * ring.maxlen:
                triggered = True
                voiced.extend(f for f, _ in ring)
                ring.clear()
        else:
            voiced.append(frame)
            ring.append((frame, speech))
            if len([f for f, s in ring if not s]) > 0.9 * ring.maxlen:
                pcm = b"".join(voiced)
                yield np.frombuffer(pcm, np.int16).astype(np.float32) / 32768.0
                triggered, voiced = False, []
                ring.clear()
