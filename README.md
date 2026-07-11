# Kavach — real-time call intelligence

Scam calls aren't improvisation, they're **scripts with acts**: hook → authority →
isolation → urgency → extraction. Kavach listens to a live call and, powered by
Gemini, does four things a keyword detector can't:

- **Understands & explains** — Gemini reads the transcript and says, in one plain
  sentence, *how* you're being manipulated ("pretending to be a CBI officer to scare
  you into believing you're under investigation").
- **Scores trust, live** — a caller starts at 100 and loses trust as tactics stack.
  The gauge falls in real time and the room sees *why*.
- **Acts** — warns you in your language, or flips to **Honeypot mode**: Kavach picks up
  as a rambling elderly persona (dynamic, Gemini-driven) and wastes the scammer's time.
- **Learns & debriefs** — a **Scam Radar** shows what's circulating; a post-call
  **Forensic Reveal** (Gemini) explains what happened and generates a shareable
  warning card.

Dual-brain: **Gemini when connected, on-device Gemma/rules when not** — pull the
network and it keeps working. (PS1 + Gemma Special Prize.)

## The Google models it uses (all live on the hackathon key)
| Job | Model |
|-----|-------|
| Live analyst + explanations | `gemini-3.5-flash` (thinking off → ~1.5s, structured JSON) |
| Dynamic honeypot persona | `gemini-3.5-flash` |
| Post-call forensic debrief | `gemini-3.5-flash` |
| Shareable warning card | `gemini-3.1-flash-lite-image` (NB2 Lite) |
| Live audio (optional) | `gemini-3.1-flash-live-preview` |

## Run it
Use the Python that has `google-genai` (system Python here). Put your key in `.env`.
```bash
# from the kavach/ folder
python -m pip install -r requirements.txt          # once
#  .env must contain GEMINI_API_KEY=...
$env:PYTHONPATH="."; python -m uvicorn ui.server:app --port 8000
# open http://localhost:8000  → press "Simulate a call"
```
No key / offline? It degrades to the rules+heuristic brain automatically — the demo
still runs, the status pill shows "On-device".

Logic tests (no key, no mic):
```bash
$env:PYTHONPATH="."; python -m tests.smoke
$env:PYTHONPATH="."; python -m tests.replay
python demo_sim.py --honeypot     # terminal demo of the honeypot
```

Live mic mode (whisper + optional local Gemma): `python run.py`.

## How it works
```
line of speech ─▶ brain.analyze ─┬─ Gemini (connected): risk + station + tactic + explanation
                                 └─ Gemma/rules (offline): fingerprints + heuristic
        │
        ├─▶ trust meter (decays per tactic)   ├─▶ state machine (hook…extraction, 2-hit guard)
        ├─▶ warn (speak counter + SMS)  OR  honeypot (stall the scammer, Gemini persona)
        └─▶ on CRITICAL: Scam Radar tally · Forensic Reveal (Gemini) · warning card (NB2, async)
   every step ─▶ events ─▶ websocket ─▶ the console UI   ·   every line ─▶ hash-chained evidence
```

## Layout
- `core/gemini.py` — the Google layer (analyst / honeypot / forensic / card), retrying + thinking-off
- `core/brain.py` `brain_online.py` `brain_offline.py` — dual-brain router + fallbacks
- `core/{fingerprints,trust,state_machine,honeypot,forensic,radar,evidence,engine}.py`
- `ui/server.py` + `ui/static/index.html` — the call-intelligence console (light, live)
- `demo_sim.py` (no-mic demo) · `run.py` (live mic) · `tests/`

## Security
The API key lives only in `.env` (gitignored). Never committed, only sent to Google.

## Submission
PS1 (Gemini Live) + Gemma Special Prize (on-device fallback). Not RAG (pattern memory),
not a dashboard (telemetry). The warning-card / complaint flows never auto-submit anything.
