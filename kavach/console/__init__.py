"""Kavach demo console — the operator / stage-demo surface.

It reuses the shared enriched brain in `core/` (fingerprints + Gemini analysis with
explanations), and layers on the live experience: a decaying Trust Meter, a
manipulation playbook, an AI honeypot, a post-call forensic reveal, and a Scam
Radar. Mounted at /console on the same FastAPI backend the Android app uses, so the
phone and the console share one brain and one scam-script file."""
