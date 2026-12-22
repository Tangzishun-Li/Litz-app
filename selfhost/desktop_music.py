"""Optional read-only view of one paired desktop and one music account generation."""
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import tempfile
import threading

import desktop
from music_shelf import Problem, check

GRANT = "desktop-netease.sha256"
LIMIT = 512
_slot = threading.BoundedSemaphore(1)


def _binding(active, scope):
    check(bool(active and re.fullmatch("[a-f0-9]{32}", scope or "")), 403)
    return hashlib.sha256(("netease-v1:" + active + ":" + scope).encode("ascii")).hexdigest().encode("ascii")


def allow(root, library):
    """Local administrator action only. Pairing or changing NetEase does not grant access."""
    with library.personal.session_lock, desktop._file(root, "desktop.lock", lock=True):
        active = desktop._state(root)[0]
        scope = library.personal.account_scope(library, reject_changing=True)
        content = _binding(active, scope)
        with tempfile.NamedTemporaryFile(dir=root, delete=False) as f:
            temp = Path(f.name)
            f.write(content)
            f.flush()
            os.fsync(f.fileno())
        try:
            os.replace(temp, root / GRANT)
        finally:
            temp.unlink(missing_ok=True)


def disable(root):
    with desktop._file(root, "desktop.lock", lock=True):
        (root / GRANT).unlink(missing_ok=True)


def _check(root, auth, scope):
    check(desktop.authorized(root, auth), 401)
    try:
        with desktop._file(root, GRANT) as f:
            actual = os.read(f, 65)
    except OSError:
        raise Problem(403) from None
    check(hmac.compare_digest(actual, _binding(desktop._digest(auth[7:]), scope)), 403)


def _fields(pairs):
    data = dict(pairs)
    check(len(data) == len(pairs))
    return data


def _read(owner, data, scope):
    account = owner.personal
    cards = account.cards(owner)
    if data["op"] == "lists":
        return dict(scope=scope, items=[
            dict(key=x["key"], name=x["name"], count=x.get("duration", 0)) for x in cards])
    # Recheck membership against the live account. Never resolve arbitrary shared or cached keys.
    card = next((x for x in cards if x["key"] == data["key"]), None)
    check(card is not None, 409)
    rows = owner.engine.query("playlist", {"source": "netease", "id": card["id"]})
    songs = [x for x in rows if x["kind"] == "song" and x["source"] == "netease"]
    check(len(songs) <= account.MAX, 413)
    return dict(scope=scope, name=card["name"], tracks=[
        dict(name=s["name"], ar=[dict(name=s.get("artist", ""))],
             al=dict(name=s.get("album", "")), dt=s.get("duration", 0) * 1000) for s in songs])


def handle(root, owner, auth, raw):
    try:
        check(desktop.authorized(root, auth), 401)
        check(isinstance(raw, bytes) and 0 < len(raw) <= LIMIT)
        try:
            data = json.loads(raw.decode("utf-8"), object_pairs_hook=_fields)
        except (ValueError, RecursionError):
            return 400, None
        check(isinstance(data, dict))
        if data != {"op": "lists"}:
            check(data.get("op") == "open" and set(data) == {"op", "scope", "key"})
            for name, size in (("scope", 32), ("key", 24)):
                check(isinstance(data[name], str) and re.fullmatch("[a-f0-9]{%d}" % size, data[name]))
        check(_slot.acquire(False), 429)
        try:
            check(owner.engine.limit.acquire(False), 429)
            try:
                with owner.personal.session_lock:
                    scope = owner.personal.account_scope(owner, reject_changing=True)
                    if data.get("scope", scope) != scope:
                        return 409, None
                    _check(root, auth, scope)
                    owner.engine.start()
                    result = _read(owner, data, scope)
                    _check(root, auth, owner.personal.account_scope(owner, reject_changing=True))
                    check(len(json.dumps(result, ensure_ascii=False).encode()) <= 4 * 1024 * 1024, 413)
                    return 200, result
            finally:
                owner.engine.limit.release()
        finally:
            _slot.release()
    except Problem as e:
        return (e.status if e.status in (400, 401, 403, 409, 413, 429, 503) else 502), None
    except Exception:
        return 502, None
