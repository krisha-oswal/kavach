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
