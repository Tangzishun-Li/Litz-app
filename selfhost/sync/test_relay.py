"""Offline integration coverage. No external service, identity or user files."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import redirect_stderr, redirect_stdout
from http.client import HTTPConnection
import io
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

if __package__:
    from . import relay, vault
else:
    import relay
    import vault


def row(kind="book", **edits):
    body = dict(kind=kind, key=secrets.token_hex(32), base=0, op=secrets.token_hex(16),
                box=secrets.token_urlsafe(88))
    return body | edits


def pull(kind="book", after=0, wait=0):
    return dict(kind=kind, after=after, wait=wait)


class RelayTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name)
        self.app = relay.create(self.path / "state")
        self.check = secrets.token_hex(32)
        self.first = self.app.store.owner_code()["code"]
        self.owner = self.pair(self.first)

    def send(self, action, body=None, auth=None, *, status=200, app=None, **extra):
        data = body if isinstance(body, bytes) else json.dumps({} if body is None else body).encode()
        env = {"PATH_INFO": relay.PREFIX + action, "REQUEST_METHOD": "POST",
               "CONTENT_TYPE": "application/json; charset=utf-8",
               "CONTENT_LENGTH": str(len(data)), "wsgi.input": io.BytesIO(data)}
        if auth:
            env["HTTP_AUTHORIZATION"] = "Bearer " + auth["token"]
        result = []
        target = self.app if app is None else app
        raw = b"".join(target(env | extra, lambda line, headers: result.extend([line, dict(headers)])))
        code = int(result[0][:3])
        if status is not None:
            self.assertEqual(status, code)
        self.assertEqual("no-store", result[1]["Cache-Control"])
        self.assertEqual(len(raw), int(result[1]["Content-Length"]))
        self.assertLess(len(raw), 1_100_000)
        if code == 429:
            self.assertEqual("5", result[1]["Retry-After"])
        if code not in (200, 409):
            self.assertEqual(b"{}", raw)
        reply = json.loads(raw)
        return reply if status is not None else (code, reply)

    def pair(self, code, **kwargs):
        return self.send("pair", dict(code=code, check=kwargs.pop("check", self.check)), **kwargs)

    def invite(self):
        return self.send("invite", auth=self.owner)["code"]

    def test_pairing_and_expiry(self):
        self.assertRegex(self.first, "^O-[A-Z2-7]{26}$")
        self.assertEqual(set(self.owner), {"token", "owner", "vault", "device"})
        self.assertIs(True, self.owner["owner"])
        self.assertRegex(self.owner["device"], "^[a-f0-9]{16}$")
        self.assertRegex(self.owner["vault"], "^[a-f0-9]{32}$")
        self.assertTrue(len(self.owner["token"]) == 43)
        self.pair(self.first, status=401)
        with self.assertRaises(vault.Rejected):
            self.app.store.owner_code()
        with patch.object(vault.time, "time", return_value=1000):
            ticket = self.send("invite", auth=self.owner)
        self.assertEqual(1900, ticket["expires"])
        with patch.object(vault.time, "time", return_value=1900):
            self.pair(ticket["code"], status=401)
        old = self.invite()
        new = self.invite()
        self.assertRegex(new, "^M-[A-Z2-7]{26}$")
        self.pair(old, status=401)
        self.pair("R-" + new[2:], status=401)
        self.pair(new, check=secrets.token_hex(32), status=403)
        member = self.pair(new)
        self.assertIs(False, member["owner"])
        self.assertEqual(member["vault"], self.owner["vault"])
        self.assertTrue(self.owner["token"] != member["token"])
        self.send("devices", auth=member)
        for value in (member["token"], self.owner["token"], new, self.first):
            self.assertFalse(value.encode() in self.app.store.path.read_bytes())

    def test_pair_race_and_role_separation(self):
        with ThreadPoolExecutor(2) as pool:
            code = self.invite()
            replies = list(pool.map(lambda _: self.pair(code, status=None), range(2)))
        self.assertEqual([200, 401], sorted(status for status, _ in replies))
        member = next(body for status, body in replies if status == 200)
        other = self.pair(self.invite())
        for action in ("invite", "cancel"):
            self.send(action, auth=member, status=403)
        for target in (self.owner, other):
            self.send("revoke", {"device": target["device"]}, member, status=403)
        canceled = self.invite()
        self.send("cancel", auth=self.owner)
        self.pair(canceled, status=401)
        self.send("revoke", {"device": member["device"]}, self.owner)
        self.send("devices", auth=member, status=401)
        self.send("revoke", {"device": other["device"]}, other)
        self.send("devices", auth=other, status=401)
        self.assertEqual([dict(device=self.owner["device"], owner=True)],
                         self.send("devices", auth=self.owner)["devices"])

    def test_recovery_is_atomic_and_preserves_members(self):
        member = self.pair(self.invite())
        invitation = self.invite()
        code = self.app.store.owner_code(recovery=True)["code"]
        self.assertRegex(code, "^R-[A-Z2-7]{26}$")
        self.send("devices", auth=self.owner, status=401)
        self.pair(invitation, status=401)
        self.pair(code, check=secrets.token_hex(32), status=403)
        self.app = relay.create(self.path / "state")
        owner = self.pair(code)
        self.assertTrue(owner["owner"])
        self.assertEqual(self.owner["vault"], owner["vault"])
        self.assertEqual(2, len(self.send("devices", auth=member)["devices"]))
        invitation = self.send("invite", auth=owner)["code"]
        self.send("revoke", {"device": owner["device"]}, owner)
        self.pair(invitation, status=401)
        self.send("devices", auth=owner, status=401)

    def test_two_spaces_and_revoked_generation_keep_late_retries_idempotent(self):
        member = self.pair(self.invite())
        with self.app.store.transaction() as db:
            owner_principal = vault.principal(
                db, vault.authenticate(db, "Bearer " + self.owner["token"]))
            member_principal = vault.principal(
                db, vault.authenticate(db, "Bearer " + member["token"]))
        self.assertEqual(owner_principal.account, owner_principal.space)
        self.assertEqual(self.owner["vault"], owner_principal.space)
        self.assertEqual(self.owner["device"], owner_principal.device)
        self.assertEqual(("manage", "read", "write"), owner_principal.permissions)
        self.assertEqual(("read", "write"), member_principal.permissions)
        self.assertEqual(0, owner_principal.generation)
        first = row()
        # A lost acknowledgement followed by revocation must reject the old
        # device's retry, while the already committed object stays visible once.
        self.assertEqual({"rev": 1}, self.send("push", first, member))
        self.send("revoke", {"device": member["device"]}, self.owner)
        self.send("push", first, member, status=401)
        with self.app.store.transaction() as db:
            owner_after = vault.principal(
                db, vault.authenticate(db, "Bearer " + self.owner["token"]))
            self.assertEqual(1, owner_after.generation)
            self.assertEqual(owner_after.generation,
                             vault.revoked_generation(db, member["device"]))
        self.assertEqual(dict(rows=[first | {"rev": 1}], cursor=1, more=False),
                         self.send("pull", pull(), self.owner))
        # A re-paired device can safely replay the same operation; it receives
        # the committed revision and does not create a duplicate row/write.
        replacement = self.pair(self.invite())
        self.assertEqual({"rev": 1}, self.send("push", first, replacement))
        self.assertEqual(dict(rows=[first | {"rev": 1}], cursor=1, more=False),
                         self.send("pull", pull(), self.owner))
        # A different account/space in another database may reuse the exact
        # same object identifier/op/box without crossing accounts.
        peer = relay.create(self.path / "peer")
        peer_owner = self.send("pair", dict(code=peer.store.owner_code()["code"],
                                            check=self.check), app=peer)
        self.assertEqual({"rev": 1}, self.send("push", first, peer_owner, app=peer))
        self.assertEqual(dict(rows=[first | {"rev": 1}], cursor=1, more=False),
                         self.send("pull", pull(), peer_owner, app=peer))
        self.send("revoke", {"device": peer_owner["device"]}, peer_owner, app=peer)
        self.assertEqual(dict(rows=[first | {"rev": 1}], cursor=1, more=False),
                         self.send("pull", pull(), self.owner))
        self.send("pull", pull(), peer_owner, status=401, app=peer)
        # Management recovery advances the generation and invalidates the old
        # owner token while preserving healthy members.
        generation = owner_after.generation
        recovery_code = self.app.store.owner_code(recovery=True)["code"]
        self.send("devices", auth=self.owner, status=401)
        with self.app.store.transaction() as db:
            self.assertEqual(generation + 1, vault.Vault._generation(db))
        recovered_owner = self.pair(recovery_code)
        self.assertEqual(("manage", "read", "write"),
                         self.principal_of(recovered_owner).permissions)
        self.assertEqual(generation + 1,
                         self.principal_of(recovered_owner).generation)

    def principal_of(self, account):
        with self.app.store.transaction() as db:
            return vault.principal(
                db, vault.authenticate(db, "Bearer " + account["token"]))

    def test_context_cas_race_lost_ack_and_restart(self):
        member = self.pair(self.invite())
        first = row()
        self.assertEqual({"rev": 1}, self.send("push", first, self.owner))
        self.app = relay.create(self.path / "state")
        self.assertEqual({"rev": 1}, self.send("push", first, self.owner))
        conflict = self.send("push", first | {"box": secrets.token_urlsafe(42)}, member, status=409)
        self.assertEqual({"current": first | {"rev": 1}}, conflict)
        self.send("push", row(op=first["op"]), member, status=409)
        self.send("push", row(base=2), member, status=409)
        drafts = [row(key=first["key"], base=1) for _ in range(2)]
        with ThreadPoolExecutor(2) as pool:
            replies = list(pool.map(lambda i: self.send(
                "push", drafts[i], [member, self.owner][i], status=None), range(2)))
        self.assertEqual([200, 409], sorted(status for status, _ in replies))
        winner = next(i for i, response in enumerate(replies) if response[0] == 200)
        current = drafts[winner] | {"rev": 2}
        self.assertEqual({"current": current}, replies[1 - winner][1])
        self.assertEqual({"current": current}, self.send("push", first, self.owner, status=409))
        self.assertEqual(dict(rows=[current], cursor=2, more=False), self.send("pull", pull(), member))
        self.assertEqual(dict(rows=[], cursor=2, more=False), self.send("pull", pull(after=2), member))

    def test_pagination_does_not_skip_changes_or_cross_kinds(self):
        self.assertEqual(set("book position playlist history queue favorites read star interest".split()),
                         vault.KINDS)
        rows = [row(box=secrets.token_urlsafe(49152)) for _ in range(17)]
        for item in rows:
            self.send("push", item, self.owner)
        batch = self.send("pull", pull(), self.owner)
        self.assertTrue(batch["more"])
        self.assertEqual(list(range(1, 17)), [r["rev"] for r in batch["rows"]])
        self.assertEqual(16, batch["cursor"])
        for name in vault.KINDS - {"book"}:
            self.send("push", row(name, key=rows[0]["key"]), self.owner)
            scope = self.send("pull", pull(name), self.owner)
            self.assertEqual([name], [r["kind"] for r in scope["rows"]])
        replacement = row(key=rows[0]["key"], base=1)
        self.send("push", replacement, self.owner)
        final = self.send("pull", pull(after=batch["cursor"]), self.owner)
        self.assertFalse(final["more"])
        self.assertEqual(26, final["cursor"])
        self.assertEqual([17, 26], [r["rev"] for r in final["rows"]])
        self.send("pull", pull(after=27), self.owner, status=409)
        self.send("wait", dict(cursors=dict(book=0, history=27), wait=0), self.owner, status=409)

    def assert_waiting(self, count):
        limit = time.monotonic() + 4
        while time.monotonic() < limit:
            with self.app.signal:
                if self.app.waiters.total() == count:
                    return
            time.sleep(.01)
        self.fail("Long poll did not enter its wait state")

    def test_wake_timeout_and_revocation_during_wait(self):
        member = self.pair(self.invite())
        cursors = dict(cursors={"read": 0, "star": 0}, wait=5)
        self.assertEqual({"changed": False}, self.send("wait", cursors | {"wait": 1}, member))
        with ThreadPoolExecutor(2) as pool:
            wait = pool.submit(self.send, "wait", cursors, member)
            poll = pool.submit(self.send, "pull", pull("read", wait=5), member)
            self.assert_waiting(2)
            self.send("wait", cursors, member, status=429)
            self.send("push", row(), self.owner)
            self.assertFalse(wait.done())
            self.assertFalse(poll.done())
            self.send("push", row("star"), self.owner)
            self.assertEqual({"changed": True}, wait.result(timeout=3))
            self.assertFalse(poll.done())
            self.send("push", row("read"), self.owner)
            self.assertEqual(3, poll.result(timeout=3)["cursor"])
            wait = pool.submit(self.send, "pull", pull("position", wait=5), member, status=401)
            self.assert_waiting(1)
            self.send("revoke", {"device": member["device"]}, self.owner)
            self.send("push", row("position"), self.owner)
            self.assertEqual({}, wait.result(timeout=3))
            wait = pool.submit(self.send, "pull", pull("queue", wait=5), self.owner, status=401)
            self.assert_waiting(1)
            vault.Vault(self.path / "state").owner_code(recovery=True)
            self.assertEqual({}, wait.result(timeout=3))
        self.assertFalse(self.app.waiters)

    def test_limits_fail_without_partial_writes(self):
        good = row()
        with patch.object(vault, "MAX_ROWS", 1), patch.object(vault, "MAX_BYTES", len(good["box"])):
            self.send("push", good, self.owner)
            self.send("push", row(), self.owner, status=413)
            self.send("push", row(key=good["key"], base=1, box=secrets.token_urlsafe(99)),
                      self.owner, status=413)
            self.send("push", row(key=good["key"], base=1, box=secrets.token_urlsafe(29)), self.owner)
        self.assertEqual(2, self.send("pull", pull(), self.owner)["cursor"])
        with patch.object(vault, "MAX_DEVICES", 1):
            self.send("invite", auth=self.owner, status=409)
        self.app.pairings = relay.Window(1, 60)
        self.pair(self.first, status=401)
        self.pair(self.first, status=429)

    def test_strict_http_schema_and_no_gateway_fallback(self):
        self.app.reverse_proxy = True
        self.send("devices", auth=self.owner, status=403)
        self.send("devices", auth=self.owner, HTTP_X_FORWARDED_PROTO="http", status=403)
        self.send("devices", auth=self.owner, HTTP_X_FORWARDED_PROTO="https")
        self.app.reverse_proxy = False
        for headers in (dict(QUERY_STRING="debug"), dict(PATH_INFO="/pulse-edge/desktop"),
                        dict(RAW_URI="/prefix"), dict(REQUEST_METHOD="PUT"),
                        dict(HTTP_TRANSFER_ENCODING="chunked"), dict(CONTENT_TYPE="text/plain"),
                        dict(HTTP_CONTENT_ENCODING="gzip"), dict(CONTENT_LENGTH="2,2")):
            self.send("devices", auth=self.owner, status=400, **headers)
        self.send("push", auth=self.owner, CONTENT_LENGTH="80000", status=413)
        for data in (b"[]", b"x", b'{"wait":0,"wait":1,"kind":"book","after":0}', b"\x80",
                     pull("other"), pull(after=True), pull(after=2**63), pull(wait=21),
                     pull(wait=1.5), pull(wait=-1), pull(kind=[]), pull() | {"extra": None}):
            self.send("pull", data, self.owner, status=400)
        self.send("wait", dict(cursors={}, wait=0), self.owner, status=400)
        self.send("wait", dict(cursors={"feed": 0}, wait=1), self.owner, status=400)
        for data in (row(op=[]), row(key="x"), row(box="+" * 40), row(box="x" * 41),
                     row() | {"url": "invalid"}, row(base=-1)):
            self.send("push", data, self.owner, status=400)
        for n in (28, 49153):
            self.send("push", row(box=secrets.token_urlsafe(n)), self.owner, status=413)
        for action in relay.ACTIONS - {"pair"}:
            self.send(action, pull(), status=401)
        self.send("pair", dict(code=self.first, check=self.check), self.owner, status=400)
        self.send("devices", auth=self.owner, status=401,
                  HTTP_AUTHORIZATION="Bearer " + secrets.token_urlsafe(32))

    def test_snapshot_and_restore_cannot_revive_tokens_or_invitations(self):
        original = row()
        self.send("push", original, self.owner)
        member = self.pair(self.invite())
        code = self.invite()
        export = self.path / "archive.sqlite3"
        vault.snapshot(self.app.store.path, export)
        with self.assertRaises(FileExistsError):
            vault.snapshot(self.app.store.path, export)
        self.send("push", row(), self.owner)
        target = self.path / "restored"
        vault.snapshot(export, vault.database_path(target))
        self.app = relay.create(target)
        self.send("devices", auth=self.owner, status=401)
        self.send("devices", auth=member, status=401)
        self.pair(code, status=401)
        owner = self.pair(self.app.store.owner_code(recovery=True)["code"])
        self.assertEqual(self.owner["vault"], owner["vault"])
        self.send("pull", pull(after=2), owner, status=409)
        self.assertEqual([original | {"rev": 1}], self.send("pull", pull(), owner)["rows"])
        if os.name == "posix":
            self.app.store.path.chmod(0o640)
            with self.assertRaises(PermissionError):
                relay.create(target)

    def test_operator_backup_pipe_and_no_overwrite(self):
        self.send("push", row(), self.owner)
        base = [sys.executable, "-B", str(Path(relay.__file__).absolute()), "--state"]
        command = [*base, str(self.path / "state")]
        archive = self.path / "snapshot.sqlite3"
        subprocess.run([*command, "backup", str(archive)], capture_output=True, check=True)
        target = self.path / "restore"
        restore = [*base, str(target), "restore", "-"]
        data = archive.read_bytes()
        subprocess.run(restore, input=data, capture_output=True, check=True)
        self.assertNotEqual(0, subprocess.run(restore, input=data, capture_output=True).returncode)
        result = subprocess.run([*base, str(target), "recover"], capture_output=True, check=True, text=True)
        self.app = relay.create(target)
        account = self.pair(result.stdout.strip())
        self.assertEqual(1, self.send("pull", pull(), account)["cursor"])
        subprocess.run([*base, str(target), "revoke"], input=account["device"] + "\n",
                       capture_output=True, check=True, text=True)
        self.send("devices", auth=account, status=401)

    def test_local_http_and_cli_no_request_logs(self):
        state = self.path / "local"
        command = [sys.executable, "-B", str(Path(relay.__file__).absolute()), "--state", str(state)]
        result = subprocess.run([*command, "owner"], capture_output=True, check=True, text=True)
        self.assertEqual("", result.stderr)
        with patch("socket.getfqdn") as resolve:
            server = relay.local_server(state, 0)
            self.addCleanup(server.server_close)
            resolve.assert_not_called()
        self.assertEqual("127.0.0.1", server.server_address[0])
        self.assertEqual("127.0.0.1", server.base_environ["SERVER_NAME"])
        self.assertEqual(str(server.server_address[1]), server.base_environ["SERVER_PORT"])
        logs = io.StringIO()
        with redirect_stderr(logs), redirect_stdout(logs):
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                conn = HTTPConnection(*server.server_address, timeout=4)
                self.addCleanup(conn.close)
                conn.request("GET", "/healthz")
                self.assertEqual({"ok": True}, json.loads(conn.getresponse().read()))
                body = json.dumps({"code": result.stdout.strip(), "check": self.check})
                conn.request("POST", relay.PREFIX + "pair", body, {"Content-Type": "application/json"})
                response = conn.getresponse()
                self.assertEqual(200, response.status)
                credentials = json.loads(response.read())
                conn.request("POST", relay.PREFIX + "devices", "{}",
                             {"Authorization": "Bearer " + credentials["token"],
                              "Content-Type": "application/json"})
                self.assertEqual(1, len(json.loads(conn.getresponse().read())["devices"]))
                conn.request("GET", "/bad?probe=synthetic")
                self.assertEqual(b"{}", conn.getresponse().read())
            finally:
                server.shutdown()
                thread.join(timeout=4)
        self.assertEqual("", logs.getvalue())


if __name__ == "__main__":
    unittest.main()
