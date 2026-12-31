"""Two-minute desktop sessions. Only a previously signed phone can approve."""

from collections import deque
from contextlib import closing
import hmac
import json
from pathlib import Path
import re
import secrets
import sqlite3
import threading
import time

import desktop_grants as grants


FILE = "desktop-qr.v1.json"
MAX_BODY = 1024
TTL = 120
MAX_SESSIONS = 16
MAX_CREATES = 12
PLATFORMS = ("windows", "macos", "linux")
# Also bound unknown-ID traffic before touching the cross-process desktop lock.
_REQUESTS = deque(maxlen=128)
_REQUEST_LOCK = threading.Lock()
_DESKTOP_SLOTS = threading.BoundedSemaphore(3)


def _matches(pattern, value):
    return isinstance(value, str) and re.fullmatch(pattern, value) is not None


def _receipt(binding):
    return (isinstance(binding, (list, tuple)) and len(binding) == 2
            and isinstance(binding[0], str) and 0 < len(binding[0]) <= 128
            and _matches("[a-f0-9]{64}", binding[1]))


def _read(root):
    data = grants._read_json(root, FILE, {"v": 1, "window": 0, "creates": 0, "sessions": {}})
    if (not isinstance(data, dict) or set(data) != {"v", "window", "creates", "sessions"}
            or type(data["v"]) is not int or data["v"] != 1
            or type(data["window"]) is not int or type(data["creates"]) is not int
            or not 0 <= data["creates"] <= MAX_CREATES
            or not isinstance(data["sessions"], dict) or len(data["sessions"]) > MAX_SESSIONS):
        raise ValueError("sessions")
    for key, row in data["sessions"].items():
        if (not _matches("[a-f0-9]{64}", key) or not isinstance(row, dict)
                or set(row) != {"platform", "secret", "expires", "status", "binding", "poll",
                                "grants", "scope"}
                or not _matches("[a-f0-9]{64}", row["secret"]) or not _receipt(row["binding"])
                or row["platform"] not in PLATFORMS
                or row["status"] not in ("pending", "scanned", "approved", "denied")
                or type(row["expires"]) is not int or type(row["poll"]) is not int):
            raise ValueError("session")
        if row["status"] == "approved":
            if (list(grants._grant_list(row["grants"])) != row["grants"]
                    or ("netease" in row["grants"]) != bool(grants._validate_scope(row["scope"]))):
                raise ValueError("approval")
        elif row["grants"] is not None or row["scope"] != "":
            raise ValueError("approval")
    return data


def _check(row):
    # For visual comparison only. Neither endpoint accepts this number as proof.
    digest = grants._digest("check:" + row["secret"])
    return f"{int(digest, 16) % 1000000:06d}"


def _ticket(key, row):
    # The approval is also a v2 pending entry. This domain cannot be a manual
    # 20-character code, even on an older server. Existing revoke, cancel-all,
    # music scope invalidation, expiry and quota checks cover both paths.
    payload = json.dumps([key, row["secret"], row["binding"], row["expires"],
                          row["grants"], row["scope"]], separators=(",", ":"))
    return grants._digest("desktop-qr:1:" + payload)


def _decode(raw):
    if not isinstance(raw, bytes) or not 0 < len(raw) <= MAX_BODY:
        raise ValueError("size")
    body = grants._decode(raw)
    if type(body.get("v")) is not int or body["v"] != 1:
        raise ValueError("version")
    return body


def _ok(status, **values):
    return 200, {"v": 1, "status": status, **values}


def _active(row, now):
    return 0 < row["expires"] - now <= TTL


