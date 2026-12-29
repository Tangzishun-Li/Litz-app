"""Optional outbound adapter. Run as a separate scheduled process, never in a backup job."""
import argparse
from contextlib import closing
from datetime import datetime, timedelta
import hashlib
import hmac
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import ssl
import time
from urllib.parse import urlsplit

from ops_snapshot import CHECKED, DAY, LIMIT, TZ, decode, document, policy_rows, snapshot, timestamp

ROUTE = "/ops/v1/report"
LOCAL_ERRORS = (OSError, ValueError, TypeError, KeyError, AttributeError, OverflowError, RecursionError)


def files(directory, now):
    day = datetime.fromtimestamp(now, TZ).date()
    for offset in range(30, -1, -1):
        path = directory / ((day - timedelta(days=offset)).isoformat() + ".jsonl")
        if path.is_file() and not path.is_symlink() and path.absolute() == path.resolve():
            yield path


def samples(directory, now):
    """Read complete lines only. A half-written tail is retried on the next pass."""
    for path in files(directory, now):
        with path.open("rb") as f:
            while True:
                line = f.readline(LIMIT + 1)
                if not line:
                    break
                if not line.endswith(b"\n"):
                    while line and not line.endswith(b"\n"):
                        line = f.readline(LIMIT + 1)
                    continue
                try:
                    data = decode(line)
                    stamp = timestamp(data["checked"], CHECKED)
                    if now - 30 * DAY <= stamp <= now + 120:
                        yield stamp, data
                except LOCAL_ERRORS:
                    continue


def extras(root, rules, extension, entry, *, problems=None):
    """Load whitelisted evidence for the newest report, never for backfilled samples."""
    state = root / "state"
    policies = policy_rows(document(rules))
    ledger = state / "catalog"
    if not ledger.is_dir() or ledger.absolute() != ledger.resolve() or not policies:
        raise ValueError("metadata unavailable")
    problems = problems if problems is not None else set()

    def optional(path):
        try:
            if path is None or not path.exists():
                return {}
            value = document(path)
            if isinstance(value, dict):
                return value
        except LOCAL_ERRORS:
            pass
        # A damaged optional file must not discard valid, independent ledger evidence.
        problems.add("other")
        return {}

    extra = optional(extension)
    if extra.get("checked") != entry["checked"]:
        extra = {}
    maintenance = optional(root / "运维巡检" / "维护状态.json")
    drills = {}
    for name, key in (("last-drill.json", "drillAt"), ("last-pg-drill.json", "pgDrillAt")):
        note = optional(state / name)
        # A successful archive read alone says nothing about a restore exercise.
        count = note.get("sqlite" if key == "drillAt" else "tables_read")
        if type(count) is not int or count <= 0:
            continue
        try:
            if key == "drillAt" and not isinstance(note.get("summary", {}).get("site-records"), list):
                continue
            drills[key] = timestamp(note["time"])
        except LOCAL_ERRORS:
            problems.add("other")
    return dict(policies=policies,
                ledger=[document(p) for p in ledger.glob("*.json") if p.is_file()],
                maintenance=maintenance, extra=extra, drills=drills)


def encode(data):
    raw = json.dumps(data, allow_nan=False, sort_keys=True, separators=(",", ":")).encode()
    if len(raw) > LIMIT:
        raise ValueError("oversized")
    return raw


def signed_headers(key, payload, now, nonce):
    if len(key) != 32 or not re.fullmatch("[a-f0-9]{32}", nonce):
        raise ValueError("report key or nonce")
    string = "\n".join(("litz-ops-1", "POST", ROUTE, str(now), nonce, hashlib.sha256(payload).hexdigest()))
    return {"Content-Type": "application/json", "X-Ops-Time": str(now), "X-Ops-Nonce": nonce,
            "X-Ops-Signature": hmac.digest(key, string.encode(), "sha256").hex()}


