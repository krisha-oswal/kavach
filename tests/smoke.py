"""Pure-logic smoke test. Only needs pyyaml. Proves fingerprints, tactics,
trust decay, and the full engine work end to end with zero heavy deps."""
from core import fingerprints, trust
from core.engine import Engine


def test_fingerprint():
    m = fingerprints.match("this is CBI do not disconnect the call")
    assert m and m["station"] == "isolation", m
    print("fingerprint OK:", m["name"], "->", m["station"], "|", m["tactic"])


def test_trust_decay():
    tac = fingerprints.all_tactics("cbi arrest warrant do not disconnect transfer otp")
    s = trust.score(tac)
    assert s < 40, (s, tac)
    print(f"trust decay OK: {len(tac)} tactics -> trust {s} ({trust.band(s)})")


def test_engine_escalates():
    eng = Engine()
    lines = ["parcel from fedex", "this is CBI, call is recorded",
             "do not disconnect, don't tell your family",
             "arrest warrant within 2 hours", "transfer to verify"]
    state = None
    for ln in lines:
        state = eng.process(ln)
    assert state in ("CRITICAL", "INTERVENED"), state
    print("engine escalation OK: ended", state, "| trust", eng.call.trust)


if __name__ == "__main__":
    test_fingerprint()
    test_trust_decay()
    test_engine_escalates()
    print("\nALL SMOKE TESTS PASSED")
