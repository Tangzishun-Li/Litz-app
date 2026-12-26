"""Narrow read-only snapshots for Litz on macOS. No phone or service keys leave the gateway."""
from contextlib import contextmanager
from hashlib import sha256
from http.client import HTTPSConnection
from pathlib import Path
from urllib.parse import urlencode, urlsplit
import base64
import hmac
import json
import os
import re
import secrets
import stat
import tempfile
import threading
import time


SECRET = "desktop.sha256"
PAIR_BYTES = 128
LABELS = {"seoul": "服务器", "linux": "Linux", "windows": "Windows", "pc": "主电脑"}


def _digest(text):
    return sha256(text.encode("ascii")).hexdigest()


def _private(info, mask):
    return os.name != "posix" or (info.st_uid == os.geteuid() and not info.st_mode & mask)


@contextmanager
def _file(root, name, *, lock=False):
    # Do not follow a state directory or file supplied by another user.
    directory = root.lstat()
    if not stat.S_ISDIR(directory.st_mode) or not _private(directory, 0o022):
        raise PermissionError()
    path = root / name
    if path.is_symlink():
        raise PermissionError()
    flags = (os.O_RDWR | os.O_CREAT) if lock else os.O_RDONLY
    flags |= getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    fd = os.open(path, flags, 0o600)
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or not _private(info, 0o077):
            raise PermissionError()
        if lock:
            # Lock a stable inode, never the file replaced by the transaction.
            if os.name == "nt":
                import msvcrt
                msvcrt.locking(fd, msvcrt.LK_LOCK, 1)
            else:
                import fcntl
                fcntl.flock(fd, fcntl.LOCK_EX)
        yield fd
    finally:
        os.close(fd)


def _state(root):
    # Compatibility with the CLI's single hex digest. Only while a code is
    # pending, append its digest and expiry to the SAME atomic record.
    try:
        with _file(root, SECRET) as fd:
            raw = os.read(fd, 200).decode("ascii")
    except FileNotFoundError:
        return "", "", 0
    if re.fullmatch("[0-9a-f]{64}", raw):
        return raw, "", 0
    match = re.fullmatch(r"([0-9a-f]{64}|)\n([0-9a-f]{64})\n([0-9]{1,12})", raw)
    if not match:
        raise ValueError("Invalid desktop state")
    return match[1], match[2], int(match[3])


def _replace(root, active, pending="", until=0):
    if not active and not pending:
        (root / SECRET).unlink(missing_ok=True)
        return
    record = active + (f"\n{pending}\n{until}" if pending else "")
    out = tempfile.NamedTemporaryFile(dir=root, delete=False)
    temp = Path(out.name)
    try:
        with out:
            out.write(record.encode("ascii"))
            out.flush()
            os.fsync(out.fileno())
        os.replace(temp, root / SECRET)
    finally:
        temp.unlink(missing_ok=True)


def _rotate(root):
    token = secrets.token_urlsafe(32)
    _replace(root, _digest(token))
    return token


def issue(root):
    """CLI-only immediate rotation. Invalidate pending codes too."""
    with _file(root, "desktop.lock", lock=True):
        return _rotate(root)


def revoke(root):
    with _file(root, "desktop.lock", lock=True):
        _replace(root, "")
        # An old admin "revoke Mac" action remains fail-safe for new devices
        # created through the v2 phone API as well.
        try:
            import desktop_grants
            desktop_grants.revoke_all_locked(root)
        except Exception:
            raise OSError("desktop revoke failed") from None


def authorized(root, authorization):
    if not isinstance(authorization, str) or not re.fullmatch(r"Bearer [A-Za-z0-9_-]{43}", authorization):
        return False
    try:
        active, _, _ = _state(root)
    except (OSError, ValueError):
        return False
    return hmac.compare_digest(active, _digest(authorization[7:]))


