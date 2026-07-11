"""Central config. Reads .env; every tunable lives here."""
import os

try:
    from dotenv import load_dotenv
    load_dotenv()
except Exception:
    pass

# --- audio ---
SAMPLE_RATE = 16000
FRAME_MS    = 30            # webrtcvad accepts 10 / 20 / 30 ms only
VAD_LEVEL   = 2
SILENCE_MS  = 700

# --- local model (offline brain) ---
WHISPER_SIZE = os.getenv("WHISPER_SIZE", "small")
MODEL_GGUF   = os.getenv("MODEL_GGUF", "./models/model.gguf")
GEMMA_LITERT_MODEL = os.getenv(
    "GEMMA_LITERT_MODEL", "./models/gemma-4-E2B-it.litertlm"
)
GEMMA_N_CTX  = int(os.getenv("GEMMA_N_CTX", "4096"))
GEMMA_N_THREADS = max(1, int(os.getenv("GEMMA_N_THREADS", str(min(6, os.cpu_count() or 4)))))
GEMMA_MAX_REPAIR_ATTEMPTS = max(0, int(os.getenv("GEMMA_MAX_REPAIR_ATTEMPTS", "1")))
GEMMA_MAX_SESSIONS = max(1, int(os.getenv("GEMMA_MAX_SESSIONS", "32")))
# Optional privacy-preserving JSONL (hashes + short evidence quotes, never full transcripts).
GEMMA_AUDIT_PATH = os.getenv("GEMMA_AUDIT_PATH") or None

# --- Google Gemini (the real intelligence) ---
GEMINI_KEY    = os.getenv("GEMINI_API_KEY")
USE_GEMINI    = os.getenv("USE_GEMINI", "1") == "1"
ANALYST_MODEL = os.getenv("ANALYST_MODEL", "gemini-3.5-flash")
HONEYPOT_MODEL= os.getenv("HONEYPOT_MODEL", "gemini-3.5-flash")
FORENSIC_MODEL= os.getenv("FORENSIC_MODEL", "gemini-3.5-flash")
CARD_MODEL    = os.getenv("CARD_MODEL", "gemini-3.1-flash-lite-image")
LIVE_MODEL    = os.getenv("LIVE_MODEL", "gemini-3.1-flash-live-preview")

# --- risk logic ---
CONFIRM_HITS   = 2
CRITICAL_TRUST = 35
WHITELIST      = set()

# --- action ---
SMS_GATEWAY = os.getenv("SMS_GATEWAY_URL")
HONEYPOT_DEFAULT = os.getenv("HONEYPOT_DEFAULT", "0") == "1"

# --- server ---
PORT = int(os.getenv("PORT", "8000"))
