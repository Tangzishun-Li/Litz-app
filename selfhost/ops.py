"""Independent server operations/backup centre. Disabled unless explicitly enabled.

The module owns a separate SQLite file (`ops.sqlite3`), separate writer credential,
strict report validation, 30-day hourly history, event replay and an independent
periodic stale/retention checker. It never reads phone/personal configuration and
never exposes write credentials to phone routes.
"""
import hashlib
import hmac
import json
import math
import os
import re
import sqlite3
import threading
import time
from contextlib import contextmanager
from email.message import Message
from pathlib import Path

from music_shelf import Problem

VERSION = 1
REPORT_PATH = "/ops/v1/report"
MAX_REPORT = 128 * 1024
MAX_RESPONSE = 512 * 1024
RETENTION = 30 * 24 * 3600
STALE_AFTER = 5400
BACKUP_TIMEOUT = 30 * 3600
BACKUP_TIMEOUT_MODES = ("daily", "rights")
REPORT_SECRET_ENV = "LITZ_OPS_REPORT_FILE"
ENABLED_ENV = "LITZ_OPS_ENABLED"
CHECK_SECONDS_ENV = "LITZ_OPS_CHECK_SECONDS"

HOSTS = ("ca", "gz", "seoul", "tw", "west", "nas")
NON_NAS = ("ca", "gz", "seoul", "tw", "west")
SERVICES = (
    "web", "studio", "api", "monitor", "identity", "relay", "music", "books",
    "reader", "feeds", "database", "sync", "notify", "auth", "meter", "backup",
    "containers", "journal", "scheduler", "legacy", "other",
)
SERVICE_STATES = ("up", "down", "unknown", "unexpected")
GROUPS = (
    "site", "release", "app", "conf", "packages", "identity", "rustdb", "capy",
    "library", "rss", "apps", "feeds", "account", "usage",
)
MODES = ("daily", "rights", "book", "change", "release", "manual")
FAULT_CODES = (
    "offline", "service", "disk", "memory", "load", "log", "backup_failed",
    "backup_late", "nas", "duplicate", "clock", "defender", "container",
    "maintenance", "other",
)
EVENT_CODES = FAULT_CODES + ("stale",)
PHASES = ("open", "recovered")
MI = 1024 * 1024
MAX_INT = (1 << 63) - 1
TIME_MAX = 253402300799

_HOST_OPTIONAL = (
    "total", "free", "mem", "avail", "load", "logs", "journal", "cap",
    "checks", "containers", "pending", "rotated", "verified", "emptyBooks",
    "maintainedAt", "freedBytes", "retained", "defender", "services",
)
_NAS_KEYS = ("id", "reachable", "issues", "total", "free", "verified", "emptyBooks")
_BACKUP_REQUIRED = ("host", "group", "mode", "versions", "pending", "failed", "empty")
_BACKUP_OPTIONAL = (
    "collectedAt", "uploadedAt", "presentAt", "verifiedAt", "drillAt",
    "days", "months", "keep",
)

_SCHEMA = """
CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS reports(checked INTEGER PRIMARY KEY, digest TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS nonces(nonce TEXT PRIMARY KEY, expires INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS events(
    seq INTEGER PRIMARY KEY, host TEXT NOT NULL, code TEXT NOT NULL,
    phase TEXT NOT NULL, since INTEGER NOT NULL, at INTEGER NOT NULL,
    service TEXT NOT NULL DEFAULT '', grp TEXT NOT NULL DEFAULT '');
CREATE TABLE IF NOT EXISTS active(
    host TEXT NOT NULL, code TEXT NOT NULL,
    service TEXT NOT NULL DEFAULT '', grp TEXT NOT NULL DEFAULT '',
    seq INTEGER NOT NULL, since INTEGER NOT NULL, origin TEXT NOT NULL,
    PRIMARY KEY(host, code, service, grp));
CREATE TABLE IF NOT EXISTS history(
    host TEXT NOT NULL, hour INTEGER NOT NULL, checked INTEGER NOT NULL,
    state TEXT NOT NULL, issue INTEGER NOT NULL DEFAULT 0,
    load REAL, memory_pct REAL, disk_pct REAL,
    PRIMARY KEY(host, hour));
"""


def _invalid():
    raise Problem(400, "invalid")


def _is_int(value, minimum=0, maximum=MAX_INT):
    return type(value) is int and minimum <= value <= maximum


def _is_time(value):
    return _is_int(value, 1, TIME_MAX)


def _is_number(value):
    return type(value) in (int, float) and math.isfinite(value)


def _is_enum(value, allowed):
    return type(value) is str and value in allowed


def _check_keys(obj, required, optional=()):
    if type(obj) is not dict:
        _invalid()
    allowed = set(required) | set(optional)
    if not set(obj.keys()) <= allowed or not set(required) <= set(obj.keys()):
        _invalid()


