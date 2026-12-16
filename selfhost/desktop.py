"""Narrow read-only snapshots for Litz on macOS. No phone or service keys leave the gateway."""
from hashlib import sha256
from http.client import HTTPSConnection
from pathlib import Path
from urllib.parse import urlencode, urlsplit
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
LABELS = {"seoul": "服务器", "linux": "Linux", "windows": "Windows", "pc": "主电脑"}


def issue(root):
    """Issue one desktop credential. Only the new digest is made visible on disk."""
    token = secrets.token_urlsafe(32)
    out = tempfile.NamedTemporaryFile(dir=root, delete=False)
    temp = Path(out.name)
    try:
        with out:
            out.write(sha256(token.encode("ascii")).hexdigest().encode("ascii"))
            out.flush()
            os.fsync(out.fileno())
        os.replace(temp, root / SECRET)
    finally:
        temp.unlink(missing_ok=True)
    return token


def revoke(root):
    (root / SECRET).unlink(missing_ok=True)


def authorized(root, authorization):
    if not isinstance(authorization, str) or not re.fullmatch(r"Bearer [A-Za-z0-9_-]{43}", authorization):
        return False
    try:
        # Reopen on every check. Never accept a symlink, shared file or a cached credential.
        flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
        with os.fdopen(os.open(root / SECRET, flags), "rb") as source:
            info = os.fstat(source.fileno())
            if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
                return False
            if os.name == "posix" and (info.st_uid != os.geteuid() or info.st_mode & 0o077):
                return False
            expected = source.read(65)
    except OSError:
        return False
    return hmac.compare_digest(expected, sha256(authorization[7:].encode("ascii")).hexdigest().encode("ascii"))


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