def endpoint(value):
    # Only a deployment-controlled EDGE base. Neither a sample nor a response can choose its target.
    if not isinstance(value, str) or not re.fullmatch(r"https://[a-zA-Z0-9.-]+(?::[0-9]{1,5})?(?:/[a-zA-Z0-9_-]+)*/?", value):
        raise ValueError("invalid edge")
    parsed = urlsplit(value)
    if not parsed.hostname or parsed.port == 0 or ".." in parsed.hostname:
        raise ValueError("invalid edge")
    return parsed


class Sender:
    def __init__(self, edge, key_file):
        self.edge = endpoint(edge)
        if (key_file.absolute() != key_file.resolve() or not key_file.is_file() or
                (os.name != "nt" and key_file.stat().st_mode & 0o077)):
            raise ValueError("unsafe key file")
        with key_file.open("rb") as fp:
            value = fp.read(68)
        if not re.fullmatch(b"[a-f0-9]{64}(?:\r?\n)?", value):
            raise ValueError("invalid key")
        self.key = bytes.fromhex(value.decode().strip())

    def __call__(self, body):
        # No proxies, cookies, redirects, URL parameters, response bodies or inbound listener.
        connection = http.client.HTTPSConnection(self.edge.hostname, self.edge.port, timeout=9,
                                                 context=ssl.create_default_context())
        try:
            headers = signed_headers(self.key, body, int(time.time()), secrets.token_hex(16))
            connection.request("POST", self.edge.path.rstrip("/") + ROUTE, body, headers)
            with connection.getresponse() as response:
                return response.status
        finally:
            connection.close()


def conflicting_health(first, other):
    """Preserve explicit alarms from either observation without selecting disputed metrics."""
    first["issues"] = sorted(set(first["issues"]).union(other["issues"]))
    if first.get("backupAt") != other.get("backupAt"):
        first.pop("backupAt", None)
    for index, (left, right) in enumerate(zip(first["hosts"], other["hosts"])):
        if left == right:
            continue
        # Both values have already been projected into the same fixed host order.
        issues = set(left["issues"]).union(right["issues"])
        reachable = left["reachable"] and right["reachable"]
        if any(s["state"] in ("down", "unexpected") for h in (left, right) for s in h.get("services", ())):
            issues.add("service")
        first["hosts"][index] = dict(id=left["id"], reachable=reachable, issues=sorted(issues))


def collect(conn, root, policy, extension, now):
    """Persist before networking. Acknowledgement tombstones suppress subsequent reads."""
    conn.execute("""CREATE TABLE IF NOT EXISTS reports(
        checked INTEGER PRIMARY KEY, payload BLOB, retry INTEGER NOT NULL DEFAULT 0,
        attempts INTEGER NOT NULL DEFAULT 0, problem INTEGER NOT NULL DEFAULT 0)""")
    conn.execute("DELETE FROM reports WHERE checked < ?", (now - 30 * DAY,))
    known = {r[0] for r in conn.execute("SELECT checked FROM reports")}
    last = max(known, default=0)
    directory = root / "运维巡检" / "记录"
    if not directory.is_dir() or directory.absolute() != directory.resolve():
        raise ValueError("record source unavailable")
    rows = {}
    conflicts = set()
    newest = None
    for stamp, record in samples(directory, now):
        if stamp in known:
            continue
        try:
            report = snapshot(record)
        except LOCAL_ERRORS:
            continue
        if stamp in rows:
            if rows[stamp] != report:
                conflicts.add(stamp)
                conflicting_health(rows[stamp], report)
            continue
        rows[stamp] = report
        if stamp > last:
            last, newest = stamp, record

    for stamp, report in sorted(rows.items()):
        # Never enrich a historical row, an ambiguous batch, or a queued retry. A
        # malformed tail with a parseable time cannot displace the newest valid sample.
        problems = {"other"} if stamp in conflicts else set()
        if stamp == last and not problems:
            try:
                details = extras(root, policy, extension, newest, problems=problems)
                report = snapshot(newest, **details)
            except LOCAL_ERRORS:
                problems.add("other")
        if problems:
            report["issues"] = sorted(set(report["issues"]) | problems)
        try:
            body = encode(report)
        except LOCAL_ERRORS:
            continue
        conn.execute("INSERT OR IGNORE INTO reports(checked,payload,problem) VALUES(?,?,?)",
                     (stamp, body, int(bool(problems))))


