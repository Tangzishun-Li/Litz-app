"""Per-device desktop read grants, independent of the legacy single-Mac token.

The legacy ``desktop.sha256`` protocol remains untouched: an old binding keeps
only the original read-only snapshot (monitor, usage, RSS unread), and an old
pair keeps returning the original ``{"token": ...}`` receipt. New devices use
v2 requests that must explicitly select a subset of supported capabilities.
"""

from contextlib import closing, contextmanager
from dataclasses import dataclass
from hashlib import sha256
import hmac
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import stat
import tempfile
import threading
import time

import desktop

FILE = "desktop-devices.v1.json"
BASE = ("monitor", "usage", "unread", "netease")
EXTENDED = ("details", "processes", "ops", "nas")
# Previous phones reject unknown entries in extraSupported / extraGrants.
# Keep the new opt-in separate so they can still list and revoke devices.
SAMPLE = ("flow",)
SUPPORTED = BASE + EXTENDED + SAMPLE
# Known read-only project without a desktop endpoint on this gateway. It is
# reported as unsupported instead of being silently dropped or granted.
UNSUPPORTED = ("nodes",)
LEGACY_GRANTS = ("monitor", "usage", "unread")
MAX_BODY = 4096
MAX_DEVICES = 16
MAX_PENDING = 32
# The previous release could persist up to this many pending invites because
# it checked devices+pending < 48. Existing files up to this hard structural
# bound remain readable/usable; new issuances are always capped at MAX_PENDING.
LEGACY_PENDING_LIMIT = MAX_DEVICES + MAX_PENDING
MAX_FILE = 65536
_THREAD_LOCK = threading.RLock()


@dataclass(frozen=True)
class Principal:
    device: str
    grants: tuple
    legacy: bool

    def allows(self, capability):
        return capability in self.grants


class InvalidGrant(ValueError):
    def __init__(self, kind, unsupported=()):
        super().__init__(kind)
        self.kind = kind
        self.unsupported = tuple(unsupported)