def _field(body, key):
    if not isinstance(body, bytes) or not 0 < len(body) <= PAIR_BYTES:
        return None
    try:
        # A dict alone silently accepts duplicate field names.
        obj = json.loads(body.decode("utf-8"), object_pairs_hook=lambda pairs: dict(pairs) if len(pairs) == 1 else None)
    except ValueError:
        return None
    if isinstance(obj, dict) and isinstance(obj.get(key), str):
        return obj[key]
    return None


def link(root, body, *, phone=None, netease_scope=None):
    """HTTP callers must pass the phone and binding verified with this body."""
    import desktop_grants
    if desktop_grants.is_v2_body(body):
        return desktop_grants.handle_link(root, body, phone=phone, netease_scope=netease_scope)
    action = _field(body, "action")
    if action not in ("status", "issue", "cancel", "revoke"):
        return 400, None
    try:
        with desktop_grants._link_locked(root, phone) as current:
            if not current:
                return 401, None
            if action == "revoke":
                _replace(root, "")
                try:
                    desktop_grants.revoke_all_locked(root)
                except Exception:
                    return 503, None
                return 200, dict(enabled=False, expiresAt=0)
            active, pending, until = _state(root)
            now = int(time.time())
            if action == "issue":
                code = base64.b32encode(secrets.token_bytes(12)).decode("ascii").rstrip("=")
                until = now + 900
                _replace(root, active, _digest(code), until)
                return 200, dict(enabled=bool(active), expiresAt=until, code=code)
            if action == "cancel" or (pending and not now < until <= now + 900):
                if pending:
                    _replace(root, active)
                until = 0
            return 200, dict(enabled=bool(active), expiresAt=until)
    except (OSError, ValueError):
        return 503, None


def pair(root, body):
    """Redeem once, returning the new credential only to the requesting Mac."""
    try:
        import desktop_grants
        if desktop_grants.is_v2_body(body):
            return desktop_grants.handle_pair(root, body)
    except (OSError, ValueError):
        pass
    code = _field(body, "code")
    if not code or not re.fullmatch("[A-Z2-7]{20}", code):
        return 401, None
    try:
        # Anonymous requests cannot create state in an unconfigured gateway.
        if not (root / SECRET).is_file():
            return 401, None
        with _file(root, "desktop.lock", lock=True):
            _, pending, until = _state(root)
            now = int(time.time())
            if now < until <= now + 900 and hmac.compare_digest(pending, _digest(code)):
                return 200, dict(token=_rotate(root))
    except (OSError, ValueError):
        return 401, None
    return 401, None


def _percent(value):
    return type(value) in (int, float) and 0 <= value <= 100


def _node(key, item, now):
    # Never project the source object, history, relay IDs, addresses or other telemetry.
    name = item.get("name")
    if (not isinstance(name, str) or not re.fullmatch(r"[\w ·()（）-]{1,48}", name)
            or not name.strip() or re.search(r"[A-Za-z0-9_-]{24,}|[0-9]{6,}", name)):
        name = LABELS.get(key, "主机 " + key[-4:])
    row = dict(id=key, name=name.strip(), online=False)
    sample = item.get("sample")
    if not isinstance(sample, dict):
        return row
    seen = sample.get("seen")
    if type(seen) is not int or not 0 < seen <= now:
        return row
    row["measuredAt"] = seen
    for source, output in (("cpu", "cpuPercent"), ("memory", "memoryPercent")):
        if _percent(sample.get(source)):
            row[output] = sample[source]
    # Match Fleet.live on Android. Keep a timestamp on old observations.
    row["online"] = now - seen <= 35 and ("cpuPercent" in row or "memoryPercent" in row)
    return row