def send_pending(conn, send, now, budget=32):
    rows = conn.execute("""SELECT checked,payload,attempts FROM reports
        WHERE payload IS NOT NULL AND retry<=? ORDER BY checked LIMIT ?""", (now, budget)).fetchall()
    # Never let a month of history starve the current sample. During normal outages
    # preserve observation order to retain short-lived incidents and recoveries.
    newest = conn.execute("""SELECT checked,payload,attempts,retry FROM reports
        WHERE payload IS NOT NULL ORDER BY checked DESC LIMIT 1""").fetchone()
    if not newest:
        return
    cold = not conn.execute("SELECT 1 FROM reports WHERE payload IS NULL LIMIT 1").fetchone()
    if cold or not any(x[0] == newest[0] for x in rows):
        if newest[3] <= now:
            rows = [newest[:3]] + [x for x in rows if x[0] != newest[0]][:budget - 1]
        elif cold:
            return
    for stamp, body, attempts in rows:
        try:
            code = send(body)
        except (OSError, http.client.HTTPException):
            code = 0
        with conn:
            if code == 204:
                conn.execute("UPDATE reports SET payload=NULL WHERE checked=?", (stamp,))
            else:
                delay = min(1800, 60 * 2 ** min(attempts, 5))
                conn.execute("UPDATE reports SET attempts=attempts+1,retry=? WHERE checked=?",
                             (now + delay, stamp))
        if code in (0, 401, 403, 404, 408, 429) or code >= 500 or 300 <= code <= 399:
            break


def run(root, policy, extension, directory, now, send, partition):
    # Separate namespace on any change of recipient. Only sanitized data is kept.
    directory.mkdir(exist_ok=True, parents=True, mode=0o700)
    path = directory / (hashlib.sha256(partition.encode()).hexdigest() + ".sqlite3")
    if path.absolute() != path.resolve() or path.is_symlink():
        raise ValueError("unsafe spool")
    incomplete = False
    with closing(sqlite3.connect(path, timeout=5)) as conn:
        try:
            with conn:
                collect(conn, root, policy, extension, now)
        except LOCAL_ERRORS:
            incomplete = True
        if not conn.execute("SELECT 1 FROM sqlite_master WHERE name='reports'").fetchone():
            raise ValueError("no queue")
        send_pending(conn, send, now)
        count, pending, degraded = conn.execute(
            "SELECT count(*),count(payload),coalesce(sum(problem),0) FROM reports").fetchone()
    return dict(count=count, pending=pending, partial=degraded, unavailable=incomplete)


def main():
    parser = argparse.ArgumentParser(description="Read a backup metadata directory. Dry-run by default.")
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--policy", type=Path, required=True)
    parser.add_argument("--extension", type=Path)
    parser.add_argument("--spool", type=Path)
    parser.add_argument("--send", action="store_true")
    args = parser.parse_args()
    now = int(time.time())
    root = args.source.absolute()
    if args.send:
        if args.spool is None or not args.spool.is_absolute() or args.spool.resolve().is_relative_to(root.resolve()):
            raise ValueError("independent spool required")
        edge = os.environ["LITZ_OPS_EDGE"].rstrip("/")
        sender = Sender(edge, Path(os.environ["LITZ_OPS_REPORT_FILE"]))
        # A credential rotation also isolates the old household queue.
        scope = hmac.digest(sender.key, ("ops-queue\n" + edge).encode(), "sha256").hex()
        status = run(root, args.policy, args.extension, args.spool, now, sender, scope)
    else:
        with closing(sqlite3.connect(":memory:")) as conn:
            collect(conn, root, args.policy, args.extension, now)
            count, partial = conn.execute("SELECT count(*),coalesce(sum(problem),0) FROM reports").fetchone()
            status = dict(dryRun=True, count=count, partial=partial)
    print(json.dumps(status))
    return int(bool(not status["count"] or status.get("pending") or status.get("unavailable") or status["partial"]))


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception:
        print('{"error":"reporter_unavailable"}')
        raise SystemExit(2) from None
