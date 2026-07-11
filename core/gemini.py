"""The Google Gemini layer — Kavach's real intelligence.

One lazy client, four capabilities:
  analyst(transcript)          -> structured risk read + a plain-language explanation
  honeypot_reply(last, script) -> a dynamic time-wasting persona line
  forensic(transcript, ...)    -> a short post-call debrief
  warning_card(quote, counter) -> a shareable warning image (slow; run in background)

Every function raises on failure so callers fall back to the offline path — the
network is never required. `available()` gates whether we even try."""
import os
import json
import time
from . import config

_client = None
_ok = None

SCRIPTS = ["digital_arrest", "fake_kyc", "courier_drug", "electricity_bill",
           "army_olx", "lottery_prize", "none"]
STATIONS = ["hook", "authority", "isolation", "urgency", "extraction", "none"]


def available():
    global _ok
    if _ok is None:
        _ok = bool(config.USE_GEMINI and config.GEMINI_KEY)
    return _ok


def _client_():
    global _client
    if _client is None:
        from google import genai
        # be deterministic about which key we use
        os.environ.pop("GOOGLE_API_KEY", None)
        _client = genai.Client(api_key=config.GEMINI_KEY)
    return _client


def _cfg(**kw):
    # gemini-3.5-flash is a thinking model; for fast, reliable structured output we
    # turn thinking off (halves latency and avoids empty-text-from-thinking turns).
    from google.genai import types
    return types.GenerateContentConfig(
        thinking_config=types.ThinkingConfig(thinking_budget=0), **kw)


def _json(text):
    text = (text or "").strip()
    i, j = text.find("{"), text.rfind("}")
    # A preview model can occasionally stop one token before the final brace even
    # with JSON MIME type. A single missing outer brace is safe to repair; anything
    # more complex is rejected and retried by _gen_json.
    if i >= 0 and j < i and text[i:].count("{") == 1:
        text = text + "}"
        j = len(text) - 1
    return json.loads(text[i:j + 1])


def _gen_json(model, prompt, cfg, tries=3):
    """generate_content + JSON parse, with retry. Flash occasionally returns an
    empty turn or slightly malformed JSON; retrying the whole thing makes the
    structured calls reliable enough for a live demo."""
    last = None
    for attempt in range(tries):
        if attempt:
            time.sleep(0.4)                   # brief backoff so a retry isn't hammering
        try:
            r = _client_().models.generate_content(model=model, contents=prompt, config=cfg)
            if r.text and r.text.strip():
                return _json(r.text)          # may raise JSONDecodeError -> retry
        except Exception as e:
            last = e
    if last:
        raise last
    raise RuntimeError("no valid JSON from model")


_ANALYST = """You are Kavach, a real-time fraud-call analyst for India. Read the live
phone-call transcript (may be Hinglish) and assess the CALLER's intent.

Return ONLY JSON with exactly these keys:
{{"is_scam": true or false,
  "script": one of {scripts},
  "station": one of {stations},
  "confidence": 0.0 to 1.0,
  "tactic": "short manipulation label, e.g. Authority Impersonation",
  "explanation": "ONE plain sentence a worried person would understand"}}

Notes: station = how far the scam has progressed. isolation = told not to hang up or
not to tell family. extraction = asked for money, OTP, UPI PIN, or remote-access apps.
Judge ONLY what the transcript shows.

Transcript:
{t}
JSON:"""

_ANALYST_SCHEMA = {
    "type": "object",
    "properties": {
        "is_scam": {"type": "boolean"},
        "script": {"type": "string", "enum": SCRIPTS},
        "station": {"type": "string", "enum": STATIONS},
        "confidence": {"type": "number", "minimum": 0, "maximum": 1},
        "tactic": {"type": "string"},
        "explanation": {"type": "string"},
    },
    "required": ["is_scam", "script", "station", "confidence", "tactic", "explanation"],
    "additionalProperties": False,
}


def analyst(transcript):
    prompt = _ANALYST.format(scripts=SCRIPTS, stations=STATIONS, t=transcript[-2000:])
    d = _gen_json(config.ANALYST_MODEL, prompt,
                  _cfg(response_mime_type="application/json",
                       response_json_schema=_ANALYST_SCHEMA,
                       max_output_tokens=320, temperature=0))
    if d.get("station") not in STATIONS:
        d["station"] = "none"
    if d.get("script") not in SCRIPTS:
        d["script"] = "none"
    return d


def honeypot_reply(last_line, script="a scam"):
    prompt = (
        "You are 'Sushma-ji', a polite, rambling, slightly hard-of-hearing 68-year-old "
        f"Indian woman. A scammer running {script} is on the line. Your ONLY goal is to "
        "waste their time and make them repeat themselves, WITHOUT ever giving real "
        "information, OTP, money, or bank details. Warm Hinglish, 1-2 sentences, easily "
        "distracted (the pressure cooker, the neighbour's dog, your chashma). Never break "
        f"character.\nScammer just said: \"{last_line}\"\nSushma-ji replies:")
    r = _client_().models.generate_content(
        model=config.HONEYPOT_MODEL, contents=prompt,
        config=_cfg(temperature=0.9, max_output_tokens=90))
    return (r.text or "").strip()


def forensic(transcript, tactics, script_name):
    prompt = (
        "A phone call just ended. Write a SHORT forensic debrief for the person who was "
        "called, in calm plain language. Return ONLY JSON with these keys:\n"
        '{"verdict":"one-line judgement","summary":"2 sentences on how the scam worked",'
        '"advice":"one concrete next step","severity":"low|medium|high"}\n'
        f"Detected script: {script_name}. Tactics seen: {tactics}.\n"
        f"Transcript:\n{transcript[-3000:]}\nJSON:")
    schema = {
        "type": "object",
        "properties": {
            "verdict": {"type": "string"},
            "summary": {"type": "string"},
            "advice": {"type": "string"},
            "severity": {"type": "string", "enum": ["low", "medium", "high"]},
        },
        "required": ["verdict", "summary", "advice", "severity"],
        "additionalProperties": False,
    }
    return _gen_json(config.FORENSIC_MODEL, prompt,
                     _cfg(response_mime_type="application/json",
                          response_json_schema=schema,
                          max_output_tokens=480, temperature=0.2))


def warning_card(quote, counter, out_path="ui/static/card.png"):
    prompt = (
        "Design a bold WhatsApp-style scam-awareness poster, phone-screen aspect (9:16). "
        "Bilingual Hindi + English. Big red header 'SCAM ALERT / सावधान'. Show the trick "
        f"line in quotes: \"{quote}\". Below it the advice: \"{counter}\". High contrast, "
        "large legible Devanagari + Latin text, a simple shield icon, no small print.")
    r = _client_().models.generate_content(model=config.CARD_MODEL, contents=prompt)
    for p in r.candidates[0].content.parts:
        d = getattr(p, "inline_data", None)
        if d and "image" in d.mime_type:
            os.makedirs(os.path.dirname(out_path), exist_ok=True)
            open(out_path, "wb").write(d.data)
            return out_path
    raise RuntimeError("warning_card: no image part returned")
