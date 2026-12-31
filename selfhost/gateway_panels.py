"""Two device-bound reads. No user-selected destinations, web proxy or admin session."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from http.client import HTTPConnection, HTTPSConnection, HTTPException
import ipaddress
import json
import math
import os
import re
import stat
import threading
import time

import desktop_grants
from music_shelf import Problem, check

FLEET = "/gateway/panels/fleet"
LOGAN = "/gateway/panels/logan"
MONITOR_PATH = "/apiv2/monitor/servers"
TAILNET = ipaddress.IPv4Network("100.64.0.0/10")
MAX_UPSTREAM = 2 * 1024 * 1024
MAX_INTEGER = (1 << 63) - 1
MAX_TIMESTAMP = 253402300799
MAX_AGE = 120
MAX_CLOCK_LEAD = 30

# A slow monitor must not take every gateway worker or accumulate requests.
# Threads are started only after an authorized read of a configured service.
_workers = ThreadPoolExecutor(max_workers=2, thread_name_prefix="panels")
_slots = threading.BoundedSemaphore(2)


def _unique(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError()
    return obj


def _invalid(_):
    raise ValueError()


def _json(raw):
    return json.loads(raw.decode("utf-8"), object_pairs_hook=_unique, parse_constant=_invalid)


def _origin(raw, path):
    config = _json(raw)
    check(type(config) is dict and config.keys() == {"version", "origin"}
          and type(config["version"]) is int and config["version"] == 1, 503)
    origin = config["origin"]
    check(isinstance(origin, str), 503)
    if path == LOGAN:
        match = re.fullmatch(r"http://([0-9.]{7,15}):8092", origin)
        check(match and ipaddress.IPv4Address(match[1]) in TAILNET, 503)
    else:
        # Host, scheme and port come only from the read-only mount. Reject
        # ambiguous parsings such as userinfo, paths, query strings and escapes.
        match = re.fullmatch(r"(https?)://([a-zA-Z0-9.-]{1,253})(?::([1-9][0-9]{0,4}))?", origin)
        check(match and (not match[3] or int(match[3]) <= 65535), 503)
        check(all(re.fullmatch(r"[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?", label)
                  for label in match[2].split(".")), 503)
        check(match[1] == "https" or (match[2] == "127.0.0.1" and match[3]), 503)
    return origin


def _settings(path):
    # Keep credentials out of application data, backups and environment dumps.
    # Pin a single directory descriptor for both files during a config change.
    check(hasattr(os, "O_NOFOLLOW") and hasattr(os, "geteuid"), 503)
    try:
        with ExitStack() as stack:
            parent = None
            for name in ("/", "run", "litz-panels"):
                parent = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY, dir_fd=parent)
                stack.callback(os.close, parent)
                info = os.fstat(parent)
                check(info.st_uid in (0, os.geteuid()) and not info.st_mode & 0o022, 503)

            def read(filename):
                fd = os.open(filename, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=parent)
                stack.callback(os.close, fd)
                before = os.fstat(fd)
                mode = stat.S_IMODE(before.st_mode)
                owned = before.st_uid == os.geteuid() and mode in (0o400, 0o600)
                mounted = before.st_uid == 0 and before.st_gid == os.getegid() and mode in (0o440, 0o640)
                check(stat.S_ISREG(before.st_mode) and before.st_nlink == 1 and (owned or mounted), 503)
                check(0 < before.st_size <= 4096, 503)
                raw = os.read(fd, 4097)
                after = os.fstat(fd)
                check(len(raw) == before.st_size == after.st_size and before.st_ctime_ns == after.st_ctime_ns, 503)
                return raw

            if path == LOGAN:
                return _origin(read("logan.json"), path), None
            origin = _origin(read("fleet.json"), path)
            key = read("monitor.key")
            check(re.fullmatch(rb"[A-Za-z0-9_-]{43}(?:\r?\n)?", key), 503)
            return origin, key.rstrip(b"\r\n")
    except FileNotFoundError:
        raise Problem(404, "not_configured") from None
    except (OSError, ValueError, RecursionError):
        raise Problem(503, "unavailable") from None


def _fetch(origin, key):
    # http.client makes a direct connection, does not read proxy variables and
    # does not follow redirects. HTTPSConnection validates the server certificate.
    scheme, host = origin.split("://", 1)
    transport = HTTPSConnection if scheme == "https" else HTTPConnection
    with closing(transport(host, timeout=4)) as connection:
        connection.request("GET", MONITOR_PATH, headers={
            "X-Monitor-Key": key, "Accept": "application/json", "Accept-Encoding": "identity",
        })
        with connection.getresponse() as response:
            check(response.status == 200 and response.headers.get_content_type() == "application/json", 502)
            check(response.getheader("Content-Encoding", "identity").lower() == "identity", 502)
            length = response.getheader("Content-Length")
            transfer = response.getheader("Transfer-Encoding", "").lower()
            check(transfer in ("", "chunked") and not (transfer and length is not None), 502)
            if length is not None:
                check(re.fullmatch("[0-9]{1,10}", length) and 0 < int(length) <= MAX_UPSTREAM, 502)
            raw = response.read(MAX_UPSTREAM + 1)
            check(0 < len(raw) <= MAX_UPSTREAM and (length is None or len(raw) == int(length)), 502)
            return raw


def _number(value, *, integer=True, limit=MAX_INTEGER):
    if value is None:
        return None
    check(type(value) is int or (not integer and type(value) is float and math.isfinite(value)), 502)
    check(0 <= value <= limit, 502)
    return value


def _usage(item):
    if item is None:
        return None, None
    check(isinstance(item, dict), 502)
    used, total = _number(item.get("used")), _number(item.get("total"))
    check(used is None or total is None or used <= total, 502)
    return (used, total) if total else (None, None)


def _text(value, limit):
    check(isinstance(value, str) and value.isprintable() and len(value.encode("utf-16-le")) <= 2 * limit, 502)
    return value.strip()


def _server(row, at, now):
    ident = _number(row.get("id"))
    name = _text(row.get("name"), 80)
    online = row.get("online")
    check(ident and name and type(online) is bool, 502)
    last_seen = _number(row.get("last_seen"), limit=MAX_TIMESTAMP) or None
    check(last_seen is None or last_seen <= min(at, now) + MAX_CLOCK_LEAD, 502)
    check(not online or (last_seen and at - last_seen <= MAX_AGE), 502)
    report = row.get("report")
    check(report is None or isinstance(report, dict), 502)
    report = report or {}
    system = report.get("os")
    if system is not None:
        system = _text(system, 100) or None
    # An offline agent may have a full stale report or the Go zero value.
    # Preserve its identity and last contact without displaying stale gauges.
    current = report if online and now - last_seen <= MAX_AGE else {}
    memory = _usage(current.get("memory"))
    disk = _usage(current.get("disk"))
    rate = current.get("net_rate")
    check(rate is None or isinstance(rate, dict), 502)
    rate = rate or {}
    return {
        "id": ident, "name": name, "online": online,
        "lastSeen": last_seen, "os": system,
        "uptime": _number(current.get("uptime")),
        "cpu": _number(current.get("cpu_percent"), integer=False, limit=100),
        "memoryUsed": memory[0], "memoryTotal": memory[1],
        "diskUsed": disk[0], "diskTotal": disk[1],
        "sent": _number(rate.get("sent"), integer=False),
        "received": _number(rate.get("recv"), integer=False),
    }


def _fleet(raw, now):
    data = _json(raw)
    check(isinstance(data, dict) and data.get("success") is True, 502)
    obj = data.get("obj")
    check(isinstance(obj, dict), 502)
    at = _number(obj.get("server_time"), limit=MAX_TIMESTAMP)
    rows = obj.get("servers")
    check(at and now - MAX_AGE <= at <= now + MAX_CLOCK_LEAD, 502)
    check(isinstance(rows, list) and len(rows) <= 129, 502)
    servers = []
    seen = set()
    for row in rows:
        check(isinstance(row, dict) and type(row.get("local")) is bool, 502)
        if row["local"]:
            continue
        server = _server(row, at, now)
        check(server["id"] not in seen and len(servers) < 128, 502)
        seen.add(server["id"])
        servers.append(server)
    return {"version": 1, "at": at, "servers": servers}


def read(path):
    origin, key = _settings(path)
    if path == LOGAN:
        return {"version": 1, "origin": origin}
    check(_slots.acquire(blocking=False), 503, "busy")
    try:
        pending = _workers.submit(_fetch, origin, key)
    except RuntimeError:
        _slots.release()
        raise Problem(503, "unavailable") from None
    # A request timeout leaves the slot occupied until the socket actually
    # completes, bounding even stalled DNS or a trickling peer.
    pending.add_done_callback(lambda _: _slots.release())
    try:
        raw = pending.result(timeout=6)
        return _fleet(raw, int(time.time()))
    except (HTTPException, OSError, ValueError, RecursionError, ArithmeticError):
        raise Problem(502, "unavailable") from None


def authorized(env, handler, root, phone, secure):
    path = handler.path
    check(path in (FLEET, LOGAN), 404)
    check(secure, 401)
    check(handler.command == "GET", 405)
    check(not env.get("QUERY_STRING") and not env.get("HTTP_TRANSFER_ENCODING")
          and env.get("CONTENT_LENGTH", "") in ("", "0"), 400)
    auth = env.get("HTTP_AUTHORIZATION")
    if auth is not None:
        check(not any(k.startswith("HTTP_X_PULSE_") for k in env), 400)
        principal = desktop_grants.authenticate(root, auth)
        check(principal is not None, 401)
        grants = ("monitor", "ops") if path == FLEET else ("nas",)
        check(not principal.legacy and all(principal.allows(grant) for grant in grants), 403)
    else:
        check(phone.verify(handler), 401)
    data = read(path)
    if auth is not None:
        check(desktop_grants.authenticate(root, auth) == principal, 401)
    else:
        check(phone.still_bound(handler), 401)
    return data
