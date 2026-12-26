"""Read one bounded, credential-free delivery snapshot from a fixed local file.

The snapshot is supplied by a deployment-owned trusted process. Clients cannot
name a file or URL. Only the whitelisted delivery fields leave this module.
"""

import json
import os
import re
import stat
import threading
import time
from contextlib import ExitStack

import desktop_grants
from music_shelf import Problem, check


DELIVERY_LIMIT = 64 * 1024
MAX_TIME = 253402300799
MAX_COUNT = 2**63 - 1
ROUTE_CODE = re.compile(r"[a-z][a-z0-9_-]{0,31}")
SERVICES = ("music", "covers", "files", "books")
SWITCH_REASONS = ("", "initial", "policy", "failover", "unavailable", "recovered")


def _unique(pairs):
    obj = dict(pairs)
    check(len(obj) == len(pairs), 502)
    return obj


def _constant(_value):
    raise ValueError("non-finite JSON number")


def _select(obj, fields):
    check(isinstance(obj, dict), 502)
    try:
        return {key: obj[key] for key in fields.split()}
    except KeyError:
        raise Problem(502) from None


def _integer(value, low=0, upper=MAX_COUNT):
    check(type(value) is int and low <= value <= upper, 502)
    return value


def _code(value, allow_empty=True):
    check(
        isinstance(value, str)
        and ((allow_empty and value == "") or ROUTE_CODE.fullmatch(value) is not None),
        502,
    )
    return value


STATES = ("active", "testing", "draining", "revoked", "expired")
LOCATION = "/run/litz-delivery/snapshot.json"


def _route(item, version, fallback=False):
    fields = "id reads bytes deliveredBytes busy activeStreams"
    if not fallback:
        fields += " online rttMs kbps"
        if version == 2:
            fields += " state expiresAt"
    row = _select(item, fields)
    check((_code(row["id"], False) == "fallback") == fallback, 502)
    check(type(row["busy"]) is bool, 502)
    if not fallback:
        check(type(row["online"]) is bool, 502)
        if version == 2:
            check(row["state"] in STATES, 502)
            _integer(row["expiresAt"], upper=MAX_TIME)
    for key in ("reads", "bytes", "deliveredBytes", "activeStreams", "rttMs", "kbps"):
        if key in row:
            _integer(row[key])
    return row


def _service(item, version):
    fields = "service observedAt startedAtMs selected switchFrom switchTo switchReason switchedAt routes"
    if version == 2:
        fields += " revision expiresAt lastDelivered lastDeliveredAt"
    row = _select(item, fields)
    name = row["service"]
    check(name in SERVICES and (version == 2 or name != "covers"), 502)
    observed = _integer(row["observedAt"], low=1, upper=MAX_TIME)
    _integer(row["startedAtMs"], low=1, upper=observed * 1000 + 999)
    if version == 2:
        check(bool(_integer(row["revision"])) == bool(_integer(row["expiresAt"], upper=MAX_TIME)), 502)
        delivered = _code(row["lastDelivered"])
        check(bool(delivered) == bool(_integer(row["lastDeliveredAt"], upper=observed)), 502)
        check(name == "music" or delivered != "fallback", 502)
    selected = _code(row["selected"])
    previous, target = _code(row["switchFrom"]), _code(row["switchTo"])
    check(name == "music" or "fallback" not in (previous, target), 502)
    reason = row["switchReason"]
    check(reason in SWITCH_REASONS, 502)
    if _integer(row["switchedAt"], upper=observed):
        check(reason and target and target != previous and (previous or reason == "initial"), 502)
        check(version == 2 or target == selected, 502)
    else:
        check(not (previous or target or reason), 502)
    routes = row["routes"]
    check(isinstance(routes, list) and len(routes) <= 12, 502)
    row["routes"] = [_route(route, version) for route in routes]
    ids = {route["id"] for route in row["routes"]}
    check(len(ids) == len(routes) and (not selected or selected in ids), 502)
    if "fallback" in item:
        check(name == "music", 502)
        row["fallback"] = _route(item["fallback"], version, True)
    return row


def parse(raw):
    try:
        check(isinstance(raw, bytes) and 0 < len(raw) <= DELIVERY_LIMIT, 502)
        data = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique, parse_constant=_constant)
        root = _select(data, "version services")
        version = _integer(root["version"], 1, 2)
        rows = root["services"]
        check(isinstance(rows, list) and 1 <= len(rows) <= 4, 502)
        root["services"] = [_service(item, version) for item in rows]
        check(len({row["service"] for row in root["services"]}) == len(rows), 502)
        return root
    except (UnicodeError, ValueError, TypeError, KeyError, RecursionError, ArithmeticError):
        raise Problem(502) from None