def _unique(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError("duplicate")
    return obj


def _decode(raw):
    if not isinstance(raw, (bytes, bytearray)) or not 0 < len(raw) <= MAX_BODY:
        raise ValueError("size")
    try:
        obj = json.loads(bytes(raw).decode("utf-8", "strict"), object_pairs_hook=_unique)
    except (UnicodeDecodeError, ValueError, RecursionError):
        raise ValueError("json") from None
    if not isinstance(obj, dict):
        raise ValueError("object")
    return obj


def _grant_list(value):
    if not isinstance(value, list) or len(value) > len(SUPPORTED) + len(UNSUPPORTED):
        raise InvalidGrant("missing_or_invalid")
    if any(not isinstance(item, str) or item not in SUPPORTED + UNSUPPORTED for item in value):
        raise InvalidGrant("unknown")
    if len(set(value)) != len(value):
        raise InvalidGrant("duplicate")
    if {"details", "processes", "flow"}.intersection(value) and "monitor" not in value:
        raise InvalidGrant("requires_monitor")
    unsupported = sorted(item for item in value if item in UNSUPPORTED)
    if unsupported:
        raise InvalidGrant("unsupported", unsupported)
    return tuple(sorted(value))


def _books_only(body):
    # A positive capability handshake, not another data grant. Keep v2's
    # existing empty set on disk so older devices and stores remain readable.
    if "booksOnly" not in body:
        return False
    if body["booksOnly"] is not True or body.get("grants") != []:
        raise InvalidGrant("invalid_fields")
    return True


def _is_v2(obj):
    return isinstance(obj, dict) and ("v" in obj or "grants" in obj)


def is_v2_body(raw):
    """Detect the new wire family without changing legacy malformed handling."""

    if not isinstance(raw, (bytes, bytearray)):
        return False
    try:
        obj = json.loads(bytes(raw).decode("utf-8", "strict"), object_pairs_hook=_unique)
        return _is_v2(obj)
    except (UnicodeDecodeError, ValueError, RecursionError):
        return b'"v"' in raw or b'"grants"' in raw


def _empty():
    return {"v": 1, "devices": {}, "pending": {}, "netease": True}


def _read_json(root, name, default):
    root = Path(root)
    try:
        with desktop._file(root, name) as fd:
            raw = os.read(fd, MAX_FILE + 1)
    except FileNotFoundError:
        return default
    if len(raw) > MAX_FILE:
        raise ValueError("large")
    try:
        return json.loads(raw.decode("ascii"), object_pairs_hook=_unique)
    except (UnicodeDecodeError, ValueError, RecursionError):
        raise ValueError("state") from None


def _read_state(root):
    state = _read_json(root, FILE, _empty())
    if (not isinstance(state, dict)
            or not {"v", "devices", "pending"} <= set(state)
            or not set(state) <= {"v", "devices", "pending", "netease", "neteaseScope"}
            or type(state["v"]) is not int or state["v"] != 1
            or not isinstance(state["devices"], dict) or not isinstance(state["pending"], dict)
            or len(state["devices"]) > MAX_DEVICES
            or len(state["pending"]) > LEGACY_PENDING_LIMIT):
        raise ValueError("state")
    if "netease" in state and type(state["netease"]) is not bool:
        raise ValueError("state")
    if ("neteaseScope" in state
            and (not isinstance(state["neteaseScope"], str)
                 or not re.fullmatch(r"(?:[a-f0-9]{32})?", state["neteaseScope"]))):
        raise ValueError("state")
    state["netease"] = state.get("netease", True)
    # Older v2 stores had no admin kill-switch field; absence means enabled.
    for device, row in state["devices"].items():
        if (not isinstance(device, str) or not re.fullmatch("[0-9a-f]{16}", device)
                or not isinstance(row, dict) or set(row) != {"token", "grants"}
                or not isinstance(row["token"], str) or not re.fullmatch("[0-9a-f]{64}", row["token"])):
            raise ValueError("device")
        if tuple(_grant_list(row["grants"])) != tuple(row["grants"]):
            raise ValueError("grants")
    ticket_ids = set()
    for digest, row in state["pending"].items():
        if (not isinstance(digest, str) or not re.fullmatch("[0-9a-f]{64}", digest)
                or not isinstance(row, dict)
                or not {"grants", "expires"} <= set(row)
                or not set(row) <= {"grants", "expires", "ticketId"}
                or type(row["expires"]) is not int or not 0 < row["expires"] <= 253402300799):
            raise ValueError("pending")
        if tuple(_grant_list(row["grants"])) != tuple(row["grants"]):
            raise ValueError("grants")
        if "ticketId" in row:
            ticket = row["ticketId"]
            if not isinstance(ticket, str) or not re.fullmatch("[0-9a-f]{32}", ticket):
                raise ValueError("ticket")
            if ticket in ticket_ids:
                raise ValueError("ticket")
            ticket_ids.add(ticket)
    return state


def _write_state(root, state):
    if (not isinstance(state, dict)
            or len(state.get("devices", ())) > MAX_DEVICES
            or len(state.get("pending", ())) > LEGACY_PENDING_LIMIT):
        raise ValueError("state")
    _write_json(root, FILE, state)


def _write_json(root, name, state):
    root = Path(root)
    raw = json.dumps(state, ensure_ascii=True, sort_keys=True, separators=(",", ":")).encode("ascii")
    if len(raw) > MAX_FILE:
        raise ValueError("state")
    out = tempfile.NamedTemporaryFile(dir=root, delete=False)
    temp = Path(out.name)
    try:
        with out:
            out.write(raw)
            out.flush()
            os.fsync(out.fileno())
        os.replace(temp, root / name)
    finally:
        temp.unlink(missing_ok=True)


@contextmanager
def _locked(root):
    with _THREAD_LOCK, desktop._file(Path(root), "desktop.lock", lock=True):
        yield


@contextmanager
def _link_locked(root, phone):
    # Desktop lock first, then the same write transaction as pair/revoke.
    # Keep both through the snapshot or atomic replacement, never over HTTP.
    with _locked(root):
        if phone is None:  # Direct local helpers only. The gateway requires a receipt.
            yield True
            return
        access, binding = phone
        with closing(sqlite3.connect(access.db, timeout=2)) as db, db:
            try:
                db.execute("BEGIN IMMEDIATE")
                policy = json.loads(access.policy.read_text(encoding="utf-8-sig"))
                row = db.execute("SELECT generation,fingerprint FROM binding WHERE id=1").fetchone()
                generation, fingerprint = binding
                current = (policy.get("mode") == "pinned" and policy.get("generation") == generation
                           and row is not None and row[0] == generation
                           and hmac.compare_digest(row[1], fingerprint))
            except (OSError, ValueError, TypeError, AttributeError, sqlite3.Error):
                current = False
            yield current


def _digest(value):
    return sha256(value.encode("ascii")).hexdigest()


def _error(kind, **extra):
    return {"v": 2, "error": kind, **extra}


def _legacy_active(root, now=None):
    try:
        active, pending, until = desktop._state(root)
        if now is None:
            now = int(time.time())
        # Same validity window as the legacy desktop protocol: both a bound
        # device and a valid pending exchange code may coexist.
        valid_pending = bool(pending and now < until <= now + 900)
        return bool(active), valid_pending
    except (OSError, ValueError):
        return False, False


def _legacy_grants(root):
    out = list(LEGACY_GRANTS)
    try:
        with desktop._file(Path(root), "desktop-netease.sha256") as fd:
            if os.read(fd, 66):
                out.append("netease")
    except (OSError, FileNotFoundError):
        pass
    return sorted(out)


def _device_rows(root, state, legacy_active=None):
    rows = [
        {"device": device, "grants": [g for g in row["grants"] if g in BASE],
         "extraGrants": [g for g in row["grants"] if g in EXTENDED],
         "sampleGrants": [g for g in row["grants"] if g in SAMPLE], "legacy": False}
        for device, row in sorted(state["devices"].items())
    ]
    if legacy_active is None:
        legacy_active, _ = _legacy_active(root)
    if legacy_active:
        rows.append({"device": "legacy", "grants": _legacy_grants(root), "legacy": True})
    return rows


def _prune(state, now):
    expired = [key for key, row in state["pending"].items() if row["expires"] <= now]
    for key in expired:
        del state["pending"][key]
    return bool(expired)


def _shrink_netease(state):
    """Remove only netease grants/pending; keep every other capability."""

    changed = False
    for row in state["devices"].values():
        if "netease" in row["grants"]:
            row["grants"] = [grant for grant in row["grants"] if grant != "netease"]
            changed = True
    kept = {}
    for digest, row in state["pending"].items():
        if "netease" in row["grants"]:
            changed = True
        else:
            kept[digest] = row
    if len(kept) != len(state["pending"]):
        state["pending"] = kept
    return changed


def _validate_scope(scope):
    if not isinstance(scope, str) or not re.fullmatch(r"(?:[a-f0-9]{32})?", scope):
        raise ValueError("scope")
    return scope


def _sync_link_scope_locked(root, state, scope):
    # None means no options to reconcile. An empty scope explicitly invalidates
    # old music grants, even when the saved scope is already empty.
    if scope is None or (scope == "" and not (Path(root) / FILE).is_file()):
        return
    _validate_scope(scope)
    changed = state.get("neteaseScope") != scope
    if scope and not changed:
        return
    removed = _shrink_netease(state)
    if changed or removed:
        state["neteaseScope"] = scope
        _write_state(root, state)


def _new_ticket_id(state):
    used = {row.get("ticketId") for row in state["pending"].values() if "ticketId" in row}
    while True:
        ticket = secrets.token_hex(16)
        if ticket not in used:
            return ticket


def _pending_by_ticket(state, ticket):
    for digest, row in state["pending"].items():
        if row.get("ticketId") == ticket:
            return digest, row
    return None, None


def _issue_code():
    while True:
        code = secrets.token_bytes(12)
        import base64
        text = base64.b32encode(code).decode("ascii").rstrip("=")
        if re.fullmatch("[A-Z2-7]{20}", text):
            return text


def handle_link(root, raw, *, phone=None, netease_scope=None):
    """Handle phone-signed v2 desktop management after caller verification."""

    try:
        body = _decode(raw)
        if not isinstance(body.get("v"), int) or isinstance(body.get("v"), bool) or body.get("v") != 2:
            raise InvalidGrant("missing_or_invalid_v")
        action = body.get("action")
        if action not in ("status", "devices", "issue", "cancel", "revoke"):
            raise InvalidGrant("unknown_action")
        allowed = {
            "status": {"v", "action"},
            "devices": {"v", "action"},
            "issue": {"v", "action", "grants"},
            "cancel": {"v", "action"},
            "revoke": {"v", "action", "device"},
        }[action]
        if action == "issue":
            if not allowed <= set(body) or not set(body) <= allowed | {"replaceId", "booksOnly"}:
                raise InvalidGrant("invalid_fields")
        elif action == "cancel":
            if not allowed <= set(body) or not set(body) <= allowed | {"ticketId"}:
                raise InvalidGrant("invalid_fields")
        elif set(body) != allowed:
            raise InvalidGrant("invalid_fields")
        replace_id = None
        cancel_ticket = None
        if action == "issue" and "replaceId" in body:
            replace_id = body["replaceId"]
            if not isinstance(replace_id, str) or not re.fullmatch("[0-9a-f]{32}", replace_id):
                raise InvalidGrant("invalid_fields")
        if action == "cancel" and "ticketId" in body:
            cancel_ticket = body["ticketId"]
            if not isinstance(cancel_ticket, str) or not re.fullmatch("[0-9a-f]{32}", cancel_ticket):
                raise InvalidGrant("invalid_fields")
        with _link_locked(root, phone) as current:
            if not current:
                return 401, None
            now = int(time.time())
            state = _read_state(root)
            _sync_link_scope_locked(root, state, netease_scope)
            dirty = _prune(state, now)
            if action in ("status", "devices"):
                active_legacy, pending_legacy = _legacy_active(root, now)
                devices = _device_rows(root, state, active_legacy)
                if action == "devices":
                    if dirty:
                        _write_state(root, state)
                    return 200, {"v": 2, "devices": devices}
                reply = {
                    "v": 2,
                    "enabled": bool(devices or state["pending"] or active_legacy),
                    "expiresAt": min((row["expires"] for row in state["pending"].values()), default=0),
                    "pending": len(state["pending"]) + int(pending_legacy),
                    "pendingIds": sorted(
                        row["ticketId"] for row in state["pending"].values()
                        if "ticketId" in row),
                    "bookRequests": True,
                    "legacy": active_legacy,
                    "devices": devices,
                    "supported": list(BASE), "extraSupported": list(EXTENDED),
                    "sampleSupported": list(SAMPLE),
                    "unsupported": list(UNSUPPORTED),
                }
                if dirty:
                    _write_state(root, state)
                return 200, reply
            if action == "issue":
                books_only = _books_only(body)
                grants = _grant_list(body.get("grants"))
                if "netease" in grants and not state.get("netease", True):
                    return 403, _error("netease_disabled")
                replace_key = None
                if replace_id is not None:
                    replace_key, _ = _pending_by_ticket(state, replace_id)
                    if replace_key is None:
                        return 409, _error("not_found")
                elif len(state["pending"]) >= MAX_PENDING:
                    raise InvalidGrant("capacity")
                code = _issue_code()
                digest = _digest(code)
                while digest in state["pending"]:
                    code = _issue_code()
                    digest = _digest(code)
                ticket_id = _new_ticket_id(state)
                if replace_key is not None:
                    del state["pending"][replace_key]
                until = now + 900
                state["pending"][digest] = {
                    "grants": list(grants), "expires": until, "ticketId": ticket_id}
                _write_state(root, state)
                return 200, {
                    "v": 2, "code": code, "expiresAt": until,
                    "ticketId": ticket_id, "grants": list(grants),
                    "bookRequests": True,
                    **({"booksOnly": True} if books_only else {}),
                    "supported": list(BASE), "extraSupported": list(EXTENDED),
                    "sampleSupported": list(SAMPLE),
                    "unsupported": list(UNSUPPORTED),
                }
            if action == "cancel":
                if cancel_ticket is None:
                    count = len(state["pending"])
                    state["pending"].clear()
                    _write_state(root, state)
                    return 200, {"v": 2, "cancelled": count}
                key, _ = _pending_by_ticket(state, cancel_ticket)
                if key is not None:
                    del state["pending"][key]
                    _write_state(root, state)
                    return 200, {"v": 2, "cancelled": 1}
                if dirty:
                    _write_state(root, state)
                return 200, {"v": 2, "cancelled": 0}
            device = body.get("device")
            if not isinstance(device, str) or not (
                    device == "legacy" or re.fullmatch("[0-9a-f]{16}", device)):
                raise InvalidGrant("invalid_device")
            if device == "legacy":
                active, pending = _legacy_active(root, now)
                desktop._replace(Path(root), "")
                return 200, {"v": 2, "device": "legacy", "revoked": bool(active or pending)}
            removed = state["devices"].pop(device, None) is not None
            _write_state(root, state)
            return 200, {"v": 2, "device": device, "revoked": removed}
    except InvalidGrant as exc:
        extra = {"unsupported": list(exc.unsupported)} if exc.unsupported else {}
        return 400, _error(exc.kind, **extra)
    except (OSError, ValueError):
        return 503, _error("unavailable")


def _issue_device_locked(root, state, digest, requested, books_only):
    """Atomically consume one checked, unexpired invitation and add its device."""

    if len(state["devices"]) >= MAX_DEVICES:
        return 409, _error("capacity")
    device = secrets.token_hex(8)
    while device in state["devices"]:
        device = secrets.token_hex(8)
    token = secrets.token_urlsafe(32)
    state["devices"][device] = {"token": _digest(token), "grants": list(requested)}
    del state["pending"][digest]
    _write_state(root, state)
    return 200, {
        "v": 2, "token": token, "device": device,
        "grants": list(requested),
        **({"booksOnly": True} if books_only else {}),
    }


def handle_pair(root, raw):
    """Redeem a v2 one-time code into a scoped desktop device token."""

    try:
        body = _decode(raw)
        books_only = _books_only(body)
        if not (set(body) - {"booksOnly"} == {"v", "code", "grants"}
                and type(body.get("v")) is int and body["v"] == 2):
            raise InvalidGrant("invalid_fields")
        code = body.get("code")
        if not isinstance(code, str) or not re.fullmatch("[A-Z2-7]{20}", code):
            return 401, None
        requested = _grant_list(body.get("grants"))
        now = int(time.time())
        digest = _digest(code)
        with _locked(root):
            state = _read_state(root)
            if "netease" in requested and not state.get("netease", True):
                return 403, _error("netease_disabled")
            dirty = _prune(state, now)
            pending = state["pending"].get(digest)
            if pending is None:
                if dirty:
                    _write_state(root, state)
                return 401, None
            if tuple(pending["grants"]) != requested:
                if dirty:
                    _write_state(root, state)
                return 403, _error("grant_mismatch")
            return _issue_device_locked(root, state, digest, requested, books_only)
    except InvalidGrant as exc:
        extra = {"unsupported": list(exc.unsupported)} if exc.unsupported else {}
        return 400, _error(exc.kind, **extra)
    except (OSError, ValueError):
        return 503, _error("unavailable")


def authenticate(root, auth):
    """Return a Principal for a new or legacy desktop bearer, else None."""

    if not isinstance(auth, str) or not re.fullmatch(r"Bearer [A-Za-z0-9_-]{43}", auth):
        return None
    digest = _digest(auth[7:])
    try:
        state = _read_state(root)
    except (OSError, ValueError):
        return None
    for device, row in state["devices"].items():
        if hmac.compare_digest(row["token"], digest):
            return Principal(device=device, grants=tuple(row["grants"]), legacy=False)
    try:
        if desktop.authorized(root, auth):
            return Principal(device="legacy", grants=tuple(_legacy_grants(root)), legacy=True)
    except (OSError, ValueError):
        return None
    return None


def netease_enabled(root):
    try:
        return bool(_read_state(root).get("netease", True))
    except (OSError, ValueError):
        return False


def sync_netease_scope(root, scope):
    """Adopt the current gateway NetEase generation; unknown grants shrink."""

    if not isinstance(scope, str) or not re.fullmatch("[0-9a-f]{32}", scope):
        raise ValueError("scope")
    with _locked(root):
        state = _read_state(root)
        stored = state.get("neteaseScope")
        if stored == scope:
            return False
        _shrink_netease(state)
        state["neteaseScope"] = scope
        _write_state(root, state)
        return True


def invalidate_netease_generation(root, scope):
    """Binding changed/unbound/missing: shrink netease, keep other grants."""

    _validate_scope(scope)
    root = Path(root)
    if not (root / FILE).is_file():
        return False
    with _locked(root):
        state = _read_state(root)
        changed = _shrink_netease(state)
        if state.get("neteaseScope") != scope:
            state["neteaseScope"] = scope
            changed = True
        if changed:
            _write_state(root, state)
        return changed


def reauthorize_netease(root, auth, scope, device):
    """Atomically reconcile binding generation and re-check a v2 grant."""

    if (not isinstance(auth, str)
            or not re.fullmatch("Bearer [A-Za-z0-9_-]{43}", auth)):
        return 401, None
    digest = _digest(auth[7:])
    try:
        if not isinstance(scope, str) or not re.fullmatch("[0-9a-f]{32}", scope):
            return 403, None
        with _locked(root):
            state = _read_state(root)
            current = None
            for device_id, row in state["devices"].items():
                if hmac.compare_digest(row["token"], digest):
                    current = (device_id, row)
                    break
            if current is None:
                return 401, None
            stored = state.get("neteaseScope")
            # A direct first read after upgrade can precede any link/status
            # request. A missing generation cannot prove who granted access.
            if stored != scope:
                _shrink_netease(state)
                state["neteaseScope"] = scope
                _write_state(root, state)
                return 403, None
            device_id, row = current
            if (device_id != device or not state.get("netease", True)
                    or "netease" not in row["grants"]):
                return 403, None
            return 200, Principal(
                device=device_id, grants=tuple(row["grants"]), legacy=False)
    except (OSError, ValueError):
        return 401, None


def disable_netease_locked(root):
    """Admin kill-switch; caller holds the desktop lock.

    Remove netease from every v2 device and drop pending invites that carried
    it. Other grants remain intact. Re-enabling will not restore any of these
    stripped grants.
    """

    state = _read_state(root)
    state["netease"] = False
    _shrink_netease(state)
    _write_state(root, state)


def enable_netease_locked(root, scope=None):
    """Admin re-enable for legacy/new grants; never revives stripped devices."""

    state = _read_state(root)
    changed = False
    if scope is not None:
        if not isinstance(scope, str) or not re.fullmatch("[0-9a-f]{32}", scope):
            raise ValueError("scope")
        stored = state.get("neteaseScope")
        if stored is None or stored != scope:
            # Old/unknown or previous-generation netease grants must be
            # explicitly re-issued, never silently attached to a new account.
            _shrink_netease(state)
            state["neteaseScope"] = scope
            changed = True
    if not state.get("netease", True):
        state["netease"] = True
        changed = True
    if changed:
        _write_state(root, state)


def revoke_all_locked(root):
    """Legacy global revoke also removes new devices/pending (caller holds lock)."""

    state = _read_state(root)
    if state["devices"] or state["pending"]:
        replacement = _empty()
        replacement["netease"] = state.get("netease", True)
        _write_state(root, replacement)


def legacy_grants_for_new_request():
    return tuple(LEGACY_GRANTS)
