"""Read one bounded, credential-free status document after phone verification."""

import contextlib
from http.client import HTTPConnection, HTTPException
import json
import math
import os
import re
import socket
import stat
import threading
import time

from music_shelf import Problem, check


LIMIT = 256 * 1024
TIMEOUT = 2
MAX_TIME = 253402300799


def _token(path):
    check(os.path.isabs(path) and hasattr(os, "O_NOFOLLOW"), 503)
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as source:
        info = os.fstat(source.fileno())
        check(stat.S_ISREG(info.st_mode) and stat.S_IMODE(info.st_mode) in (0o400, 0o600) and
              info.st_uid == os.geteuid() and 64 <= info.st_size <= 66, 503)
        raw = source.read(67)
    check(re.fullmatch(rb"[0-9a-f]{64}(?:\r?\n)?", raw), 503)
    return raw[:64].decode("ascii")


def _fetch(port, token):
    # HTTPConnection goes straight to loopback. It uses neither redirects nor
    # environment proxies. Bound the entire exchange, even a slow trickle.
    deadline = time.monotonic() + TIMEOUT
    with contextlib.closing(HTTPConnection("127.0.0.1", port, timeout=TIMEOUT)) as client:
        client.connect()
        sock = client.sock

        def expire():
            with contextlib.suppress(OSError):
                sock.shutdown(socket.SHUT_RDWR)

        alarm = threading.Timer(max(0, deadline - time.monotonic()), expire)
        alarm.start()
        try:
            client.request("GET", "/internal/v1/status", headers={
                "Authorization": "Bearer " + token, "Accept": "application/json",
            })
            with client.getresponse() as response:
                check(response.status == 200 and response.headers.get_content_type() == "application/json"
                      and response.getheader("Content-Encoding", "identity") == "identity", 502)
                size = response.length
                check(size is None or 0 < size <= LIMIT, 502)
                raw = response.read(LIMIT + 1)
                check(time.monotonic() <= deadline and 0 < len(raw) <= LIMIT
                      and (size is None or len(raw) == size), 502)
                return raw
        finally:
            alarm.cancel()


def _unique(pairs):
    obj = dict(pairs)
    check(len(obj) == len(pairs), 502)
    return obj


def _select(obj, fields):
    check(isinstance(obj, dict), 502)
    return {key: obj[key] for key in fields.split()}


def _number(value, upper=None):
    check(type(value) in (int, float) and math.isfinite(value) and value >= 0
          and (upper is None or value <= upper), 502)


def _integer(value, upper=2**64 - 1):
    check(type(value) is int and 0 <= value <= upper, 502)


def _label(value, limit=48):
    check(isinstance(value, str) and value.strip() and value.isprintable() and len(value) <= limit, 502)


def _container(item):
    row = _select(item, "name state")
    check(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}", row["name"]), 502)
    check(row["state"] in ("created", "restarting", "running", "removing", "paused",
                           "exited", "dead", "unknown"), 502)
    if "health" in item:
        check(item["health"] in ("healthy", "starting", "unhealthy"), 502)
        row["health"] = item["health"]
    for key in ("startedAt", "restarts", "memory", "memoryLimit", "rx", "tx"):
        if key in item:
            _integer(item[key], MAX_TIME if key == "startedAt" else 2**64 - 1)
            row[key] = item[key]
    if "cpu" in item:
        _number(item["cpu"])
        row["cpu"] = item["cpu"]
    return row


def _status(raw):
    data = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique)
    out = _select(data, "now name mode selected routes snapshot stale")
    _integer(out["now"], MAX_TIME)
    _label(out["name"])
    check(out["now"] and type(out["stale"]) is bool and
          out["mode"] in ("auto", "latency", "speed", "stable", "manual"), 502)
    check(isinstance(out["routes"], list) and 1 <= len(out["routes"]) <= 12, 502)
    routes = []
    seen = set()
    for item in out["routes"]:
        row = _select(item, "id name online rttMs lossPercent lastSeen local")
        check(re.fullmatch(r"[a-z][a-z0-9_-]{0,31}", row["id"]) and row["id"] not in seen, 502)
        seen.add(row["id"])
        _label(row["name"])
        check(type(row["online"]) is bool and type(row["local"]) is bool, 502)
        _integer(row["rttMs"], 2**63 - 1)
        _number(row["lossPercent"], 100)
        _integer(row["lastSeen"], MAX_TIME)
        routes.append(row)
    out["routes"] = routes
    check(out["selected"] == "" or out["selected"] in seen, 502)
    if out["snapshot"] is not None:
        snap = _select(out["snapshot"], "capturedAt total partial containers")
        _integer(snap["capturedAt"], MAX_TIME)
        _integer(snap["total"], 2**31 - 1)
        check(snap["capturedAt"] and type(snap["partial"]) is bool, 502)
        rows = snap["containers"]
        check(isinstance(rows, list) and len(rows) <= min(256, snap["total"]), 502)
        snap["containers"] = [_container(row) for row in rows]
        check(len({row["name"] for row in snap["containers"]}) == len(rows), 502)
        snap["partial"] |= len(rows) < snap["total"]
        out["snapshot"] = snap
    # Forward only the allowlisted fields. Do not relay upstream headers,
    # error text, secrets, extra Docker metadata or control endpoints.
    body = json.dumps(out, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode()
    check(len(body) <= LIMIT, 502)
    return body


def read():
    url = os.environ.get("LITZ_GATEWAY_URL", "")
    path = os.environ.get("LITZ_GATEWAY_TOKEN_FILE", "")
    if not url and not path:
        raise Problem(404)
    match = re.fullmatch(r"http://127\.0\.0\.1:([1-9][0-9]{0,4})", url)
    check(match and int(match[1]) <= 65535, 503)
    try:
        token = _token(path)
    except (OSError, ValueError):
        raise Problem(503) from None
    try:
        return _status(_fetch(int(match[1]), token))
    except (OSError, HTTPException, TypeError, KeyError, ValueError, ArithmeticError, RecursionError):
        raise Problem(502) from None