def _read():
    # Never resolve a symlink, including intermediate directories. Open the leaf
    # nonblocking so a substituted pipe cannot tie up a request worker.
    check(hasattr(os, "O_NOFOLLOW") and hasattr(os, "geteuid"), 503)
    try:
        with ExitStack() as stack:
            def opened(path, flags, parent=None):
                fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | flags, dir_fd=parent)
                stack.callback(os.close, fd)
                return fd

            parent = opened("/", os.O_DIRECTORY)
            for part in LOCATION.split("/")[1:-1]:
                parent = opened(part, os.O_DIRECTORY, parent)
                info = os.fstat(parent)
                check(info.st_uid in (0, os.geteuid()) and not info.st_mode & 0o022, 503)
            fd = opened(LOCATION.rsplit("/", 1)[1], os.O_NONBLOCK, parent)
            info = os.fstat(fd)
            check(stat.S_ISREG(info.st_mode) and stat.S_IMODE(info.st_mode) in (0o400, 0o600)
                  and info.st_uid == os.geteuid() and info.st_nlink == 1, 503)
            check(0 < info.st_size <= DELIVERY_LIMIT, 502)
            raw = os.read(fd, DELIVERY_LIMIT + 1)
            after = os.fstat(fd)
            check(len(raw) == info.st_size == after.st_size and info.st_ctime_ns == after.st_ctime_ns, 502)
            return raw
    except OSError:
        raise Problem(503) from None


class Delivery:
    """One gateway process, multiple request threads. No snapshot or identity cache."""

    def __init__(self):
        self.lock = threading.Lock()
        self.latest = {}

    def authorized(self, env, handler, root, phone, secure):
        check(handler.command == "GET", 405)
        check(env.get("CONTENT_LENGTH", "") in ("", "0"), 400)
        auth = env.get("HTTP_AUTHORIZATION", "")
        if auth:
            check(not any(k.startswith("HTTP_X_PULSE_") for k in env), 400)
            principal = desktop_grants.authenticate(root, auth)
            check(secure and principal is not None, 401)
            check(not principal.legacy and principal.allows("nas"), 403)
        else:
            check(phone.verify(handler), 401)
        body = self.read()
        if auth:
            check(desktop_grants.authenticate(root, auth) == principal, 401)
        else:
            check(phone.still_bound(handler), 401)
        return body

    def read(self):
        path = os.environ.get("LITZ_GATEWAY_DELIVERY_FILE", "")
        if not path:
            return None
        check(path == LOCATION, 503)
        with self.lock:
            snapshot = parse(_read())
            now = int(time.time())
            # A late row must not prevent us from learning a revocation for
            # another business in this same snapshot.
            failure = None
            for row in snapshot["services"]:
                try:
                    self._advance(row, now)
                except Problem as error:
                    failure = error
            if failure is not None:
                raise failure
            return json.dumps(snapshot, separators=(",", ":")).encode("ascii")

    def _advance(self, row, now):
        # The producer owns persistent revisions. A newer grant is required
        # to reuse a removed, drained, revoked or expired id.
        name, revision, at = row["service"], row.get("revision", 0), row["observedAt"]
        if not revision:
            if "revision" in row:
                row["selected"] = ""
            return  # v1 and unconfigured v2 are history only
        prev, observed, allowed, expiry = self.latest.get(name, (0, 0, {}, 0))
        check(revision >= prev and at >= observed, 409)
        check(at <= now + 90, 502)
        if revision == prev:
            check(row["expiresAt"] == expiry, 409)
        active = {}
        for route in row["routes"]:
            key, end = route["id"], route["expiresAt"]
            if route["state"] != "active":
                continue
            if revision == prev:
                check(allowed.get(key) == end, 409)
            active[key] = end
        self.latest[name] = revision, at, active, row["expiresAt"]
        if not (0 <= now - at <= 90 and now < row["expiresAt"] and any(
                r["id"] == row["selected"] and r["id"] in active and r["online"]
                and (not r["expiresAt"] or now < r["expiresAt"])
                and not r["busy"] and not r["activeStreams"] for r in row["routes"])):
            row["selected"] = ""