def include_monitor(data, nodes, principal):
    """One projection of the same samples, after v2 authentication only."""
    if principal.legacy or not principal.allows("monitor"):
        raise ValueError("monitor")
    if principal.allows("details"):
        include_resources(data["nodes"], nodes)
    for row in data["nodes"]:
        sample = nodes[row["id"]].get("sample")
        sample = sample if isinstance(sample, dict) else {}
        declared = sample.get("status")
        at = row.get("measuredAt")
        if declared == "offline" or sample.get("online") is False:
            state = "offline"
        elif not at or declared == "missing" or not ("cpuPercent" in row or "memoryPercent" in row):
            state = "missing"
        elif declared == "stale" or data["generatedAt"] - at > 35:
            state = "stale"
        else:
            state = "valid"
        row.update(status=state, online=state == "valid")
        if at and principal.allows("flow"):
            counters = traffic_fields(sample.get("traffic"), at, data["generatedAt"])
            if counters:
                row["traffic"] = counters


def traffic_fields(raw, at, now):
    """Allow only measured byte counters. A partial day always has an anchor."""
    if not isinstance(raw, dict):
        return {}
    fields = {k: raw[k] for k in ("rxBytes", "txBytes")
              if type(raw.get(k)) is int and 0 <= raw[k] < 2**63}
    since = raw.get("since")
    day = (now + 28800) // 86400
    if (type(since) is int and 0 < since < at <= now
            and (since + 28800) // 86400 == day):
        for key, total in (("rxToday", "rxBytes"), ("txToday", "txBytes")):
            if type(raw.get(key)) is int and 0 <= raw[key] <= fields.get(total, -1):
                fields.update(since=since)
                fields[key] = raw[key]
    return fields


def include_resources(rows, nodes):
    """Additional opt-in metrics only. No raw dictionaries, account or relay data."""
    budget = 3600  # keep the combined desktop snapshot within its 256 KiB budget
    for row in rows:
        if "measuredAt" not in row:
            continue
        sample = nodes[row["id"]]["sample"]
        for key, maximum in (("memory_gb", 1e7), ("disk_gb", 1e10), ("disk", 100),
                             ("rx", 1e12), ("tx", 1e12), ("cores", 100000), ("uptime", 1e12)):
            value = sample.get(key)
            if type(value) in (int, float) and 0 <= value <= maximum:
                if key in ("cores", "uptime"):
                    if value == int(value):
                        row[key] = int(value)
                else:
                    row[key] = value
        history = sample.get("history")
        if isinstance(history, list) and budget:
            samples = {p[0]: p[1] for p in history[-72:]
                       if isinstance(p, list) and len(p) == 2 and type(p[0]) is int
                       and row["measuredAt"] - 900 <= p[0] <= row["measuredAt"]
                       and p[0] > 0 and _percent(p[1])}
            points = [[t, samples[t]] for t in sorted(samples)[-budget:]]
            if points:
                row["history"] = points
                budget -= len(points)


def _subscriptions(codex, now):
    if not isinstance(codex, dict) or codex.get("id") != "codex-local":
        return []
    seen = codex.get("measuredAt")
    if type(seen) is not int or not now - 7200 <= seen <= now + 60 or not isinstance(codex.get("windows"), list):
        return []
    windows = []
    for row in codex["windows"][:6]:
        if not isinstance(row, dict) or not _percent(row.get("remaining")):
            continue
        label = row.get("label")
        if not isinstance(label, str) or not re.fullmatch(r"[0-9]{1,6}(?:min|h|d|w)|主周期|次周期", label):
            continue
        window = dict(label=label, remaining=row["remaining"])
        reset = row.get("resetsAt")
        if reset is not None:
            if type(reset) is not int or not now < reset <= 253402300799:
                continue
            window["resetsAt"] = reset
        windows.append(window)
    return [dict(id="codex-local", name="Codex", measuredAt=seen, windows=windows)] if windows else []


def snapshot(nodes, codex=None, rss_unread=None):
    now = int(time.time())
    rows = [_node(key, item, now) for key, item in nodes.items()
            if isinstance(item, dict) and not item.get("pending") and isinstance(key, str)
            and (key in LABELS or re.fullmatch(r"n[0-9a-f]{16}", key))]
    data = dict(version=1, generatedAt=now, nodes=rows, subscriptions=_subscriptions(codex, now))
    if type(rss_unread) is int and 0 <= rss_unread <= 2147483647:
        data["rssUnread"] = rss_unread
    return data


def _fresh_count(cfg):
    """Read just the Google Reader total, never feeds, stories or per-feed sums."""
    base = urlsplit(cfg["base"])
    if (base.scheme != "https" or not base.hostname or base.username is not None
            or base.fragment or base.query or re.search(r"[\s\\]", cfg["base"])):
        return None
    prefix = base.path.rstrip("/") + "/api/greader.php"

    def read(path, limit, *, data=None, auth=None):
        # No redirect handler. A credential may only go to this configured authority.
        conn = HTTPSConnection(base.hostname, base.port, timeout=2)
        try:
            if data is not None:
                conn.request("POST", prefix + path, urlencode(data),
                             {"Content-Type": "application/x-www-form-urlencoded"})
            else:
                conn.request("GET", prefix + path, headers={"Authorization": "GoogleLogin auth=" + auth})
            with conn.getresponse() as response:
                if response.status != 200:
                    raise ValueError("FreshRSS unavailable")
                raw = response.read(limit + 1)
                if len(raw) > limit:
                    raise ValueError("oversized response")
                return raw.decode("utf-8")
        finally:
            conn.close()

    login = read("/accounts/ClientLogin", 8192, data={"Email": cfg["user"], "Passwd": cfg["password"]})
    auth = next((s[5:] for s in login.splitlines() if s.startswith("Auth=")), "")
    if not auth or not auth.isascii() or not auth.isprintable():
        return None
    doc = json.loads(read("/reader/api/0/unread-count?output=json", 2097152, auth=auth))
    totals = [entry.get("count") for entry in doc["unreadcounts"]
              if isinstance(entry, dict) and isinstance(entry.get("id"), str)
              and re.fullmatch(r"user/(?:-|[0-9]+)/state/com\.google/reading-list", entry["id"])]
    if len(totals) == 1 and re.fullmatch("[0-9]{1,10}", str(totals[0])):
        return int(totals[0])
    return None


class UnreadCount:
    """One bounded in-flight login/count per gateway, isolated by desktop and RSS credentials."""

    WAIT = 2.5

    def __init__(self, settings, fetch=_fresh_count):
        self.settings = settings
        self.fetch = fetch
        self.lock = threading.Lock()
        self.flight = None
        self.key = self.value = None
        self.expires = 0

    def _load(self, scope):
        try:
            cfg = self.settings()
            packed = json.dumps(cfg, ensure_ascii=True, sort_keys=True).encode("ascii")
            return cfg, sha256(scope.encode("ascii") + b"\0" + packed).digest()
        except Exception:
            # The configured adapter may be absent, invalid or switching accounts.
            return None, None

    def _run(self, key, cfg, done):
        count = None
        try:
            value = self.fetch(cfg)
            if type(value) is int and 0 <= value <= 2147483647:
                count = value
        except Exception:
            # The optional transport can fail with provider-specific exceptions.
            # No credentials, provider text or login errors go in the server log.
            count = None
        finally:
            with self.lock:
                if key == self.key:
                    self.value = count
                    self.expires = time.monotonic() + (60 if count is not None else 15)
                self.flight = None
                done.set()

    def get(self, scope=""):
        cfg, key = self._load(scope)
        with self.lock:
            if self.key != key:
                self.key, self.expires, self.value = key, 0, None
            if key is None or time.monotonic() < self.expires:
                return self.value
            if self.flight is None:
                ready = threading.Event()
                try:
                    threading.Thread(target=self._run, args=(key, cfg, ready), daemon=True).start()
                except RuntimeError:
                    return None
                self.flight = ready
            done = self.flight
        if not done.wait(self.WAIT) or self._load(scope)[1] != key:
            return None
        with self.lock:
            return self.value if self.key == key else None