def _create(root, access, platform):
    data = _read(root)
    now = int(time.time())
    if not 0 <= now - data["window"] < 60:
        data.update(window=now, creates=0)
    if data["creates"] >= MAX_CREATES:
        return 429, None
    sessions = data["sessions"] = {k: r for k, r in data["sessions"].items() if _active(r, now)}
    if len(sessions) >= MAX_SESSIONS:
        return 409, None
    # Anonymous creation cannot activate a phone or initialize its database.
    if not Path(access.policy).is_file() or not Path(access.db).is_file():
        return 404, None
    policy = json.loads(Path(access.policy).read_text(encoding="utf-8-sig"))
    if policy.get("mode") != "pinned":
        return 404, None
    with closing(sqlite3.connect(Path(access.db).resolve().as_uri() + "?mode=ro",
                                 uri=True, timeout=1)) as db:
        binding = db.execute("SELECT generation,fingerprint FROM binding WHERE id=1").fetchone()
    if not _receipt(binding) or binding[0] != policy.get("generation"):
        return 404, None
    session_id = secrets.token_hex(16)
    key = grants._digest(session_id)
    if key in sessions:
        return 503, None
    secret = secrets.token_urlsafe(32)
    row = dict(platform=platform, secret=grants._digest(secret), expires=now + TTL,
               status="pending", binding=list(binding), poll=0, grants=None, scope="")
    sessions[key] = row
    data["creates"] += 1
    grants._write_json(root, FILE, data)
    return _ok("pending", id=session_id, secret=secret, check=_check(row), ttl=TTL)


def _sync_music(root, state, scope):
    current = scope() if scope is not None else None
    grants._sync_link_scope_locked(root, state, current)
    return current if current and state["netease"] else None


def _approve(root, data, key, row, selected, scope):
    state = grants._read_state(root)
    music = ""
    if "netease" in selected:
        music = _sync_music(root, state, scope)
        if not music:
            return 403
    now = int(time.time())
    grants._prune(state, now)
    if not _active(row, now):
        return 410
    if len(state["pending"]) >= grants.MAX_PENDING or len(state["devices"]) >= grants.MAX_DEVICES:
        return 409
    row.update(status="approved", grants=selected, scope=music)
    digest = _ticket(key, row)
    if digest in state["pending"]:
        return 409
    # Neither file alone authorizes redemption. Publish the v2 entry last.
    grants._write_json(root, FILE, data)
    if not _active(row, int(time.time())):
        return 410
    state["pending"][digest] = {"grants": selected, "expires": row["expires"]}
    grants._write_state(root, state)
    return 200


def handle_phone(root, raw, *, phone, scope=None):
    """Pass the verified body and (DeviceAccess, verified_binding) from the same request."""

    if (not isinstance(phone, tuple) or len(phone) != 2 or not _receipt(phone[1])
            or getattr(phone[0], "audience", "seoul") != "seoul"):
        return 401, None
    try:
        body = _decode(raw)
        action, session_id = body.get("action"), body.get("id")
        if action not in ("scan", "approve", "deny") or not _matches("[a-f0-9]{32}", session_id):
            return 400, None
        fields = {"v", "action", "id"}
        if action == "approve":
            if set(body) - {"booksOnly"} != fields | {"grants"}:
                return 400, None
            selected = list(grants._grant_list(body["grants"]))
            books = grants._books_only(body)
            if not selected and not books:
                return 400, None
        elif set(body) != fields:
            return 400, None
    except ValueError:
        return 400, None
    try:
        with grants._link_locked(root, phone) as current:
            if not current:
                return 401, None
            data = _read(root)
            key = grants._digest(session_id)
            row = data["sessions"].get(key)
            now = int(time.time())
            if row is None or not _active(row, now):
                return 410, None
            if row["binding"] != list(phone[1]):
                return 403, None
            if action == "scan" and row["status"] in ("pending", "scanned"):
                if row["status"] == "pending":
                    row.update(status="scanned", poll=0)
                    grants._write_json(root, FILE, data)
                return _ok("scanned", id=session_id, platform=row["platform"],
                           check=_check(row), ttl=row["expires"] - now)
            if row["status"] != "scanned":
                return 409, None
            if action == "deny":
                row["status"] = "denied"
                grants._write_json(root, FILE, data)
                return _ok("denied", id=session_id)
            status = _approve(root, data, key, row, selected, scope)
            if status != 200:
                return status, None
            return _ok("approved", id=session_id, grants=selected, **({"booksOnly": True} if books else {}))
    except (OSError, ValueError, TypeError, AttributeError, sqlite3.Error, RecursionError):
        return 503, None


