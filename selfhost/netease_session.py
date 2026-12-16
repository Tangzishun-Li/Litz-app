"""Private, single-provider bridge to the pinned go-music-dl web service.

The edge authenticates the signed POST before dispatch. The administrator opts
in with a local file. No upstream redirect, proxy, URL or raw response reaches
the phone. The music service remains the only store of platform sessions.
"""
import hashlib
import hmac
import json
import os
import re
import secrets
import stat
import time
from http.client import HTTPConnection, HTTPException
from http.cookies import SimpleCookie, CookieError
from urllib.parse import urlencode, urlsplit

from music_shelf import Problem, check


_FIELDS = frozenset(("MUSIC_U", "__csrf", "MUSIC_A", "MUSIC_R_T", "MUSIC_TU",
                     "NMTID", "__remember_me", "os", "osver", "appver"))
_ERRORS = (OSError, HTTPException, ValueError, CookieError, RecursionError, OverflowError)
_ADMIN = "LITZ_NETEASE_ADMIN_FILE"


def unique_fields(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError()
    return result


def session_value(value):
    """Only accept the canonical, filtered phone representation."""
    check(isinstance(value, str) and 0 < len(value) <= 3500, 400, "netease_format")
    seen = set()
    for pair in value.split("; "):
        name, _, field = pair.partition("=")
        check(name in _FIELDS and name not in seen and field and
              all(33 <= ord(c) <= 126 and c not in '",;\\' for c in field),
              400, "netease_format")
        seen.add(name)
    check("MUSIC_U" in seen, 400, "netease_format")
    return value


def credentials(path):
    try:
        check(os.path.isabs(path), 503, "netease_admin")
        check(hasattr(os, "O_NOFOLLOW"), 503, "netease_admin")
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "rb") as stream:
            info = os.fstat(fd)
            check(stat.S_ISREG(info.st_mode) and not info.st_mode & 0o077 and
                  info.st_size <= 2048, 503, "netease_admin")
            data = json.loads(stream.read(2049), object_pairs_hook=unique_fields)
        check(isinstance(data, dict) and set(data) == {"username", "password"} and
              all(isinstance(v, str) and v.strip() and v.isprintable() for v in data.values()),
              503, "netease_admin")
        return data
    except _ERRORS:
        raise Problem(503, "netease_admin") from None


