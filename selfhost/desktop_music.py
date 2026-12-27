"""Bound playlist access. Playback and NAS delivery are separate, local opt-ins."""
from contextlib import contextmanager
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
from music_stream import AudioStream

GRANT = "desktop-netease.sha256"
PLAY = "desktop-playback.sha256"
NAS = "desktop-nas.sha256"
SEARCH = "desktop-search.sha256"
LIMIT = 512
SELECTION_LIMIT = 4096
_slot = threading.BoundedSemaphore(1)


def _binding(active, scope):
    check(bool(active and re.fullmatch("[a-f0-9]{32}", scope or "")), 403)
    return hashlib.sha256(("netease-v1:" + active + ":" + scope).encode("ascii")).hexdigest().encode("ascii")


def _bound_scope(owner):
    # A scope alone can be bootstrapped by an ordinary list request on older gateways.
    # Granting or reading desktop access never creates account state.
    with owner.connect() as conn:
        return _bound_generation(conn)


def _bound_generation(conn):
    rows = dict(conn.execute(
        "SELECT k, value FROM options WHERE k IN ('netease_changing','netease_bound','netease_scope')"))
    check("netease_changing" not in rows, 503, "netease_review")
    check(rows.get("netease_bound") == "1" and re.fullmatch("[a-f0-9]{32}", rows.get("netease_scope") or ""), 403)
    return rows["netease_scope"]


def allow(root, library):
    """Local administrator action only. Pairing or changing NetEase does not grant access."""
    with library.personal.session_lock, desktop._file(root, "desktop.lock", lock=True):
        active = desktop._state(root)[0]
        scope = _bound_scope(library)
        # v2 devices do not need a legacy token to be re-enabled as a class;
        # when a legacy binding exists, keep pinning its old admin grant too.
        if active:
            _save_pin(root, GRANT, _binding(active, scope))
        desktop_grants.enable_netease_locked(root, scope)


def _play_pin(token_digest, scope):
    return hashlib.sha256(("desktop-play-v1:" + token_digest + ":" + scope).encode("ascii")).hexdigest().encode()


def _save_pin(root, name, pin):
    with tempfile.NamedTemporaryFile(dir=root, delete=False) as f:
        temp = Path(f.name)
        f.write(pin)
        f.flush()
        os.fsync(f.fileno())
    try:
        os.replace(temp, root / name)
    finally:
        temp.unlink(missing_ok=True)


def _nas_pin(token_digest, scope, receiver):
    value = f"desktop-nas-v1:{token_digest}:{scope}:{receiver}"
    return hashlib.sha256(value.encode("ascii")).hexdigest().encode()


def allow_nas(root, library, device):
    """Bind one already paired v2 reader to the current account and receiver."""
    with library.personal.session_lock, desktop_grants._locked(root), library.connect() as c:
        c.execute("BEGIN IMMEDIATE")
        scope = _bound_generation(c)
        receiver = c.execute("SELECT id FROM clients WHERE kind='nas' AND token IS NOT NULL").fetchone()
        state = desktop_grants._read_state(root)
        row = state["devices"].get(device)
        check(receiver and row and "netease" in row["grants"] and state["netease"]
              and state.get("neteaseScope") == scope, 403)
        _save_pin(root, NAS, _nas_pin(row["token"], scope, receiver[0]))


def disable_nas(root):
    with desktop_grants._locked(root):
        (root / NAS).unlink(missing_ok=True)


@contextmanager
def authorize_nas(root, auth, principal, scope):
    # The receiver can change while the remote playlist is being read.
    # Recheck the live v2 row, grant, account and receiver in both transactions.
    with desktop_grants._locked(root):
        state = desktop_grants._read_state(root)
        row = state["devices"].get(principal.device)
        digest = desktop_grants._digest(auth[7:])
        check(row and hmac.compare_digest(digest, row["token"]), 401)
        check("netease" in row["grants"] and state["netease"]
              and state.get("neteaseScope") == scope, 403)
        try:
            with desktop._file(root, NAS) as fd:
                pin = os.read(fd, 65)
        except OSError:
            raise Problem(403) from None

        def verify(c, current, receiver):
            check(_bound_generation(c) == current == scope and receiver, 409)
            check(hmac.compare_digest(pin, _nas_pin(digest, current, receiver)), 403)

        yield verify


def _backup(root, owner, auth, principal, data):
    check(not principal.legacy and principal.allows("netease"), 403)
    scope = data.get("scope")
    check(isinstance(scope, str) and re.fullmatch("[a-f0-9]{32}", scope))
    check(data.get("action") in ("state", "scan", "inspect", "repair", "repair_selected",
                                "start", "pause", "resume"))
    with owner.personal.session_lock:
        check(_bound_scope(owner) == scope, 409)
        _allowed(root, auth, scope, principal)

    command = dict(data)
    command["op"] = command.pop("action")
    if command["op"] != "repair_selected" and not (command["op"] == "inspect" and command.get("selective") is True):
        del command["scope"]
    return owner.follows.phone(command, authorize=lambda: authorize_nas(root, auth, principal, scope))


