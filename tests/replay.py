"""Drive the brain + state machine with no mic and no cloud. Validates the
detection chain in isolation."""
from core import brain
from core.state_machine import Call

SCRIPT = [
    "hello sir parcel from fedex",
    "this is CBI mumbai, the call is being recorded",
    "do not disconnect or tell anyone in your family",
    "there is an arrest warrant, resolve within 2 hours",
    "transfer the amount to this account to verify",
]


def main():
    c = Call()
    t = ""
    for line in SCRIPT:
        t += " " + line
        s = brain.analyze(t, online_ok=False)
        state = c.update(s)
        print(f"{state:<10} trust={c.trust:>3} station={s.get('station'):<10} "
              f"tactic={s.get('tactic')}")
    assert c.state in ("CRITICAL", "INTERVENED"), "should reach CRITICAL by extraction"
    print("\nPASS: reached", c.state)


if __name__ == "__main__":
    main()