class MusicBackend:
    """No generic proxy. Only the local deployment and its fixed /music paths."""

    def __init__(self, origin):
        check(re.fullmatch(r"http://(?:music-dl:8080|(?:127\.0\.0\.1|\[::1\]|localhost):[0-9]{1,5})/music/",
                           origin), 503, "netease_local")
        url = urlsplit(origin)
        try:
            self.port = url.port
        except ValueError:
            raise Problem(503, "netease_local") from None
        check(self.port, 503, "netease_local")
        self.host = url.hostname
        self.session = None

    def _send(self, action, data=None, login=False):
        headers = {"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"}
        if self.session and not login:
            headers["Cookie"] = "music_dl_session=" + self.session
        if login:
            headers["Content-Type"] = "application/x-www-form-urlencoded"
            data = urlencode(data).encode("ascii")
        elif data is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(data, separators=(",", ":")).encode()
        connection = HTTPConnection(self.host, self.port, timeout=4)
        try:
            connection.request("POST" if data is not None else "GET", "/music/" + action, data, headers)
            response = connection.getresponse()
            if login:
                # Successful login is a 302, bad credentials render a 200 HTML page.
                # Consume the one management session here. Never follow Location.
                location = response.getheader("Location")
                check(location != "/music/setup", 503, "netease_setup")
                check(response.status == 302 and location == "/music", 503, "netease_admin")
                cookies = SimpleCookie(response.getheader("Set-Cookie") or "")
                session = cookies.get("music_dl_session")
                check(session and re.fullmatch(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", session.value),
                      503, "netease_admin")
                self.session = session.value
                return
            check(response.status in (200, 401), 502, "netease_backend")
            raw = response.read(131073)
            check(len(raw) <= 131072, 502, "netease_backend")
            reply = json.loads(raw, object_pairs_hook=unique_fields)
            check(isinstance(reply, dict), 502, "netease_backend")
            if response.status == 401:
                raise Problem(503, "netease_setup" if reply.get("setupRequired") is True else "netease_admin")
            return reply
        except _ERRORS:
            raise Problem(502, "netease_backend") from None
        finally:
            connection.close()

    def login(self, admin):
        self._send("login", admin, login=True)

    def read(self):
        # Upstream has no GET per source. Keep just this value in the operation.
        value = self._send("cookies").get("netease", "")
        check(isinstance(value, str), 502, "netease_backend")
        return value

    def write(self, value):
        # SetAll is a patch. An empty value deletes just this provider.
        check(self.session, 503, "netease_admin")
        result = self._send("cookies", {"netease": value})
        check(result.get("status") == "ok", 502, "netease_backend")
        check(self.read() == value, 502, "netease_backend")


class NeteaseSession:
    def __init__(self):
        # In-memory tickets are bound to the current session, operator and origin.
        # A restart invalidates the confirmation dialog, never the account scope.
        self.secret = secrets.token_bytes(32)

    def ticket(self, origin, admin, previous, stamp):
        message = json.dumps([origin, admin, previous, stamp], sort_keys=True).encode()
        return hmac.new(self.secret, message, hashlib.sha256).hexdigest()

    def request(self, owner, origin, body):
        try:
            data = json.loads(body, object_pairs_hook=unique_fields)
        except (ValueError, RecursionError):
            raise Problem() from None
        check(isinstance(data, dict))
        op = data.get("op")
        check(op in ("status", "bind", "unbind"))
        value = ""
        if op == "status":
            check(set(data) == {"op"})
        else:
            fields = {"op", "confirm", "ticket", "stamp"}
            check(set(data) == (fields | {"cookie"} if op == "bind" else fields) and data["confirm"] is True)
            check(isinstance(data["ticket"], str) and re.fullmatch("[a-f0-9]{64}", data["ticket"]))
            check(type(data["stamp"]) is int and 0 <= time.time() - data["stamp"] < 600,
                  409, "netease_changed")
            if op == "bind":
                value = session_value(data["cookie"])

        path = os.environ.get(_ADMIN)
        if not path and op == "status":
            return {"version": 1, "enabled": False}
        check(path, 503, "netease_admin")
        backend = MusicBackend(origin)
        admin = credentials(path)
        library = owner.personal
        with library.session_lock:
            owner.engine.start()
            backend.login(admin)
            previous = backend.read()
            if op == "status":
                stamp = int(time.time())
                status = {"version": 1, "enabled": True, "linked": bool(previous), "stamp": stamp,
                          "ticket": self.ticket(origin, admin, previous, stamp)}
                # A crash after upstream deletion can leave no cookie but an
                # unresolved transition. Allow an explicit unlink to finish it.
                with owner.connect() as conn:
                    if conn.execute("SELECT 1 FROM options WHERE k='netease_changing'").fetchone():
                        status["review"] = True
                return status
            check(hmac.compare_digest(data["ticket"], self.ticket(origin, admin, previous, data["stamp"])),
                  409, "netease_changed")
            # Invalidate pending confirmations even on a failed verification.
            self.secret = secrets.token_bytes(32)
            clean = library.begin_change(owner)
            try:
                backend.write(value)
                if value:
                    check(library.cards(owner), 422, "netease_unverified")
                    check(backend.read() == value, 409, "netease_changed")
                library.finish_change(owner, bool(value))
            except Exception as cause:
                # The POST may have succeeded even if its reply was lost. Recover
                # only our own write. Never overwrite another administrator's edit.
                try:
                    backend.login(admin)
                    live = backend.read()
                    if live != previous:
                        check(live == value, 409, "netease_changed")
                        backend.write(previous)
                    if clean:
                        library.cancel_change(owner)
                    else:
                        raise Problem(503, "netease_review")
                except Exception:
                    raise Problem(503, "netease_review") from None
                if isinstance(cause, Problem) and cause.code == "netease_unverified":
                    raise Problem(422, "netease_unverified") from None
                raise Problem(502, "netease_restored") from None
            return {"version": 1, "linked": bool(value)}
