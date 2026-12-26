"""Short-lived, signed single-original approvals for paired v2 desktops.

Only the phone can add an envelope. A desktop session owns one ephemeral
public key and at most one current ciphertext. Never return the library index,
its identifier, other sessions, or a caller-selected filesystem object.
"""
import base64
from contextlib import closing, contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import stat
import time

from cryptography.hazmat.primitives.asymmetric import ec

import desktop
import desktop_grants
import library_store
from music_shelf import Problem, check

PREFIX = "/pulse-edge/desktop/books/"
PHONE = "/library/desktop-books"
STATE = "desktop-books-v1.json"
TTL = 1800
MAX_BYTES = 130 * 1024 * 1024
MAX_STATE = 256 * 1024
IDENTITY = {"session", "device", "public", "expires"}
TICKET = {"head", "blob", "size", "peer", "nonce", "box"}


def _unique(pairs):
    data = dict(pairs)
    check(len(data) == len(pairs))
    return data


def _parse(raw):
    try:
        data = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique)
    except (ValueError, RecursionError):
        raise Problem() from None
    check(type(data) is dict and type(data.get("v")) is int and data["v"] == 1)
    return data


def _hex(value, length):
    return isinstance(value, str) and len(value) == length and re.fullmatch("[0-9a-f]+", value)


def _bytes(value, minimum, maximum):
    check(isinstance(value, str) and len(value) <= 4 * ((maximum + 2) // 3))
    try:
        raw = base64.b64decode(value, validate=True)
    except ValueError:
        raise Problem() from None
    check(minimum <= len(raw) <= maximum and base64.b64encode(raw).decode() == value)
    return raw


def _point(value):
    raw = _bytes(value, 65, 65)
    check(raw[0] == 4)
    try:
        ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), raw)
    except ValueError:
        raise Problem() from None


def _check_ticket(obj):
    check(_hex(obj["head"], 64) and _hex(obj["blob"], 64) and obj["blob"] != obj["head"])
    check(type(obj["size"]) is int and 0 < obj["size"] <= MAX_BYTES)
    _point(obj["peer"])
    _bytes(obj["nonce"], 12, 12)
    _bytes(obj["box"], 128, 2048)


def _owner(root, db):
    try:
        policy = json.loads((root / "phone-policy.json").read_bytes())
    except FileNotFoundError:
        raise Problem(403) from None
    row = db.execute("SELECT generation,fingerprint FROM binding WHERE id=1").fetchone()
    check(policy.get("mode") == "pinned" and row and row[0] == policy.get("generation")
          and _hex(row[0], 32) and _hex(row[1], 64), 403)
    return hashlib.sha256((row[0] + ":" + row[1]).encode("ascii")).hexdigest()


def _load(root):
    try:
        with desktop._file(root, STATE) as fd:
            raw = os.read(fd, MAX_STATE + 1)
    except FileNotFoundError:
        return {}
    check(len(raw) <= MAX_STATE, 503)
    data = _parse(raw)
    check(set(data) == {"v", "sessions"} and type(data["sessions"]) is dict, 503)
    sessions = data["sessions"]
    check(len(sessions) <= desktop_grants.MAX_DEVICES, 503)
    for device, row in sessions.items():
        check(_hex(device, 16) and type(row) is dict
              and set(row) == IDENTITY | {"owner", "token", "ticket"}
              and row["device"] == device and _hex(row["session"], 32)
              and _hex(row["owner"], 64) and _hex(row["token"], 64)
              and type(row["expires"]) is int, 503)
        _point(row["public"])
        if row["ticket"] is not None:
            check(type(row["ticket"]) is dict and set(row["ticket"]) == TICKET, 503)
            _check_ticket(row["ticket"])
    return sessions


def _current(root, ticket):
    directory = root / "library-v1"
    index = directory / "editions.json"
    if directory.is_symlink() or index.is_symlink() or not index.is_file():
        return False
    history = library_store.state(directory)["history"]
    blob = ticket["blob"]
    if (not history or history[0]["head"] != ticket["head"]
            or any(item["head"] == blob for item in history)
            or history[0]["objects"].get(blob) != ticket["size"]):
        return False
    try:
        info = (directory / (blob + ".blob")).lstat()
    except FileNotFoundError:
        return False
    return stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_size == ticket["size"]


@contextmanager
def _locked(root, expected=None):
    # Use the existing device, edition and phone rotation locks. Never hold
    # them across a chunk read, a network operation or signature verification.
    with desktop_grants._locked(root), library_store.LOCK, \
            closing(sqlite3.connect(root / "phone-access.sqlite3", timeout=2)) as db, db:
        db.execute("BEGIN IMMEDIATE")
        owner = _owner(root, db)
        check(expected is None or owner == expected, 403)
        devices = desktop_grants._read_state(root)["devices"]
        entries = _load(root)
        now = int(time.time())
        live = {key: r for key, r in entries.items()
                if r["owner"] == owner and now < r["expires"] <= now + TTL
                and devices.get(key, {}).get("token") == r["token"]
                and (r["ticket"] is None or _current(root, r["ticket"]))}
        before = library_store.encode(entries)
        try:
            yield live, owner, devices
        finally:
            # Also prune on a denied read. Mutations happen only after validation.
            if before != library_store.encode(live):
                raw = library_store.encode({"v": 1, "sessions": live})
                check(len(raw) <= MAX_STATE, 503)
                library_store.atomic(root / STATE, raw)