def _strict_pairs(pairs):
    out = {}
    for key, value in pairs:
        if key in out:
            raise ValueError("duplicate key")
        out[key] = value
    return out


def _strict_constant(value):
    raise ValueError("constant")


def parse_body(body):
    if not isinstance(body, (bytes, bytearray)) or len(body) > MAX_REPORT:
        _invalid()
    try:
        text = bytes(body).decode("utf-8")
        value = json.loads(
            text,
            object_pairs_hook=_strict_pairs,
            parse_constant=_strict_constant,
        )
        return validate_report(value)
    except Problem:
        raise
    except (UnicodeDecodeError, ValueError, TypeError, KeyError, IndexError,
            AttributeError, OverflowError, RecursionError):
        _invalid()


def _issues(value):
    if type(value) is not list or len(value) > 64:
        _invalid()
    seen = set()
    for code in value:
        if not _is_enum(code, FAULT_CODES) or code in seen:
            _invalid()
        seen.add(code)


def _validate_host(value):
    if type(value) is not dict:
        _invalid()
    host_id = value.get("id")
    if not _is_enum(host_id, HOSTS):
        _invalid()
    if host_id == "nas":
        _check_keys(value, ("id", "reachable", "issues"), _NAS_KEYS[3:])
    else:
        _check_keys(value, ("id", "reachable", "issues"), _HOST_OPTIONAL)
    if type(value["reachable"]) is not bool:
        _invalid()
    _issues(value["issues"])
    for key in ("total", "free"):
        if key in value and not _is_int(value[key]):
            _invalid()
    for key in ("mem", "avail"):
        if key in value and (not _is_number(value[key]) or value[key] < 0):
            _invalid()
    if "total" in value and "free" in value and value["free"] > value["total"]:
        _invalid()
    if "mem" in value and "avail" in value and value["avail"] > value["mem"]:
        _invalid()
    if "load" in value:
        load = value["load"]
        if not _is_number(load) or load < 0:
            _invalid()
        if host_id == "ca" and load > 100:
            _invalid()
    for key in ("logs", "journal", "cap"):
        if key in value and (not _is_number(value[key]) or value[key] < 0):
            _invalid()
    for key in (
        "checks", "containers", "pending", "rotated", "verified", "emptyBooks",
        "freedBytes", "retained",
    ):
        if key in value and not _is_int(value[key]):
            _invalid()
    if "maintainedAt" in value and not _is_time(value["maintainedAt"]):
        _invalid()
    if "defender" in value:
        if host_id != "ca":
            _invalid()
        defender = value["defender"]
        _check_keys(defender, ("running",), ("realtime", "working", "cpu"))
        if type(defender["running"]) is not bool:
            _invalid()
        if "realtime" in defender and type(defender["realtime"]) is not bool:
            _invalid()
        if "working" in defender and (
            not _is_number(defender["working"]) or defender["working"] < 0
        ):
            _invalid()
        if "cpu" in defender:
            cpu = defender["cpu"]
            if not _is_number(cpu) or not 0 <= cpu <= 100:
                _invalid()
    if "services" in value:
        services = value["services"]
        if type(services) is not list or len(services) > 32:
            _invalid()
        seen = set()
        for service in services:
            _check_keys(service, ("id", "state"))
            if not _is_enum(service["id"], SERVICES) or service["id"] in seen:
                _invalid()
            if not _is_enum(service["state"], SERVICE_STATES):
                _invalid()
            seen.add(service["id"])


def _validate_backup(value):
    _check_keys(value, _BACKUP_REQUIRED, _BACKUP_OPTIONAL)
    if not _is_enum(value["host"], NON_NAS) or not _is_enum(value["group"], GROUPS):
        _invalid()
    if not _is_enum(value["mode"], MODES):
        _invalid()
    if not _is_int(value["versions"]) or not _is_int(value["pending"]):
        _invalid()
    if type(value["failed"]) is not bool or type(value["empty"]) is not bool:
        _invalid()
    for key in ("collectedAt", "uploadedAt", "presentAt", "verifiedAt", "drillAt"):
        if key in value and not _is_time(value[key]):
            _invalid()
    for key in ("days", "months", "keep"):
        if key in value and not _is_int(value[key]):
            _invalid()


def validate_report(value):
    _check_keys(
        value,
        ("v", "checked", "scheduled", "hosts", "backups", "issues"),
        ("backupAt", "drillAt", "pgDrillAt"),
    )
    if type(value["v"]) is not int or value["v"] != 1:
        _invalid()
    if not _is_time(value["checked"]):
        _invalid()
    if type(value["scheduled"]) is not bool:
        _invalid()
    _issues(value["issues"])
    if type(value["hosts"]) is not list or len(value["hosts"]) != len(HOSTS):
        _invalid()
    seen = set()
    for host in value["hosts"]:
        _validate_host(host)
        if host["id"] in seen:
            _invalid()
        seen.add(host["id"])
    if seen != set(HOSTS):
        _invalid()
    if type(value["backups"]) is not list or len(value["backups"]) > 96:
        _invalid()
    for backup in value["backups"]:
        _validate_backup(backup)
    for key in ("backupAt", "drillAt", "pgDrillAt"):
        if key in value and not _is_time(value[key]):
            _invalid()
    return value


