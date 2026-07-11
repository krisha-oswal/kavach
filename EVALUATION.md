# Kavach verification snapshot

This file records reproducible engineering checks. It is deliberately not presented as
population-scale fraud-detection accuracy.

## Curated offline regression set

Run:

```powershell
$env:PYTHONPATH="."
python scripts/evaluate_detection.py
```

Current result (16 cases):

| Metric | Result |
|---|---:|
| Scam calls | 8/8 escalated |
| Benign/hard-negative calls | 8/8 did not escalate |
| Precision | 1.00 |
| Recall | 1.00 |
| Specificity | 1.00 |
| Median deterministic latency | 0.49 ms/turn |
| P95 deterministic latency | 4.45 ms/turn |

The cases cover Digital Arrest, KYC/OTP, remote access, courier-drug, electricity,
marketplace/UPI, and lottery scripts, including a Hinglish call. Hard negatives include
legitimate courier, bank, police, family-surprise, marketplace, electricity, KBC, and
self-requested OTP conversations. The full auditable inputs are in
`tests/eval_cases.yaml`.

Limitations: this is a small curated regression suite, not a field trial. It measures
the deterministic safety sensor and two-hit guard when no model weights are loaded. It
does not establish real-world prevalence-weighted accuracy.

## Gemini 3.1 Flash Live real-audio check

Run the server, then:

```powershell
python scripts/live_audio_smoke.py C:\tmp\kavach-live-scam.wav
```

Verified on 2026-07-11 with `gemini-3.1-flash-live-preview`:

- 16 kHz mono PCM16 streamed in real time as 30 ms frames through `/v1/live`.
- Live input transcription returned each VAD-delimited utterance.
- Four allowlisted, schema-validated tool calls advanced the call through hook,
  authority, isolation, and urgency.
- The local two-hit guard changed the state to `INTERVENED`.
- The signal source was `gemini_live`; it was not the batch or rules fallback.

## Automated tests

- Python: Gemma-agent recovery/state/policy, Live protocol validation, evidence-chain
  integrity, smoke and replay tests.
- Android: Live event parsing, audio/WAV/VAD, fingerprints, and risk-state tests.
- The APK is built from `android-app` and stored under its ignored Gradle output folder.