def _identity(row):
    return {key: row[key] for key in IDENTITY}


def phone(root, access, handler):
    check(handler.command == "POST" and not handler.headers.get("Authorization"), 400)
    with closing(sqlite3.connect(access.db, timeout=2)) as db:
        owner = _owner(root, db)
    check(access.verify(handler), 401)
    obj = _parse(handler.verified_body)
    action = obj.get("action")
    with _locked(root, owner) as (sessions, _, _devices):
        if action == "list":
            check(set(obj) == {"v", "action"})
            rows = []
            for row in sessions.values():
                item = _identity(row)
                if row["ticket"]:
                    item.update({k: row["ticket"][k] for k in ("head", "blob", "size")})
                rows.append(item)
            return {"v": 1, "devices": rows}
        check(action in ("allow", "revoke"))
        check(_hex(obj.get("device"), 16) and _hex(obj.get("session"), 32))
        row = sessions.get(obj["device"])
        check(row and row["session"] == obj["session"], 403)
        if action == "revoke":
            check(set(obj) == {"v", "action", "session", "device"})
            del sessions[obj["device"]]
        else:
            check(set(obj) == {"v", "action"} | IDENTITY | TICKET)
            check(_identity(obj) == _identity(row) and type(obj["expires"]) is int, 403)
            _check_ticket(obj)
            ticket = {key: obj[key] for key in TICKET}
            check(row["ticket"] is None and _current(root, ticket), 409)
            check(row["expires"] > int(time.time()), 403)
            row["ticket"] = ticket
        return {"v": 1, "session": row["session"]}


def _chunk(root, ticket, number):
    offset = number * library_store.CHUNK
    length = min(library_store.CHUNK, ticket["size"] - offset)
    check(length > 0)
    directory = root / "library-v1"
    path = directory / (ticket["blob"] + ".blob")
    check(not directory.is_symlink() and not path.is_symlink(), 403)
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    with os.fdopen(os.open(path, flags | getattr(os, "O_BINARY", 0)), "rb") as stream:
        info = os.fstat(stream.fileno())
        check(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_size == ticket["size"], 403)
        stream.seek(offset)
        data = stream.read(length)
    check(len(data) == length, 409)
    return hashlib.sha256(data).digest() + data


def _principal(root, auth):
    principal = desktop_grants.authenticate(root, auth)
    check(principal and not principal.legacy, 403)
    return principal.device


def receive(root, env):
    root = Path(root)
    check(env["REQUEST_METHOD"] == "POST", 405)
    check(not env.get("QUERY_STRING") and not env.get("HTTP_TRANSFER_ENCODING"))
    action = env["PATH_INFO"][len(PREFIX):]
    check(action in ("request", "list", "chunk", "finish", "close"), 404)
    auth = env.get("HTTP_AUTHORIZATION", "")
    check(auth, 401)
    # Reject invalid or legacy callers before opening private book state.
    caller = _principal(root, auth)
    length = env.get("CONTENT_LENGTH", "")
    check(re.fullmatch("[1-9][0-9]{0,2}", length) and int(length) <= 512)
    raw = env["wsgi.input"].read(int(length))
    check(len(raw) == int(length))
    obj = _parse(raw)
    with _locked(root) as (sessions, owner, devices):
        device = _principal(root, auth)
        check(device == caller, 403)
        if action == "request":
            check(set(obj) == {"v", "public"})
            _point(obj["public"])
            previous = sessions.get(device)
            if previous and previous["public"] == obj["public"]:
                return {"v": 1, **_identity(previous)}
            row = dict(owner=owner, token=devices[device]["token"], device=device,
                       session=secrets.token_hex(16), public=obj["public"],
                       expires=int(time.time()) + TTL, ticket=None)
            sessions[device] = row
            return {"v": 1, **_identity(row)}
        fields = {"v", "session"}
        if action in ("chunk", "finish"):
            fields.add("blob")
        if action == "chunk":
            fields.add("index")
        check(set(obj) == fields and _hex(obj["session"], 32))
        row = sessions.get(device)
        check(row and row["session"] == obj["session"] and row["expires"] > int(time.time()), 403)
        ticket = row["ticket"]
        if action == "close":
            del sessions[device]
            return obj
        if action == "list":
            books = [{k: ticket[k] for k in TICKET - {"head"}}] if ticket else []
            return {"v": 1, **_identity(row), "books": books}
        check(_hex(obj["blob"], 64))
        check(ticket and obj["blob"] == ticket["blob"], 403)
        if action == "finish":
            # The export boundary. A revoke ordered before this one-use
            # acknowledgement always prevents local publication.
            del sessions[device]
            return obj
        check(type(obj["index"]) is int and 0 <= obj["index"] < 260)
    data = _chunk(root, ticket, obj["index"])
    with _locked(root, owner) as (sessions, _, _devices):
        check(_principal(root, auth) == device and sessions.get(device) == row, 403)
        return data