def digest(report):
    raw = json.dumps(
        report, sort_keys=True, ensure_ascii=False, allow_nan=False,
        separators=(",", ":"),
    ).encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


def encode(value):
    try:
        raw = json.dumps(
            value, ensure_ascii=False, allow_nan=False, separators=(",", ":"),
        ).encode("utf-8")
    except (TypeError, ValueError, RecursionError):
        raise Problem(503, "ops_unavailable")
    if len(raw) > MAX_RESPONSE:
        raise Problem(503, "ops_unavailable")
    return raw


def content_type_ok(value):
    if not isinstance(value, str) or not value:
        return False
    message = Message()
    message["Content-Type"] = value
    return message.get_content_type() == "application/json"


def _header(headers, name):
    if headers is None:
        return ""
    getter = getattr(headers, "get", None)
    if getter is not None:
        value = getter(name)
        if value is not None:
            return value if isinstance(value, str) else ""
    if isinstance(headers, dict):
        for key, value in headers.items():
            if isinstance(key, str) and key.lower() == name.lower():
                return value if isinstance(value, str) else ""
    return ""


def _mem_low(host):
    return host["mem"] > 0 and host["avail"] < max(host["mem"] * 0.10, 100)


def _load_high(host_id, load):
    threshold = 90 if host_id == "ca" else 1.5
    return load >= threshold


def _disk_low(host):
    return host["total"] > 0 and host["free"] < max(host["total"] * 0.15, 512 * MI)


def _nas_low(host):
    return host["total"] > 0 and host["free"] < host["total"] * 0.10


def _log_growth(previous, current):
    return current - previous >= 32 and current >= 2 * previous


def _backup_timeout_eligible(backup):
    if backup["mode"] in BACKUP_TIMEOUT_MODES:
        return True
    if backup["mode"] == "book":
        return backup["empty"] is False and backup["versions"] > 0
    return False


def _backup_timeout_state(backup, checked):
    """Return late/ok/unknown/ineligible for one backup record.

    A successful uploadedAt always wins. For legacy snapshots without uploadedAt,
    an expired collectedAt is enough to prove the backup is overdue, but a fresh
    collectedAt is only missing upload evidence and can never prove success.
    """
    if not _backup_timeout_eligible(backup):
        return "ineligible"
    if "uploadedAt" in backup:
        if backup["uploadedAt"] > checked:
            return "unknown"
        return "late" if checked - backup["uploadedAt"] > BACKUP_TIMEOUT else "ok"
    if "collectedAt" in backup:
        if backup["collectedAt"] > checked:
            return "unknown"
        return "late" if checked - backup["collectedAt"] > BACKUP_TIMEOUT else "unknown"
    return "unknown"


