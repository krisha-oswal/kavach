"""The Trust Meter — Kavach's signature. A caller starts at 100 and loses
trust as manipulation tactics stack. It is a *live* gauge, not a binary flag,
so the room watches the number fall in real time and understands *why*."""

# how much each tactic family costs the caller's trust
_WEIGHTS = {
    "Pretext / Bait": 8,
    "Authority Impersonation": 18,
    "Isolation & Secrecy Pressure": 22,
    "Captivity Pressure": 25,
    "Manufactured Urgency / Fear": 20,
    "Fear Induction (Arrest)": 26,
    "Payment / Credential Coercion": 30,
    "Credential Theft (OTP)": 40,
    "Credential Theft (Card)": 40,
    "Payment-Reversal Trick": 38,
    "Remote-Access Hijack": 42,
}
_DEFAULT = 12


def score(tactics):
    """Given the list of tactics seen so far, return trust 0..100."""
    lost = sum(_WEIGHTS.get(t, _DEFAULT) for t in tactics)
    return max(0, 100 - lost)


def band(trust):
    if trust >= 70:
        return "SAFE"
    if trust >= 40:
        return "WATCH"
    if trust >= 20:
        return "RISK"
    return "HOSTILE"