def _find(data, key, secret):
    row = data["sessions"].get(key)
    if row is None or not hmac.compare_digest(row["secret"], secret):
        return None
    return row


def _claim(root, key, secret, phone, scope):
    # The desktop lock was released before acquiring the joint lock. Re-read
    # both records in case cancellation, revocation or another poll won.
    with grants._link_locked(root, phone) as current:
        if not current:
            return 403, None
        data = _read(root)
        row = _find(data, key, secret)
        if (row is None or row["status"] != "approved" or row["binding"] != phone[1]
                or not _active(row, int(time.time()))):
            return 410, None
        state = grants._read_state(root)
        digest = _ticket(key, row)
        if row["scope"] and _sync_music(root, state, scope) != row["scope"]:
            return 403, None
        if state["pending"].get(digest) != {"grants": row["grants"], "expires": row["expires"]}:
            return 410, None
        if len(state["devices"]) >= grants.MAX_DEVICES:
            return 409, None
        del data["sessions"][key]
        grants._write_json(root, FILE, data)
        if not _active(row, int(time.time())):
            return 410, None
        status, receipt = grants._issue_device_locked(
            root, state, digest, row["grants"], not row["grants"])
        return _ok("approved", receipt=receipt) if status == 200 else (status, None)


def _desktop(root, body, access, scope):
    action = body.get("action")
    if action == "create":
        if set(body) != {"v", "action", "platform"} or body["platform"] not in PLATFORMS:
            return 400, None
        with grants._locked(root):
            return _create(root, access, body["platform"])
    if (action not in ("poll", "cancel") or set(body) != {"v", "action", "id", "secret"}
            or not _matches("[a-f0-9]{32}", body["id"])
            or not _matches("[A-Za-z0-9_-]{43}", body["secret"])):
        return 400, None
    key, secret = grants._digest(body["id"]), grants._digest(body["secret"])
    with grants._locked(root):
        data = _read(root)
        row = _find(data, key, secret)
        if row is None:
            return 410, None
        now = int(time.time())
        if action == "cancel" or not _active(row, now):
            if row["status"] == "approved":
                state = grants._read_state(root)
                if state["pending"].pop(_ticket(key, row), None) is not None:
                    grants._write_state(root, state)
            del data["sessions"][key]
            grants._write_json(root, FILE, data)
            if action == "cancel":
                return _ok("cancelled")
            return _ok("denied" if row["status"] == "denied" else "expired")
        if row["status"] == "denied":
            return _ok("denied")
        if row["status"] != "approved":
            # At most one waiting poll per session per second across processes.
            if row["poll"] == now:
                return 429, None
            row["poll"] = now
            grants._write_json(root, FILE, data)
            return _ok(row["status"], ttl=row["expires"] - now)
    return _claim(root, key, secret, (access, row["binding"]), scope)


def handle_desktop(root, raw, *, access, scope=None):
    """Unsigned endpoint. The desktop secret is never a phone or device credential."""

    if access is None or getattr(access, "audience", "seoul") != "seoul":
        return 404, None
    with _REQUEST_LOCK:
        now = time.monotonic()
        if len(_REQUESTS) == _REQUESTS.maxlen and now - _REQUESTS[0] < 1:
            return 429, None
        _REQUESTS.append(now)
    try:
        body = _decode(raw)
    except ValueError:
        return 400, None
    if not _DESKTOP_SLOTS.acquire(blocking=False):
        return 429, None
    try:
        return _desktop(root, body, access, scope)
    except (OSError, ValueError, TypeError, AttributeError, sqlite3.Error, RecursionError):
        return 503, None
    finally:
        _DESKTOP_SLOTS.release()