class Ops:
    """One isolated ops store. Constructing it does not create files or start threads."""

    def __init__(self, root, clock=None):
        self.root = Path(root)
        self.db = self.root / "ops.sqlite3"
        self.clock = clock
        self._lock = threading.Lock()
        self._checker = None
        self._stop = threading.Event()

    @staticmethod
    def enabled():
        return os.environ.get(ENABLED_ENV) == "1"

    def now(self):
        return int(self.clock() if self.clock is not None else time.time())

    def close(self):
        self._stop.set()
        with self._lock:
            checker = self._checker
            self._checker = None
        if checker is not None and checker.is_alive():
            checker.join(timeout=1)

    def _interval(self):
        raw = os.environ.get(CHECK_SECONDS_ENV, "")
        try:
            value = float(raw)
        except (TypeError, ValueError):
            return 5.0
        if not math.isfinite(value) or not 0.05 <= value <= 3600:
            return 5.0
        return value

    def start(self):
        if not self.enabled():
            return
        with self._lock:
            if self._checker is not None and self._checker.is_alive():
                return
            self._stop.clear()
            thread = threading.Thread(
                target=self._checker_loop, name="litz-ops-checker", daemon=True,
            )
            self._checker = thread
            thread.start()

    def _checker_loop(self):
        while not self._stop.is_set():
            if not self.enabled():
                return
            try:
                self.maintenance()
            except Exception:
                pass
            if self._stop.wait(self._interval()):
                return

    def _secret(self):
        path = os.environ.get(REPORT_SECRET_ENV, "")
        if not path:
            return None
        try:
            with open(path, "rb") as stream:
                raw = stream.read(66)
        except OSError:
            return None
        if raw.endswith(b"\r\n"):
            raw = raw[:-2]
        elif raw.endswith(b"\n"):
            raw = raw[:-1]
        if len(raw) != 64 or not re.fullmatch(rb"[0-9a-f]{64}", raw):
            return None
        try:
            return bytes.fromhex(raw.decode("ascii"))
        except ValueError:
            return None

    def _connect(self):
        conn = sqlite3.connect(str(self.db), timeout=3)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA busy_timeout=3000")
        return conn

    def _ensure_schema(self):
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        conn = self._connect()
        try:
            conn.executescript(_SCHEMA)
            row = conn.execute("SELECT v FROM meta WHERE k='schema'").fetchone()
            if row is not None and row["v"] != str(VERSION):
                raise Problem(503, "ops_unsupported")
            if row is None:
                conn.execute("INSERT OR REPLACE INTO meta(k,v) VALUES('schema',?)", (str(VERSION),))
            conn.execute("INSERT OR IGNORE INTO meta(k,v) VALUES('next_seq','1')")
            conn.commit()
        finally:
            conn.close()

    @contextmanager
    def _write(self):
        self._ensure_schema()
        conn = self._connect()
        try:
            conn.execute("BEGIN IMMEDIATE")
            yield conn
            conn.commit()
        except BaseException:
            conn.rollback()
            raise
        finally:
            conn.close()

    @staticmethod
    def _meta(conn, key, default=None):
        row = conn.execute("SELECT v FROM meta WHERE k=?", (key,)).fetchone()
        return default if row is None else row["v"]

    @staticmethod
    def _set_meta(conn, key, value):
        conn.execute("INSERT OR REPLACE INTO meta(k,v) VALUES(?,?)", (key, str(value)))

    @staticmethod
    def _next_seq(conn):
        seq = int(Ops._meta(conn, "next_seq", "1"))
        Ops._set_meta(conn, "next_seq", seq + 1)
        return seq

    def _open_event(self, conn, key, since, at, origin):
        host, code, service, group = key
        seq = self._next_seq(conn)
        conn.execute(
            "INSERT INTO events(seq,host,code,phase,since,at,service,grp) VALUES(?,?,?,?,?,?,?,?)",
            (seq, host, code, "open", since, at, service, group),
        )
        conn.execute(
            "INSERT INTO active(host,code,service,grp,seq,since,origin) VALUES(?,?,?,?,?,?,?)",
            (host, code, service, group, seq, since, origin),
        )
        return seq

    def _recover_event(self, conn, key, active_row, at):
        host, code, service, group = key
        seq = self._next_seq(conn)
        conn.execute(
            "INSERT INTO events(seq,host,code,phase,since,at,service,grp) VALUES(?,?,?,?,?,?,?,?)",
            (seq, host, code, "recovered", active_row["since"], at, service, group),
        )
        conn.execute(
            "DELETE FROM active WHERE host=? AND code=? AND service=? AND grp=?",
            (host, code, service, group),
        )
        return seq

    def _active(self, conn):
        rows = conn.execute(
            "SELECT host,code,service,grp,seq,since,origin FROM active"
        ).fetchall()
        return {(r["host"], r["code"], r["service"], r["grp"]): r for r in rows}

    def _refresh_stale(self, conn, now):
        latest_raw = self._meta(conn, "latest_checked")
        if latest_raw is None:
            return
        latest = int(latest_raw)
        if now - latest <= STALE_AFTER:
            return
        active = conn.execute(
            "SELECT seq,since FROM active WHERE host='fleet' AND code='stale' "
            "AND service='' AND grp=''"
        ).fetchone()
        if active is None:
            self._open_event(
                conn, ("fleet", "stale", "", ""), latest + STALE_AFTER, now, "stale",
            )

    def _prune(self, conn, now):
        cutoff = now - RETENTION
        conn.execute("DELETE FROM reports WHERE checked < ?", (cutoff,))
        conn.execute("DELETE FROM nonces WHERE expires < ?", (now,))
        conn.execute("DELETE FROM history WHERE checked < ?", (cutoff,))
        for host in HOSTS:
            row = conn.execute(
                "SELECT hour FROM history WHERE host=? ORDER BY hour DESC LIMIT 1 OFFSET 720",
                (host,),
            ).fetchone()
            if row is not None:
                conn.execute(
                    "DELETE FROM history WHERE host=? AND hour <= ?", (host, row["hour"]),
                )
        conn.execute(
            "DELETE FROM events WHERE at < ? AND seq NOT IN (SELECT seq FROM active)",
            (cutoff,),
        )

    def report(self, headers, body, content_type, now=None):
        try:
            return self._report(headers, body, content_type, now)
        except Problem:
            raise
        except (sqlite3.Error, OSError, ValueError, TypeError, KeyError, IndexError,
                AttributeError, ArithmeticError, RecursionError):
            raise Problem(503, "ops_unavailable") from None

    def _report(self, headers, body, content_type, now=None):
        now = self.now() if now is None else int(now)
        if not isinstance(body, (bytes, bytearray)) or len(body) > MAX_REPORT:
            raise Problem(413 if isinstance(body, (bytes, bytearray)) else 400,
                          "too_large" if isinstance(body, (bytes, bytearray)) else "invalid")
        secret = self._secret()
        if secret is None:
            raise Problem(503, "ops_unavailable")
        issued_text = _header(headers, "X-Ops-Time")
        nonce = _header(headers, "X-Ops-Nonce")
        signature = _header(headers, "X-Ops-Signature")
        if (not re.fullmatch(r"[0-9]{1,12}", issued_text)
                or not re.fullmatch(r"[a-f0-9]{32}", nonce)
                or not re.fullmatch(r"[a-f0-9]{64}", signature)):
            raise Problem(401, "unauthorized")
        issued = int(issued_text)
        if abs(now - issued) > 120:
            raise Problem(401, "unauthorized")
        message = "\n".join((
            "litz-ops-1", "POST", REPORT_PATH, issued_text, nonce,
            hashlib.sha256(bytes(body)).hexdigest(),
        )).encode("ascii")
        expected = hmac.new(secret, message, hashlib.sha256).hexdigest()
        if not hmac.compare_digest(expected, signature):
            raise Problem(401, "unauthorized")
        if not content_type_ok(content_type):
            raise Problem(400, "invalid")
        report = parse_body(body)
        checked = report["checked"]
        report_digest = digest(report)
        latest_body = json.dumps(
            report, ensure_ascii=False, allow_nan=False, separators=(",", ":"),
        )
        with self._write() as conn:
            conn.execute("DELETE FROM nonces WHERE expires < ?", (now,))
            if conn.execute("SELECT 1 FROM nonces WHERE nonce=?", (nonce,)).fetchone():
                raise Problem(401, "unauthorized")
            conn.execute(
                "INSERT INTO nonces(nonce,expires) VALUES(?,?)", (nonce, now + 120),
            )
            latest_checked_raw = self._meta(conn, "latest_checked")
            latest_checked = int(latest_checked_raw) if latest_checked_raw is not None else None
            existing = conn.execute(
                "SELECT digest FROM reports WHERE checked=?", (checked,),
            ).fetchone()
            if existing is not None:
                if existing["digest"] != report_digest:
                    raise Problem(409, "conflict")
                return
            if latest_checked is not None and checked == latest_checked:
                if self._meta(conn, "latest_digest") != report_digest:
                    raise Problem(409, "conflict")
                return
            late = latest_checked is not None and checked < latest_checked
            if late:
                if checked >= now - RETENTION:
                    conn.execute(
                        "INSERT OR REPLACE INTO reports(checked,digest) VALUES(?,?)",
                        (checked, report_digest),
                    )
                    self._store_history(conn, report, now)
                self._prune(conn, now)
                return
            # Fresh valid sample: stale can recover only when this sample is
            # itself within the stale window. A newer-but-still-stale sample
            # keeps the active stale event open instead of fabricating recovery.
            if latest_checked is not None:
                stale = conn.execute(
                    "SELECT host,code,service,grp,seq,since,origin FROM active "
                    "WHERE host='fleet' AND code='stale' AND service='' AND grp=''"
                ).fetchone()
                if stale is None and now - latest_checked > STALE_AFTER:
                    self._open_event(
                        conn, ("fleet", "stale", "", ""),
                        latest_checked + STALE_AFTER, now, "stale",
                    )
                    stale = conn.execute(
                        "SELECT host,code,service,grp,seq,since,origin FROM active "
                        "WHERE host='fleet' AND code='stale' AND service='' AND grp=''"
                    ).fetchone()
                if stale is not None and now - checked <= STALE_AFTER:
                    self._recover_event(conn, ("fleet", "stale", "", ""), stale, now)
            previous = None
            if latest_checked is not None:
                raw = self._meta(conn, "latest_body")
                if raw is not None:
                    previous = json.loads(raw)
            # Only a sample that is still inside the stale window may mutate
            # active host/backup events. A newer-but-still-stale snapshot may
            # advance latest metadata and history, but it cannot close or open
            # current faults (otherwise a late report fabricates recovery).
            if now - checked <= STALE_AFTER:
                self._apply_report(conn, report, previous, latest_checked, now)
            self._set_meta(conn, "latest_body", latest_body)
            self._set_meta(conn, "latest_checked", checked)
            self._set_meta(conn, "latest_digest", report_digest)
            conn.execute(
                "INSERT OR REPLACE INTO reports(checked,digest) VALUES(?,?)",
                (checked, report_digest),
            )
            self._store_history(conn, report, now, use_active=True)
            self._prune(conn, now)
        return None

    def _apply_report(self, conn, report, previous, previous_checked, now):
        checked = report["checked"]
        pair_ok = (
            previous is not None and previous_checked is not None
            and 900 <= checked - previous_checked <= STALE_AFTER
        )
        hosts = {host["id"]: host for host in report["hosts"]}
        prev_hosts = {host["id"]: host for host in previous["hosts"]} if previous else {}
        conditions = {}

        def add(key, origin, new=True, since=None, at=None):
            if key not in conditions:
                conditions[key] = {
                    "origin": origin,
                    "new": new,
                    "since": checked if since is None else since,
                    "at": checked if at is None else at,
                }

        for code in report["issues"]:
            add(("fleet", code, "", ""), "explicit")
        for host_id, host in hosts.items():
            for code in host["issues"]:
                add((host_id, code, "", ""), "explicit")
            if not host["reachable"] and "offline" not in host["issues"]:
                add((host_id, "offline", "", ""), "offline")
            if host["reachable"]:
                for service in host.get("services", []):
                    if service["state"] in ("down", "unexpected"):
                        add((host_id, "service", service["id"], ""), "service")
        # Derived conditions need pair qualification for a newly opened event.
        # Rebuild the derived portion explicitly so active anomalies keep their state.
        derived_current = {}
        for host_id, host in hosts.items():
            prev_host = prev_hosts.get(host_id) if pair_ok else None
            for code in ("memory", "load", "disk", "log", "nas"):
                item = self._host_derived_state(host_id, code, host, prev_host, pair_ok)
                if item is not None:
                    derived_current[(host_id, code, "", "")] = item
        for key, item in derived_current.items():
            if key in conditions:
                continue
            conditions[key] = {
                "origin": "derived",
                "new": item["new"],
                "since": previous_checked if item["new"] else checked,
                "at": checked,
            }
        for backup in report["backups"]:
            group = backup["group"]
            if backup["failed"] is True:
                add((backup["host"], "backup_failed", "", group), "backup")
        # Fleet backup-program timeliness (sustained).
        backup_at = report.get("backupAt")
        if backup_at is not None and checked - backup_at > 90 * 60:
            previous_at = previous.get("backupAt") if previous else None
            pair_late = (
                pair_ok and previous_at is not None and previous_checked - previous_at > 90 * 60
            )
            add(
                ("fleet", "backup_late", "", ""), "derived",
                new=pair_late, since=previous_checked if pair_late else checked,
            )
        # Recurring backups (daily, rights, and non-empty book with versions)
        # older than 30 hours (sustained, evidence-based).
        if pair_ok:
            prev_backups = {}
            for b in previous["backups"]:
                prev_backups.setdefault((b["host"], b["group"]), []).append(b)
        else:
            prev_backups = {}
        for backup in report["backups"]:
            if not hosts[backup["host"]]["reachable"]:
                continue
            if _backup_timeout_state(backup, checked) != "late":
                continue
            previous_records = prev_backups.get((backup["host"], backup["group"]), [])
            pair_late = False
            if pair_ok and previous_records:
                prev_host = prev_hosts.get(backup["host"])
                pair_late = (
                    prev_host is not None and prev_host["reachable"]
                    and any(
                        _backup_timeout_state(prev_backup, previous_checked) == "late"
                        for prev_backup in previous_records
                    )
                )
            key = (backup["host"], "backup_late", "", backup["group"])
            if key in conditions:
                if pair_late:
                    conditions[key]["new"] = True
                    conditions[key]["since"] = previous_checked
            else:
                conditions[key] = {
                    "origin": "derived",
                    "new": pair_late,
                    "since": previous_checked if pair_late else checked,
                    "at": checked,
                }

        active = self._active(conn)
        for key, item in conditions.items():
            if key in active:
                continue
            if not item["new"]:
                continue
            self._open_event(conn, key, item["since"], item["at"], item["origin"])
        for key, row in list(active.items()):
            if key in conditions:
                continue
            if key == ("fleet", "stale", "", ""):
                continue
            if not self._recovery_allowed(
                key, row, report, hosts, prev_hosts, pair_ok, checked,
            ):
                continue
            self._recover_event(conn, key, row, checked)

    def _host_derived_state(self, host_id, code, host, prev_host, pair_ok):
        if host_id == "nas" and code != "nas":
            return None
        if host_id != "nas" and code == "nas":
            return None
        if not host["reachable"]:
            return None
        if code == "memory":
            if "mem" not in host or "avail" not in host:
                return None
            if not _mem_low(host):
                return None
            pair = (
                pair_ok and prev_host is not None and prev_host["reachable"]
                and "mem" in prev_host and "avail" in prev_host and _mem_low(prev_host)
            )
            return {"new": pair}
        if code == "load":
            if "load" not in host:
                return None
            if not _load_high(host_id, host["load"]):
                return None
            pair = (
                pair_ok and prev_host is not None and prev_host["reachable"]
                and "load" in prev_host and _load_high(host_id, prev_host["load"])
            )
            return {"new": pair}
        if code == "disk":
            if "total" not in host or "free" not in host:
                return None
            if not _disk_low(host):
                return None
            pair = (
                pair_ok and prev_host is not None and prev_host["reachable"]
                and "total" in prev_host and "free" in prev_host and _disk_low(prev_host)
            )
            return {"new": pair}
        if code == "nas":
            if "total" not in host or "free" not in host:
                return None
            if not _nas_low(host):
                return None
            pair = (
                pair_ok and prev_host is not None and prev_host["reachable"]
                and "total" in prev_host and "free" in prev_host and _nas_low(prev_host)
            )
            return {"new": pair}
        if code == "log":
            if "logs" not in host or not pair_ok or prev_host is None:
                return None
            if not prev_host["reachable"] or "logs" not in prev_host:
                return None
            if not _log_growth(prev_host["logs"], host["logs"]):
                return None
            return {"new": True}
        return None

    def _recovery_allowed(self, key, row, report, hosts, prev_hosts, pair_ok, checked):
        host_id, code, service, group = key
        if host_id == "fleet":
            if code == "stale":
                return True
            if code in report["issues"]:
                return False
            if code == "backup_late" and not group:
                backup_at = report.get("backupAt")
                if backup_at is not None and 0 <= checked - backup_at <= 90 * 60:
                    return True
                return row["origin"] == "explicit"
            return True
        host = hosts.get(host_id)
        if host is None or not host["reachable"]:
            return False
        if service:
            entry = next(
                (s for s in host.get("services", []) if s["id"] == service), None,
            )
            return entry is not None and entry["state"] == "up"
        if group and code == "backup_failed":
            records = [
                b for b in report["backups"]
                if b["host"] == host_id and b["group"] == group
            ]
            if not records:
                return False
            return all(not b["failed"] for b in records)
        if group and code == "backup_late":
            records = [
                b for b in report["backups"]
                if b["host"] == host_id and b["group"] == group
            ]
            if not records:
                return False
            states = [_backup_timeout_state(backup, checked) for backup in records]
            if any(state in ("late", "unknown") for state in states):
                return False
            return True
        if code == "offline":
            return True
        if code in ("memory", "load", "disk", "log", "nas"):
            if code in host["issues"]:
                return False
            if row["origin"] == "explicit":
                return True
            if code == "memory":
                if "mem" not in host or "avail" not in host or host["mem"] <= 0:
                    return False
                return not _mem_low(host)
            if code == "load":
                if "load" not in host:
                    return False
                return not _load_high(host_id, host["load"])
            if code == "disk":
                if "total" not in host or "free" not in host or host["total"] <= 0:
                    return False
                return not _disk_low(host)
            if code == "nas":
                if "total" not in host or "free" not in host or host["total"] <= 0:
                    return False
                return not _nas_low(host)
            if code == "log":
                if not pair_ok:
                    return False
                previous = prev_hosts.get(host_id)
                if previous is None or not previous["reachable"]:
                    return False
                if "logs" not in host or "logs" not in previous:
                    return False
                return not _log_growth(previous["logs"], host["logs"])
        return True

    def _store_history(self, conn, report, now, use_active=False):
        checked = report["checked"]
        if checked < now - RETENTION:
            return
        hour = checked // 3600
        active_hosts = set()
        if use_active:
            active_hosts = {
                row["host"] for row in conn.execute(
                    "SELECT DISTINCT host FROM active WHERE host <> 'fleet'"
                )
            }
        for host in report["hosts"]:
            host_id = host["id"]
            reachable = host["reachable"]
            issue = (not reachable) or bool(host["issues"]) or host_id in active_hosts
            load = memory = disk = None
            if reachable:
                if "load" in host:
                    load = float(host["load"])
                if "mem" in host and "avail" in host and host["mem"] > 0:
                    memory = max(0.0, min(100.0, round(
                        (host["mem"] - host["avail"]) * 100.0 / host["mem"], 2,
                    )))
                if "total" in host and "free" in host and host["total"] > 0:
                    disk = max(0.0, min(100.0, round(
                        (host["total"] - host["free"]) * 100.0 / host["total"], 2,
                    )))
            row = conn.execute(
                "SELECT checked,issue FROM history WHERE host=? AND hour=?",
                (host_id, hour),
            ).fetchone()
            if row is None:
                conn.execute(
                    "INSERT INTO history(host,hour,checked,state,issue,load,memory_pct,disk_pct) "
                    "VALUES(?,?,?,?,?,?,?,?)",
                    (host_id, hour, checked, "issue" if issue else "ok",
                     1 if issue else 0, load, memory, disk),
                )
            elif checked > row["checked"]:
                merged_issue = bool(row["issue"]) or issue
                conn.execute(
                    "UPDATE history SET checked=?,state=?,issue=?,load=?,memory_pct=?,disk_pct=? "
                    "WHERE host=? AND hour=?",
                    (checked, "issue" if merged_issue else "ok",
                     1 if merged_issue else 0, load, memory, disk, host_id, hour),
                )
            elif checked == row["checked"]:
                pass
            elif issue and not row["issue"]:
                conn.execute(
                    "UPDATE history SET state='issue',issue=1 WHERE host=? AND hour=?",
                    (host_id, hour),
                )

    @staticmethod
    def _event(row):
        event = {
            "seq": row["seq"], "host": row["host"], "code": row["code"],
            "phase": row["phase"], "since": row["since"], "at": row["at"],
        }
        if row["service"]:
            event["service"] = row["service"]
        if row["grp"]:
            event["group"] = row["grp"]
        return event

    def _read_tx(self, now, fn):
        with self._write() as conn:
            self._refresh_stale(conn, now)
            self._prune(conn, now)
            return fn(conn)

    def summary(self, now=None):
        try:
            now = self.now() if now is None else int(now)

            def build(conn):
                latest_raw = self._meta(conn, "latest_body")
                latest = json.loads(latest_raw) if latest_raw is not None else None
                stale = conn.execute(
                    "SELECT 1 FROM active WHERE host='fleet' AND code='stale' "
                    "AND service='' AND grp=''"
                ).fetchone()
                other = conn.execute(
                    "SELECT 1 FROM active WHERE NOT (host='fleet' AND code='stale' "
                    "AND service='' AND grp='')"
                ).fetchone()
                if latest is None:
                    state = "unconfigured"
                elif stale is not None:
                    state = "stale"
                elif other is not None:
                    state = "issue"
                elif latest.get("scheduled") is False:
                    state = "waiting"
                else:
                    state = "ok"
                open_rows = conn.execute(
                    "SELECT e.* FROM events e JOIN active a ON e.seq=a.seq ORDER BY e.seq"
                ).fetchall()
                recovered = conn.execute(
                    "SELECT * FROM events WHERE phase='recovered' ORDER BY seq DESC LIMIT 30"
                ).fetchall()
                events = [self._event(r) for r in open_rows]
                events.extend(self._event(r) for r in reversed(recovered))
                events.sort(key=lambda item: item["seq"])
                data = {"v": VERSION, "now": now, "state": state}
                if latest is not None:
                    data["latest"] = latest
                data["events"] = events
                data["cursor"] = int(self._meta(conn, "next_seq", "1")) - 1
                return data

            return self._read_tx(now, build)
        except Problem:
            raise
        except (sqlite3.Error, OSError, ValueError, TypeError, KeyError, IndexError,
                AttributeError, ArithmeticError, RecursionError):
            raise Problem(503, "ops_unavailable") from None

    def history(self, host_id, now=None):
        try:
            now = self.now() if now is None else int(now)
            if host_id not in HOSTS:
                raise Problem(404, "not_found")
            cutoff = now - RETENTION

            def build(conn):
                rows = conn.execute(
                    "SELECT checked,state,load,memory_pct,disk_pct FROM history "
                    "WHERE host=? AND checked >= ? ORDER BY hour DESC LIMIT 720",
                    (host_id, cutoff),
                ).fetchall()
                points = []
                for row in reversed(rows):
                    point = {"checked": row["checked"], "state": row["state"]}
                    if row["load"] is not None:
                        point["load"] = row["load"]
                    if row["memory_pct"] is not None:
                        point["memoryPct"] = row["memory_pct"]
                    if row["disk_pct"] is not None:
                        point["diskPct"] = row["disk_pct"]
                    points.append(point)
                return {"v": VERSION, "now": now, "id": host_id, "points": points}

            return self._read_tx(now, build)
        except Problem:
            raise
        except (sqlite3.Error, OSError, ValueError, TypeError, KeyError, IndexError,
                AttributeError, ArithmeticError, RecursionError):
            raise Problem(503, "ops_unavailable") from None

    def events(self, after, now=None):
        try:
            now = self.now() if now is None else int(now)
            if not _is_int(after, 0, MAX_INT):
                raise Problem(400, "invalid")

            def build(conn):
                rows = conn.execute(
                    "SELECT * FROM events WHERE seq > ? ORDER BY seq ASC LIMIT 101",
                    (after,),
                ).fetchall()
                more = len(rows) > 100
                return {
                    "v": VERSION, "now": now,
                    "events": [self._event(row) for row in rows[:100]],
                    "more": more,
                }

            return self._read_tx(now, build)
        except Problem:
            raise
        except (sqlite3.Error, OSError, ValueError, TypeError, KeyError, IndexError,
                AttributeError, ArithmeticError, RecursionError):
            raise Problem(503, "ops_unavailable") from None

    def maintenance(self, now=None):
        now = self.now() if now is None else int(now)
        try:
            with self._write() as conn:
                self._refresh_stale(conn, now)
                self._prune(conn, now)
        except (Problem, sqlite3.Error, OSError, ValueError, TypeError, KeyError,
                IndexError, AttributeError, ArithmeticError, RecursionError):
            return False
        return True
