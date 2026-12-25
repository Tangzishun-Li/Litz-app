"""Litz Sync WSGI endpoint and local operator commands."""

import argparse
from collections import Counter, deque
from http import HTTPStatus
import json
import os
from pathlib import Path
import sqlite3
import sys
import tempfile
from threading import Condition
import time

if __package__:
    from . import vault
else:
    import vault

PREFIX = "/litz-sync/v1/"
ACTIONS = {"pair", "invite", "cancel", "devices", "revoke", "push", "pull", "wait"}
READ_ONLY = {"devices", "pull", "wait"}
MAX_REQUEST = 68 * 1024
MAX_WAITERS = 16
DEFAULT_STATE = os.environ.get("LITZ_SYNC_STATE", "data")
ensure = vault.ensure


def unique_object(pairs):
    obj = dict(pairs)
    ensure(len(obj) == len(pairs))
    return obj


def request(env):
    path = env["PATH_INFO"]
    action = path.removeprefix(PREFIX)
    ensure(not env.get("QUERY_STRING") and env.get("RAW_URI", path) == path)
    ensure(path.startswith(PREFIX) and action in ACTIONS and env["REQUEST_METHOD"] == "POST")
    ensure(not env.get("HTTP_TRANSFER_ENCODING") and not env.get("HTTP_CONTENT_ENCODING"))
    ensure(env.get("CONTENT_TYPE", "").split(";")[0].strip().lower() == "application/json")
    length = int(vault.matches(env.get("CONTENT_LENGTH"), r"[0-9]{1,10}"))
    ensure(length <= (MAX_REQUEST if action == "push" else 2048), 413)
    raw = env["wsgi.input"].read(length)
    ensure(len(raw) == length)
    try:
        body = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
    except (ValueError, RecursionError):
        raise vault.Rejected() from None
    ensure(isinstance(body, dict))
    return action, env.get("HTTP_AUTHORIZATION", ""), body


class Window:
    """Per-process bound, independent of any device or proxy forwarding headers."""

    def __init__(self, limit, seconds):
        self.limit = limit
        self.seconds = seconds
        self.events = deque()

    def charge(self):
        now = time.monotonic()
        while self.events and self.events[0] <= now - self.seconds:
            self.events.popleft()
        ensure(len(self.events) < self.limit, 429)
        self.events.append(now)


class Relay:
    def __init__(self, state, reverse_proxy):
        self.store = vault.Vault(state)
        self.reverse_proxy = reverse_proxy
        self.signal = Condition()
        self.waiters = Counter()
        self.traffic = Window(600, 1)
        self.pairings = Window(24, 60)

    def __call__(self, env, start_response):
        status = 200
        try:
            if (env.get("PATH_INFO") == "/healthz" and env.get("REQUEST_METHOD") == "GET"
                    and not env.get("QUERY_STRING")):
                with self.store.transaction() as db:
                    ensure(db.execute("SELECT 1 FROM space").fetchone(), 503)
                reply = {"ok": True}
            else:
                if self.reverse_proxy:
                    ensure(env.get("HTTP_X_FORWARDED_PROTO") == "https", 403)
                reply = self.execute(*request(env))
        except vault.Rejected as err:
            status, reply = err.status, err.reply
        except (OSError, sqlite3.Error):
            status, reply = 503, {}
        except Exception:
            # No exception text, request path or credentials in the HTTP server log.
            status, reply = 500, {}
        data = json.dumps(reply, separators=(",", ":")).encode("ascii")
        headers = [("Content-Type", "application/json"), ("Cache-Control", "no-store"),
                   ("Content-Length", str(len(data))), ("X-Content-Type-Options", "nosniff")]
        if status == 429:
            headers.append(("Retry-After", "5"))
        start_response(f"{status} {HTTPStatus(status).phrase}", headers)
        return [data]

    def execute(self, action, auth, body):
        # The condition covers the last DB read and entry into wait(). No SQLite
        # lock, transaction or connection is retained during a long poll.
        with self.signal:
            self.traffic.charge()
            if action == "pair":
                self.pairings.charge()
                ensure(not auth)
                # Commit expiry cleanup before a rejected pair can roll back
                # its request transaction (401 must not leave invite grants).
                with self.store.transaction(write=True) as db:
                    vault.expire_codes(db)
            if action in ("pull", "wait"):
                return self.poll(action, auth, body)
            with self.store.transaction(write=action not in READ_ONLY) as db:
                if action == "pair":
                    return vault.pair(db, body)
                account = vault.authenticate(db, auth)
                if action == "push":
                    reply = vault.push(db, body, account)
                else:
                    reply = vault.manage(db, account, action, body)
            if action in ("push", "revoke"):
                self.signal.notify_all()
            return reply

    def poll(self, action, auth, body):
        deadline = time.monotonic() + vault.number(body.get("wait"), 20)
        while True:
            with self.store.transaction() as db:
                account = vault.authenticate(db, auth)
                reply = vault.poll(db, action, body, account)
            remaining = deadline - time.monotonic()
            if remaining <= 0 or reply.get("changed") or reply.get("rows"):
                return reply
            device = account["device"]
            ensure(self.waiters.total() < MAX_WAITERS and self.waiters[device] < 2, 429)
            self.waiters[device] += 1
            try:
                # Also detect revocation or recovery in a separate operator process.
                self.signal.wait(min(remaining, 1.0))
            finally:
                self.waiters[device] -= 1
                if not self.waiters[device]:
                    del self.waiters[device]