def allow_playback(root, library, device):
    """Local opt-in for one already authorized desktop, pinned to its current bearer and account."""
    with library.personal.session_lock, desktop_grants._locked(root):
        scope = _bound_scope(library)
        state = desktop_grants._read_state(root)
        row = state["devices"].get(device)
        check(row and "netease" in row["grants"] and state["netease"]
              and state.get("neteaseScope") == scope, 403)
        _save_pin(root, PLAY, _play_pin(row["token"], scope))


def disable_playback(root):
    with desktop_grants._locked(root):
        (root / PLAY).unlink(missing_ok=True)


def _may_play(root, auth, scope, principal):
    if principal.legacy or not principal.allows("netease"):
        return False
    try:
        with desktop._file(root, PLAY) as fd:
            pin = os.read(fd, 65)
        return hmac.compare_digest(pin, _play_pin(desktop_grants._digest(auth[7:]), scope))
    except OSError:
        return False


def disable(root):
    with desktop._file(root, "desktop.lock", lock=True):
        (root / PLAY).unlink(missing_ok=True)
        (root / NAS).unlink(missing_ok=True)
        (root / SEARCH).unlink(missing_ok=True)
        (root / GRANT).unlink(missing_ok=True)
        desktop_grants.disable_netease_locked(root)


def sync_scope(root, owner, *, defer=False):
    """For /desktop/link only, defer grant changes until the phone is locked."""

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
    scope = rows.get("netease_scope") or ""
    if ("netease_changing" in rows or rows.get("netease_bound") != "1"
            or not re.fullmatch("[0-9a-f]{32}", scope)):
        scope = ""
    if defer:
        return scope
    try:
        if scope:
            desktop_grants.sync_netease_scope(root, scope)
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


def _read(owner, data, scope, playback=False):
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
    if data["op"] in ("play", "words"):
        song = next((s for s in songs if s.get("key") == data["track"]), None)
        check(song is not None, 409)
        return song
    result = dict(scope=scope, name=card["name"], tracks=[
        dict(name=s["name"], ar=[dict(name=s.get("artist", ""))],
             al=dict(name=s.get("album", "")), dt=s.get("duration", 0) * 1000) for s in songs])
    if playback:
        result["streams"] = [s["key"] for s in songs]
    return result


def _media(root, owner, auth, scope, principal, op, song, *, catalog_check=None):
    # A lookup never grants future access. Revalidate immediately before and
    # after the upstream is opened, without retaining the account lock while streaming.
    def verify():
        check(_bound_scope(owner) == scope, 409)
        current = _allowed(root, auth, scope, principal)
        check(_may_play(root, auth, scope, current), 403)
        if catalog_check:
            catalog_check()

    verify()
    if op == "words":
        with owner.preview_item(song, True) as feed:
            text = feed.read(60000).decode("utf8", "replace")
        verify()
        return {"lyric": text}
    audio = AudioStream(owner, song["key"], resolved=song, catalog=catalog_check is not None)
    try:
        verify()
        return audio
    except BaseException:
        audio.close()
        raise


def handle(root, owner, auth, raw, *, playback=False):
    try:
        principal = desktop_grants.authenticate(root, auth)
        check(principal is not None, 401)
        check(isinstance(raw, bytes) and 0 < len(raw) <= SELECTION_LIMIT)
        try:
            data = json.loads(raw.decode("utf-8"), object_pairs_hook=_fields)
        except (ValueError, RecursionError):
            return 400, None
        check(isinstance(data, dict))
        check(len(raw) <= LIMIT or (data.get("op") == "backup" and data.get("action") == "repair_selected"))
        if data.get("op") in ("backup", "lookup") or "catalog" in data:
            check(_slot.acquire(False), 429)
            try:
                if data.get("op") != "backup":
                    import desktop_catalog
                    return 200, desktop_catalog.handle(root, owner, auth, principal, data)
                return 200, _backup(root, owner, auth, principal, data)
            finally:
                _slot.release()
        media = data.get("op") in ("play", "words")
        if data != {"op": "lists"}:
            fields = {"scope": 32, "key": 24}
            if media:
                fields["track"] = 24
            check((media or data.get("op") == "open") and set(data) == {"op", *fields})
            for name, size in fields.items():
                check(isinstance(data[name], str) and re.fullmatch("[a-f0-9]{%d}" % size, data[name]))
        check(_slot.acquire(False), 429)
        try:
            with owner.personal.session_lock:
                scope = _bound_scope(owner)
                if data.get("scope", scope) != scope:
                    return 409, None
                principal = _allowed(root, auth, scope, principal)
                online = (playback or media) and _may_play(root, auth, scope, principal)
                check(not media or online, 403)
                check(owner.engine.limit.acquire(False), 429)
                try:
                    owner.engine.start()
                    result = _read(owner, data, scope, online)
                finally:
                    owner.engine.limit.release()
                if media:
                    return 200, _media(root, owner, auth, scope, principal, data["op"], result)
                check(_bound_scope(owner) == scope, 409)
                principal = _allowed(root, auth, scope, principal)
                if online and not _may_play(root, auth, scope, principal):
                    result.pop("streams", None)
                check(len(json.dumps(result, ensure_ascii=False).encode()) <= 4 * 1024 * 1024, 413)
                return 200, result
        finally:
            _slot.release()
    except Problem as e:
        return (e.status if e.status in (400, 401, 403, 409, 413, 429, 503) else 502), None
    except Exception:
        return 502, None
