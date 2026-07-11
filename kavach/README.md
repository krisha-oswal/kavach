# Kavach

Kavach is a privacy-first call guardian that detects scam patterns, warns the
person receiving the call, and records tamper-evident evidence.

## Repository layout

- `android-app/` — native Android client built with Kotlin and Jetpack Compose.
- `core/` — Python detection prototype and optional backend services.
- `ui/` — browser-based operator/demo interface.
- `tests/` — Python replay and integration tests.
- `scam_scripts.yaml` — shared scam-script fingerprints.

The Android client will own call-state observation, consent, alerts, and the
mobile user experience. The Python path remains the rapid offline-model and
demo harness. Both paths will use the same logical `Signal` contract.

## Local ASR development

After installing `requirements.txt`, start the private-LAN backend with:

```bash
.venv/bin/uvicorn server:app --host 0.0.0.0 --port 8000
```

The Android emulator uses `http://10.0.2.2:8000` by default. For a physical
phone, build with the laptop's trusted-LAN address:

```bash
cd android-app
./gradlew installDebug -PKAVACH_ASR_BASE_URL=http://192.168.1.10:8000
```

The development client permits cleartext traffic for this local prototype.
Use authenticated HTTPS before deploying outside a trusted demo network.

Backend brain routing is controlled in `.env`: `KAVACH_MODE=offline` always
uses local Gemma, `online` prefers Gemini, and `auto` uses Gemini when a
`GEMINI_API_KEY` exists. Any online failure falls back to the local GGUF model,
then to the original fingerprint signal.

## Enriched intelligence (why, not just what)

The brain now returns two extra, backward-compatible fields on every `Signal`:

- `explanation` — one plain-language sentence on *how* the caller is manipulating
  the victim ("pretending to be a police officer so you don't ask family for help").
- `tactic` — a short manipulation label (e.g. *Authority Impersonation*).

These flow through `/v1/analyze` and are surfaced in the Android alert notification.
Existing fields, the `Signal` contract, and the tests are unchanged (the new fields
default to empty). The online brain uses `gemini-3.5-flash` with thinking disabled
for fast, reliable structured JSON, plus a small retry.

## Demo / operator console

A browser console for demos and a big-screen operator view, mounted at **`/console`**
on the same backend (so the phone and the console share one brain and one
`scam_scripts.yaml`). Start the backend, then open `http://localhost:8000/console/`.

It shows the call as a streaming transcript with a **decaying Trust Meter**, a live
**manipulation playbook** (Gemini's per-line explanations), an AI **honeypot** that
wastes the scammer's time, a post-call **forensic reveal**, a shareable **warning
card**, and a **Scam Radar** of what's circulating. Press *Simulate a call* to run
it with no phone or microphone. The console degrades gracefully to fingerprints when
no `GEMINI_API_KEY` is set. Code lives in `console/` and `ui/static/console/`.
