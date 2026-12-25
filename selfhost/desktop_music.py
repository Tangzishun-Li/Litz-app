"""Optional read-only view of one paired desktop and one music account generation."""
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import sqlite3
import tempfile
import threading

import desktop
import desktop_grants
from music_shelf import Problem, check

GRANT = "desktop-netease.sha256"
LIMIT = 512
_slot = threading.BoundedSemaphore(1)


def _binding(active, scope):
    check(bool(active and re.fullmatch("[a-f0-9]{32}", scope or "")), 403)
    return hashlib.sha256(("netease-v1:" + active + ":" + scope).encode("ascii")).hexdigest().encode("ascii")


def _bound_scope(owner):
    # A scope alone can be bootstrapped by an ordinary list request on older gateways.
    # Granting or reading desktop access never creates account state.
    with owner.connect() as conn:
        rows = dict(conn.execute(
            "SELECT k, value FROM options WHERE k IN ('netease_changing','netease_bound','netease_scope')"))
    check("netease_changing" not in rows, 503, "netease_review")
    check(rows.get("netease_bound") == "1" and bool(rows.get("netease_scope")), 403)
    return rows["netease_scope"]


def allow(root, library):
    """Local administrator action only. Pairing or changing NetEase does not grant access."""
    with library.personal.session_lock, desktop._file(root, "desktop.lock", lock=True):
        active = desktop._state(root)[0]
        scope = _bound_scope(library)
        # v2 devices do not need a legacy token to be re-enabled as a class;
        # when a legacy binding exists, keep pinning its old admin grant too.
        if active:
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
        desktop_grants.enable_netease_locked(root, scope)


def disable(root):
    with desktop._file(root, "desktop.lock", lock=True):
        (root / GRANT).unlink(missing_ok=True)
        desktop_grants.disable_netease_locked(root)


def sync_scope(root, owner):
    """Keep the desktop grant store aligned with the current NetEase binding."""

    try:
        with owner.connect() as conn:
            rows = dict(conn.execute(
                "SELECT k, value FROM options WHERE k IN "
                "('netease_changing','netease_bound','netease_scope')"))
    except (OSError, ValueError, sqlite3.Error):
        return
    if not any(key in rows for key in
               ("netease_changing", "netease_bound", "netease_scope")):
        return
    try:
        if "netease_changing" in rows:
            desktop_grants.invalidate_netease_generation(root, "")
        elif (rows.get("netease_bound") == "1"
              and re.fullmatch("[0-9a-f]{32}", rows.get("netease_scope") or "")):
            desktop_grants.sync_netease_scope(root, rows["netease_scope"])
        else:
            # Missing legacy generation or unbound account: old v2 netease
            # grants/pending tickets cannot survive into another account.
            desktop_grants.invalidate_netease_generation(root, "")
    except (OSError, ValueError):
        pass


def _check(root, auth, scope):
    check(desktop.authorized(root, auth), 401)
    try:
        with desktop._file(root, GRANT) as f:
            actual = os.read(f, 65)
    except OSError:
        raise Problem(403) from None
    check(hmac.compare_digest(actual, _binding(desktop._digest(auth[7:]), scope)), 403)


def _allowed(root, auth, scope, principal):
    if principal.legacy:
        _check(root, auth, scope)
        return principal
    status, current = desktop_grants.reauthorize_netease(
        root, auth, scope, principal.device)
    check(status == 200, status)
    return current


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
        principal = desktop_grants.authenticate(root, auth)
        check(principal is not None, 401)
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
                    scope = _bound_scope(owner)
                    if data.get("scope", scope) != scope:
                        return 409, None
                    principal = _allowed(root, auth, scope, principal)
                    owner.engine.start()
                    result = _read(owner, data, scope)
                    check(_bound_scope(owner) == scope, 409)
                    principal = _allowed(root, auth, scope, principal)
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
