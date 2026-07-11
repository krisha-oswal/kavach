"""Console-only Gemini capabilities the phone brain doesn't need: a dynamic
honeypot persona, a post-call forensic debrief, and a shareable warning card.
Reuses the shared key/model from core.config. Everything raises on failure so the
callers fall back to scripted/templated behaviour."""
from __future__ import annotations

import json
import os
import time

from core.config import settings

CARD_MODEL = os.getenv("CARD_MODEL", "gemini-3.1-flash-lite-image")
_client = None


def available() -> bool:
    return bool(settings.gemini_api_key)


def _client_():
    global _client
    if _client is None:
        from google import genai
        os.environ.pop("GOOGLE_API_KEY", None)
        _client = genai.Client(api_key=settings.gemini_api_key)
    return _client


def _cfg(**kw):
    from google.genai import types
    return types.GenerateContentConfig(
        thinking_config=types.ThinkingConfig(thinking_budget=0), **kw)


def _json(text):
    text = (text or "").strip()
    i, j = text.find("{"), text.rfind("}")
    return json.loads(text[i:j + 1])


def _gen_json(prompt, cfg, tries=3):
    last = None
    for attempt in range(tries):
        if attempt:
            time.sleep(0.4)
        try:
            r = _client_().models.generate_content(
                model=settings.gemini_model, contents=prompt, config=cfg)
            if r.text and r.text.strip():
                return _json(r.text)
        except Exception as e:
            last = e
    if last:
        raise last
    raise RuntimeError("no valid JSON from model")


def honeypot_reply(last_line: str, script: str = "a scam") -> str:
    prompt = (
        "You are 'Sushma-ji', a polite, rambling, slightly hard-of-hearing 68-year-old "
        f"Indian woman. A scammer running {script} is on the line. Your ONLY goal is to "
        "waste their time and make them repeat themselves, WITHOUT ever giving real "
        "information, OTP, money, or bank details. Warm Hinglish, 1-2 sentences, easily "
        "distracted (the pressure cooker, the neighbour's dog, your chashma). Never break "
        f"character.\nScammer just said: \"{last_line}\"\nSushma-ji replies:")
    r = _client_().models.generate_content(
        model=settings.gemini_model, contents=prompt,
        config=_cfg(temperature=0.9, max_output_tokens=90))
    return (r.text or "").strip()


def forensic(transcript: str, tactics, script_name: str) -> dict:
    prompt = (
        "A phone call just ended. Write a SHORT forensic debrief for the person who was "
        "called, in calm plain language. Return ONLY JSON with these keys:\n"
        '{"verdict":"one-line judgement","summary":"2 sentences on how the scam worked",'
        '"advice":"one concrete next step","severity":"low|medium|high"}\n'
        f"Detected script: {script_name}. Tactics seen: {tactics}.\n"
        f"Transcript:\n{transcript[-3000:]}\nJSON:")
    return _gen_json(prompt, _cfg(response_mime_type="application/json", temperature=0.2))


def warning_card(quote: str, counter: str, out_path: str) -> str:
    prompt = (
        "Design a bold WhatsApp-style scam-awareness poster, phone-screen aspect (9:16). "
        "Bilingual Hindi + English. Big red header 'SCAM ALERT / सावधान'. Show the trick "
        f"line in quotes: \"{quote}\". Below it the advice: \"{counter}\". High contrast, "
        "large legible Devanagari + Latin text, a simple shield icon, no small print.")
    r = _client_().models.generate_content(model=CARD_MODEL, contents=prompt)
    for p in r.candidates[0].content.parts:
        d = getattr(p, "inline_data", None)
        if d and "image" in d.mime_type:
            os.makedirs(os.path.dirname(out_path), exist_ok=True)
            open(out_path, "wb").write(d.data)
            return out_path
    raise RuntimeError("warning_card: no image part returned")
