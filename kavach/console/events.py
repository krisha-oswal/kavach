"""Tiny in-process pub/sub. The engine emits; the websocket drains to the UI."""
_subs = []


def subscribe(fn):
    _subs.append(fn)


def emit(kind, **data):
    evt = {"kind": kind, **data}
    for fn in list(_subs):
        try:
            fn(evt)
        except Exception:
            pass
    return evt
