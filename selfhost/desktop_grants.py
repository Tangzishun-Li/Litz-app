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
import stat
import tempfile
import threading
import time

import desktop

FILE = "desktop-devices.v1.json"
SUPPORTED = ("monitor", "usage", "unread", "netease")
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
    unsupported = sorted(item for item in value if item in UNSUPPORTED)
    if unsupported:
        raise InvalidGrant("unsupported", unsupported)
    return tuple(sorted(value))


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


def _read_state(root):
    root = Path(root)
    try:
        with desktop._file(root, FILE) as fd:
            raw = os.read(fd, MAX_FILE + 1)
    except FileNotFoundError:
        return _empty()
    if len(raw) > MAX_FILE:
        raise ValueError("large")
    try:
        state = json.loads(raw.decode("ascii"), object_pairs_hook=_unique)
    except (UnicodeDecodeError, ValueError, RecursionError):
        raise ValueError("state") from None
    if (not isinstance(state, dict)
            or not {"v", "devices", "pending"} <= set(state)
            or not set(state) <= {"v", "devices", "pending", "netease"}
            or type(state["v"]) is not int or state["v"] != 1
            or not isinstance(state["devices"], dict) or not isinstance(state["pending"], dict)
            or len(state["devices"]) > MAX_DEVICES
            or len(state["pending"]) > LEGACY_PENDING_LIMIT):
        raise ValueError("state")
    if "netease" in state and type(state["netease"]) is not bool:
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
    for digest, row in state["pending"].items():
        if (not isinstance(digest, str) or not re.fullmatch("[0-9a-f]{64}", digest)
                or not isinstance(row, dict) or set(row) != {"grants", "expires"}
                or type(row["expires"]) is not int or not 0 < row["expires"] <= 253402300799):
            raise ValueError("pending")
        if tuple(_grant_list(row["grants"])) != tuple(row["grants"]):
            raise ValueError("grants")
    return state


def _write_state(root, state):
    root = Path(root)
    if (not isinstance(state, dict)
            or len(state.get("devices", ())) > MAX_DEVICES
            or len(state.get("pending", ())) > LEGACY_PENDING_LIMIT):
        raise ValueError("state")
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
        os.replace(temp, root / FILE)
    finally:
        temp.unlink(missing_ok=True)


@contextmanager
def _locked(root):
    with _THREAD_LOCK, desktop._file(Path(root), "desktop.lock", lock=True):
        yield


def _digest(value):
    return sha256(value.encode("ascii")).hexdigest()


def _error(kind, **extra):
    return {"v": 2, "error": kind, **extra}


def _legacy_active(root):
    try:
        active, pending, _ = desktop._state(root)
        return bool(active), bool(pending)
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


def _device_rows(root, state):
    rows = [
        {"device": device, "grants": list(row["grants"]), "legacy": False}
        for device, row in sorted(state["devices"].items())
    ]
    active, _ = _legacy_active(root)
    if active:
        rows.append({"device": "legacy", "grants": _legacy_grants(root), "legacy": True})
    return rows


def _prune(state, now):
    expired = [key for key, row in state["pending"].items() if row["expires"] <= now]
    for key in expired:
        del state["pending"][key]
    return bool(expired)


def _issue_code():
    while True:
        code = secrets.token_bytes(12)
        import base64
        text = base64.b32encode(code).decode("ascii").rstrip("=")
        if re.fullmatch("[A-Z2-7]{20}", text):
            return text


def handle_link(root, raw):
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
        if set(body) != allowed:
            raise InvalidGrant("invalid_fields")
        now = int(time.time())
        with _locked(root):
            state = _read_state(root)
            dirty = _prune(state, now)
            if action in ("status", "devices"):
                devices = _device_rows(root, state)
                if action == "devices":
                    if dirty:
                        _write_state(root, state)
                    return 200, {"v": 2, "devices": devices}
                active_legacy, pending_legacy = _legacy_active(root)
                reply = {
                    "v": 2,
                    "enabled": bool(devices or state["pending"] or active_legacy),
                    "expiresAt": min((row["expires"] for row in state["pending"].values()), default=0),
                    "pending": len(state["pending"]) + int(pending_legacy and not active_legacy),
                    "legacy": active_legacy,
                    "devices": devices,
                    "supported": list(SUPPORTED),
                    "unsupported": list(UNSUPPORTED),
                }
                if dirty:
                    _write_state(root, state)
                return 200, reply
            if action == "issue":
                grants = _grant_list(body.get("grants"))
                if "netease" in grants and not state.get("netease", True):
                    return 403, _error("netease_disabled")
                if len(state["pending"]) >= MAX_PENDING:
                    raise InvalidGrant("capacity")
                code = _issue_code()
                digest = _digest(code)
                while digest in state["pending"]:
                    code = _issue_code()
                    digest = _digest(code)
                until = now + 900
                state["pending"][digest] = {"grants": list(grants), "expires": until}
                _write_state(root, state)
                return 200, {
                    "v": 2, "code": code, "expiresAt": until,
                    "grants": list(grants), "supported": list(SUPPORTED),
                    "unsupported": list(UNSUPPORTED),
                }
            if action == "cancel":
                count = len(state["pending"])
                state["pending"].clear()
                _write_state(root, state)
                return 200, {"v": 2, "cancelled": count}
            device = body.get("device")
            if not isinstance(device, str) or not (
                    device == "legacy" or re.fullmatch("[0-9a-f]{16}", device)):
                raise InvalidGrant("invalid_device")
            if device == "legacy":
                active, pending = _legacy_active(root)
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


def handle_pair(root, raw):
    """Redeem a v2 one-time code into a scoped desktop device token."""

    try:
        body = _decode(raw)
        if not (set(body) == {"v", "code", "grants"}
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
            }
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


def disable_netease_locked(root):
    """Admin kill-switch; caller holds the desktop lock.

    Remove netease from every v2 device and drop pending invites that carried
    it. Other grants remain intact. Re-enabling will not restore any of these
    stripped grants.
    """

    state = _read_state(root)
    state["netease"] = False
    for row in state["devices"].values():
        row["grants"] = [g for g in row["grants"] if g != "netease"]
    state["pending"] = {
        digest: row for digest, row in state["pending"].items()
        if "netease" not in row["grants"]
    }
    _write_state(root, state)


def enable_netease_locked(root):
    """Admin re-enable for legacy/new grants; never revives stripped devices."""

    state = _read_state(root)
    if not state.get("netease", True):
        state["netease"] = True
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
