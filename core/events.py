"""Tiny in-process pub/sub. The audio loop emits; the UI websocket drains."""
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