def create(state=DEFAULT_STATE, *, reverse_proxy=False):
    return Relay(state, reverse_proxy)


def production():
    return create(reverse_proxy=True)


def local_server(state, port):
    """Loopback-only HTTP adapter for isolated synthetic client tests."""
    from socketserver import TCPServer, ThreadingMixIn
    from wsgiref.simple_server import WSGIRequestHandler, WSGIServer, make_server

    class Threaded(ThreadingMixIn, WSGIServer):
        daemon_threads = True

        def server_bind(self):
            # HTTPServer resolves the host name before reporting readiness.
            # This test adapter only binds numeric loopback and needs no DNS.
            TCPServer.server_bind(self)
            self.server_name, self.server_port = self.server_address[:2]
            self.setup_environ()

        def handle_error(self, request, client_address):
            pass  # Never print client addresses, request data or raw exceptions.

    class Quiet(WSGIRequestHandler):
        def log_message(self, *args):
            pass

        def get_environ(self):
            env = super().get_environ()
            env["RAW_URI"] = self.path
            return env

    return make_server("127.0.0.1", port, create(state), Threaded, Quiet)


def main():
    parser = argparse.ArgumentParser(description="Litz Sync local operator")
    parser.add_argument("--state", default=DEFAULT_STATE, type=Path)
    sub = parser.add_subparsers(dest="command", required=True)
    for command in ("owner", "recover", "devices", "revoke"):
        sub.add_parser(command)
    sub.add_parser("serve", help="Loopback synthetic tests only").add_argument("--port", type=int, default=17847)
    for command in ("backup", "restore"):
        sub.add_parser(command).add_argument("file", type=Path)
    args = parser.parse_args()
    if args.command == "serve":
        with local_server(args.state, args.port) as server:
            server.serve_forever()
    elif args.command == "restore":
        target = vault.database_path(args.state)
        if args.file != Path("-"):
            vault.snapshot(args.file, target)
        else:
            # Stream a snapshot from a trusted operator into a fresh volume.
            ensure(not sys.stdin.isatty() and not target.exists())
            with tempfile.TemporaryDirectory(dir=args.state) as directory:
                source = Path(directory) / "archive"
                vault.reserve(source)
                with source.open("wb") as stream:
                    while block := sys.stdin.buffer.read(1 << 20):
                        ensure(stream.tell() + len(block) <= 512 << 20)
                        stream.write(block)
                vault.snapshot(source, target)
    elif args.command == "backup":
        vault.snapshot(args.state / vault.DB_FILE, args.file)
    else:
        store = vault.Vault(args.state)
        if args.command == "devices":
            with store.transaction() as db:
                for row in vault.devices(db)["devices"]:
                    print("owner" if row["owner"] else "member", row["device"])
        elif args.command == "revoke":
            device = input("Device ID: ").strip()
            with store.transaction(write=True) as db:
                ensure(db.execute("SELECT 1 FROM devices WHERE device=?", (device,)).fetchone())
                vault.revoke(db, device)
        else:
            print(store.owner_code(recovery=args.command == "recover")["code"])


if __name__ == "__main__":
    try:
        main()
    except vault.Rejected:
        sys.exit("Operation refused. Verify the command, enrollment state and snapshot.")
    except (OSError, sqlite3.Error, EOFError, ValueError):
        sys.exit("Operation failed. Verify the private storage, available port and input.")
