"""Synthetic offline desktop requests. No real account, socket or credential is needed."""
from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor
from hashlib import sha256
from pathlib import Path
from unittest.mock import Mock, call, patch
import io
import json
import multiprocessing
import os
import tempfile
import threading
import time
import unittest

from cryptography.hazmat.primitives.asymmetric import ec

import desktop
import gateway
import manage
from test_device_access import signed
from test_gateway import SAMPLE


PATH = "/pulse-edge/desktop"
LINK = PATH + "/link"
PAIR = PATH + "/pair"
RSS = dict(base="https://rss.example.org/home/", user="reader", password="fixture-only")
TOTAL = "user/-/state/com.google/reading-list"


def start_together(gate):
    gate.wait(timeout=20)


def field(**values):
    return json.dumps(values, separators=(",", ":")).encode()


class DesktopAPI(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.app = gateway.Gateway(self.root, monitor=False)

    def send(self, auth="", path=PATH, method="GET", scheme="https", body=b"", **extra):
        env = {"wsgi.url_scheme": scheme, "PATH_INFO": path, "REQUEST_METHOD": method,
               "wsgi.input": io.BytesIO(body), "CONTENT_LENGTH": str(len(body)),
               "HTTP_AUTHORIZATION": auth, **extra}
        response = []
        data = b"".join(self.app(env, lambda status, headers: response.extend([status, dict(headers)])))
        self.assertEqual("no-store", response[1]["Cache-Control"])
        self.assertEqual(len(data), int(response[1]["Content-Length"]))
        return int(response[0][:3]), data

    def get(self, auth):
        status, raw = self.send(auth)
        self.assertEqual(200, status)
        return json.loads(raw)

    def activate(self):
        self.phone = ec.generate_private_key(ec.SECP256R1())
        request = signed(self.phone, "/device/activate", manage.pair(self.root).encode())
        self.assertTrue(self.app.phone["hub"].verify(request))

    def sign(self, body, key=None, audience="seoul"):
        headers = signed(key or self.phone, "/desktop/link", body, audience=audience).headers
        return {"HTTP_" + k.upper().replace("-", "_"): v for k, v in headers.items() if k.startswith("X-")}

    def link(self, action):
        body = field(action=action)
        status, raw = self.send(path=LINK, method="POST", body=body, **self.sign(body))
        self.assertEqual(200, status)
        return json.loads(raw)

    def redeem(self, code):
        return self.send(path=PAIR, method="POST", body=field(code=code))

    def test_optional_playlists_are_read_only_and_pinned_to_both_grants(self):
        import desktop_music
        from unittest.mock import Mock
        path = PATH + "/netease"
        auth = "Bearer " + desktop.issue(self.root)
        library = self.app.db
        engine = library.engine
        engine.start = Mock()
        key = "a" * 24
        def source(action, params):
            if action == "user_playlists":
                return [dict(source="netease", kind="playlist", name="示例", id="31", key=key, duration=1)]
            self.assertEqual(("playlist", {"source": "netease", "id": "31"}), (action, params))
            return [dict(source="netease", kind="song", name="曲名", artist="歌手", duration=61,
                         album="专辑", cover="unwanted", extra="private")]
        engine.query = Mock(side_effect=source)
        def post(data, bearer=auth, **kw):
            return self.send(bearer, path, "POST", body=data, **kw)
        lists = field(op="lists")
        self.assertEqual(403, post(lists)[0])
        self.assertEqual(401, post(lists, "")[0])
        from music_shelf import Problem
        with self.assertRaises(Problem) as error:
            desktop_music.allow(self.root, library)
        self.assertEqual(403, error.exception.status)
        library.personal.account_scope(library)
        with self.assertRaises(Problem):
            desktop_music.allow(self.root, library)
        library.personal.finish_change(library, True)
        desktop_music.allow(self.root, library)
        self.assertEqual(401, post(lists, scheme="http")[0])
        for bad in (field(op="shared"), field(op="lists", url="unexpected"),
                    b'{"op":"lists","op":"lists"}', b"1" * 513):
            self.assertEqual(400, post(bad)[0])
        engine.start.assert_not_called()
        status, raw = post(lists)
        self.assertEqual(200, status)
        scope = json.loads(raw)["scope"]
        self.assertEqual([dict(name="示例", count=1, key=key)], json.loads(raw)["items"])
        self.assertEqual(409, post(field(op="open", key="b"*24, scope=scope))[0])
        data = field(op="open", key=key, scope=scope)
        status, raw = post(data)
        self.assertEqual(200, status)
        self.assertEqual([dict(name="曲名", ar=[dict(name="歌手")], al=dict(name="专辑"), dt=61000)],
                         json.loads(raw)["tracks"])
        with library.connect() as conn:
            conn.execute("DELETE FROM options WHERE k='netease_bound'")
        self.assertEqual(403, post(lists)[0])
        with library.connect() as conn:
            conn.execute("INSERT INTO options VALUES('netease_bound', '1')")
            conn.execute("UPDATE options SET value=? WHERE k='netease_scope'", ("f"*32,))
        self.assertEqual(409, post(data)[0])
        self.assertEqual(403, post(lists)[0])
        desktop_music.allow(self.root, library)
        other = "Bearer " + desktop.issue(self.root)
        self.assertEqual(401, post(lists)[0])
        self.assertEqual(403, post(lists, other)[0])
        desktop_music.allow(self.root, library)
        engine.query.side_effect = lambda *args: (desktop_music.disable(self.root), [])[1]
        self.assertEqual(403, post(lists, other)[0])

    def test_signed_phone_can_replace_one_mac_without_interrupting_it_early(self):
        self.activate()
        self.assertEqual(dict(enabled=False, expiresAt=0), self.link("status"))
        first = self.link("issue")
        self.assertFalse(first["enabled"])
        self.assertRegex(first["code"], "^[A-Z2-7]{20}$")
        self.assertEqual(dict(enabled=False, expiresAt=first["expiresAt"]), self.link("status"))
        self.app = gateway.Gateway(self.root, monitor=False)
        status, raw = self.redeem(first["code"])
        self.assertEqual(200, status)
        self.assertEqual({"token"}, set(json.loads(raw)))
        token = json.loads(raw)["token"]
        self.assertRegex(token, "^[a-zA-Z0-9_-]{43}$")
        auth = "Bearer " + token
        self.assertEqual((401, b""), self.redeem(first["code"]))
        self.assertEqual(dict(enabled=True, expiresAt=0), self.link("status"))
        second = self.link("issue")
        self.assertTrue(second["enabled"])
        disk = (self.root / desktop.SECRET).read_text()
        self.assertNotIn(token, disk)
        self.assertNotIn(second["code"], disk)
        third = self.link("issue")
        self.assertEqual((401, b""), self.redeem(second["code"]))
        self.assertEqual(200, self.send(auth)[0])
        self.assertEqual(dict(enabled=True, expiresAt=0), self.link("cancel"))
        self.assertEqual((401, b""), self.redeem(third["code"]))
        self.assertEqual(200, self.send(auth)[0])
        replacement = self.link("issue")
        new_auth = "Bearer " + json.loads(self.redeem(replacement["code"])[1])["token"]
        self.assertEqual((401, b""), self.send(auth))
        self.assertEqual(200, self.send(new_auth)[0])
        pending = self.link("issue")
        self.assertEqual(dict(enabled=False, expiresAt=0), self.link("revoke"))
        self.assertEqual((401, b""), self.send(new_auth))
        self.assertEqual((401, b""), self.redeem(pending["code"]))
        self.assertTrue(self.app.phone["hub"].verify(signed(self.phone)))

    def test_only_bound_signed_phone_can_manage_no_replay_or_wrong_audience(self):
        self.activate()
        issue = field(action="issue")
        auth = "Bearer " + desktop.issue(self.root)
        for hdr in ({}, self.sign(issue, audience="hub"),
                    self.sign(issue, ec.generate_private_key(ec.SECP256R1())),
                    self.sign(field(action="status"))):
            self.assertEqual((401, b""), self.send(auth, LINK, "POST", body=issue, **hdr))
        self.assertEqual((401, b""), self.send(path=LINK, method="POST", scheme="http", body=issue, **self.sign(issue)))
        self.assertEqual(404, self.send(
            path="/pulse/desktop/link", method="POST", body=issue, **self.sign(issue, audience="hub"))[0])
        for bad in (b'{"action":"issue","action":"status"}', field(action="issue", id="x"),
                    field(action="reset"), field(action=1), issue + b" " * 128):
            self.assertEqual((400, b""), self.send(path=LINK, method="POST", body=bad, **self.sign(bad)))
        self.assertEqual(dict(enabled=True, expiresAt=0), self.link("status"))
        hdr = self.sign(issue)
        self.assertEqual(200, self.send(path=LINK, method="POST", body=issue, **hdr)[0])
        self.assertEqual((401, b""), self.send(path=LINK, method="POST", body=issue, **hdr))
        self.assertEqual(200, self.send(auth)[0])

    def test_pair_endpoint_is_strict_and_never_consumes_on_malformed_input(self):
        before = set(self.root.iterdir())
        self.assertEqual((401, b""), self.redeem("A"*20))
        self.assertEqual(before, set(self.root.iterdir()))
        self.activate()
        code = self.link("issue")["code"]
        body = field(code=code)
        wrong = ("B" if code[0] == "A" else "A") + code[1:]
        for malformed in (field(code=wrong), field(code=code.lower()), field(code=code+"-"), field(code=code[:-1]+"0"),
                          field(code=code+"MORE"), field(code=code, extra="x"), body + b" " * 128,
                          body[:-1] + b',' + body[1:], b"not JSON", b"[]", b"\xff", field(code=[code])):
            self.assertEqual((401, b""), self.send(path=PAIR, method="POST", body=malformed))
        interrupted = Mock()
        interrupted.read.side_effect = ConnectionResetError()
        for bad in ({"QUERY_STRING":"code=x"}, {"HTTP_TRANSFER_ENCODING":"chunked"}, {"wsgi.input":interrupted},
                    {"CONTENT_LENGTH":"-1"}, {"CONTENT_LENGTH":"80"}, {"CONTENT_LENGTH":"129"},
                    {"scheme":"http"}, {"auth":"Bearer invalid"}):
            self.assertEqual((401, b""), self.send(path=PAIR, method="POST", body=body, **bad))
        self.assertEqual((401, b""), self.send(path=PAIR, body=body))
        self.assertEqual(200, self.redeem(code)[0])

    def test_expiry_failed_exchange_and_cli_invalidation(self):
        auth = "Bearer " + desktop.issue(self.root)
        issue = field(action="issue")
        with patch("desktop.time.time", return_value=1700000000) as clock:
            _, offer = desktop.link(self.root, issue)
            self.assertEqual(1700000900, offer["expiresAt"])
            clock.return_value = offer["expiresAt"]
            self.assertEqual((401, b""), self.redeem(offer["code"]))
            self.assertEqual((200, dict(enabled=True, expiresAt=0)), desktop.link(self.root, field(action="status")))
        self.assertEqual(200, self.send(auth)[0])
        _, offer = desktop.link(self.root, issue)
        with patch("desktop.os.replace", side_effect=OSError("interrupted")):
            self.assertEqual((401, b""), self.redeem(offer["code"]))
        self.assertEqual(200, self.send(auth)[0])
        self.assertEqual(200, self.redeem(offer["code"])[0])
        _, offer = desktop.link(self.root, issue)
        updated = "Bearer " + desktop.issue(self.root)
        self.assertEqual((401, b""), self.redeem(offer["code"]))
        self.assertEqual(200, self.send(updated)[0])
        _, offer = desktop.link(self.root, issue)
        desktop.revoke(self.root)
        self.assertEqual((401, b""), self.redeem(offer["code"]))
        self.assertEqual((401, b""), self.send(updated))

    def test_only_one_process_can_redeem_a_code(self):
        self.activate()
        body = field(code=self.link("issue")["code"])
        ctx = multiprocessing.get_context("spawn")
        with ProcessPoolExecutor(max_workers=3, mp_context=ctx, initializer=start_together,
                                 initargs=(ctx.Barrier(3),)) as pool:
            responses = list(pool.map(desktop.pair, [self.root]*3, [body]*3))
        self.assertEqual(2, responses.count((401, None)))
        self.assertEqual(1, sum(status == 200 for status, reply in responses))
        winner = next(reply for status, reply in responses if status == 200)
        self.assertEqual(200, self.send("Bearer " + winner["token"])[0])

    @unittest.skipUnless(os.name == "posix", "Linux state directory and lock permissions")
    def test_insecure_directory_and_lock_fail_closed(self):
        auth = "Bearer " + desktop.issue(self.root)
        _, offer = desktop.link(self.root, field(action="issue"))
        self.root.chmod(0o777)
        self.assertEqual((401, b""), self.send(auth))
        self.assertEqual((401, b""), self.redeem(offer["code"]))
        self.assertEqual((503, None), desktop.link(self.root, field(action="issue")))
        self.root.chmod(0o700)
        lock = self.root / "desktop.lock"
        lock.chmod(0o666)
        self.assertEqual((401, b""), self.redeem(offer["code"]))
        lock.chmod(0o600)
        self.assertEqual(200, self.redeem(offer["code"])[0])

    def test_default_denial_and_exact_read_only_scope(self):
        self.assertEqual((401, b""), self.send("Bearer " + "X" * 43))
        auth = "Bearer " + desktop.issue(self.root)
        with patch.object(self.app.desktop_count, "get") as count:
            for invalid in ("", "Bearer", auth + " ", auth[:-1], auth + ", " + auth,
                            "Bearer " + manage.backup_token(self.root), "Bearer " + "x" * 43):
                self.assertEqual((401, b""), self.send(invalid))
            self.assertEqual((401, b""), self.send(auth, scheme="http"))
            self.assertEqual((401, b""), self.send(auth, scheme="http", HTTP_X_FORWARDED_PROTO="https",
                                                   REMOTE_ADDR="203.0.113.1"))
            for method in ("POST", "PUT", "DELETE", "HEAD"):
                self.assertEqual(405, self.send(auth, method=method)[0])
            for bad in ({"QUERY_STRING":"scope=anything"}, {"CONTENT_LENGTH":"1"},
                        {"HTTP_TRANSFER_ENCODING":"chunked"}):
                self.assertEqual(400, self.send(auth, **bad)[0])
            count.assert_not_called()
        for path in ("/pulse/desktop", "/pulse/nodes", "/pulse-edge/node", "/pulse-edge/rss",
                     "/pulse-edge/device/profile", "/pulse-edge/codex", "/pulse-edge/music/status",
                     "/pulse-edge/library/status", "/backup/Litz-backup.zip"):
            self.assertEqual((401, b""), self.send(auth, path))
        self.assertEqual((401, b""), self.send(auth, "/pulse-edge/rss/refresh", "POST"))
        self.assertEqual(200, self.send(auth, scheme="http", HTTP_X_FORWARDED_PROTO="https",
                                        REMOTE_ADDR="172.16.0.2")[0])
        data = self.get(auth)
        self.assertEqual({"version": 1, "nodes": [], "subscriptions": []},
                         {k: v for k, v in data.items() if k != "generatedAt"})

    def test_manage_rotation_and_revocation_leave_phone_intact(self):
        key = ec.generate_private_key(ec.SECP256R1())
        self.assertTrue(self.app.phone["hub"].verify(signed(key, "/device/activate", manage.pair(self.root).encode())))
        def run(action):
            with patch("sys.argv", ["manage.py", action]), patch.object(manage, "state_dir", return_value=self.root), \
                    patch("builtins.print") as output, patch.object(manage.os, "umask"):
                manage.main()
                return output.call_args.args[0]
        token = run("desktop-token")
        self.assertTrue(desktop.authorized(self.root, "Bearer " + token))
        self.assertEqual(sha256(token.encode()).hexdigest(), (self.root / desktop.SECRET).read_text())
        next_token = run("desktop-token")
        self.assertEqual((401, b""), self.send("Bearer " + token))
        self.assertEqual(200, self.send("Bearer " + next_token)[0])
        run("desktop-revoke")
        run("desktop-revoke")
        self.assertEqual((401, b""), self.send("Bearer " + next_token))
        self.assertTrue(self.app.phone["hub"].verify(signed(key)))
        auth = "Bearer " + desktop.issue(self.root)
        manage.revoke(self.root)
        self.assertEqual(200, self.send(auth)[0])

    def test_atomic_rotation_failure_preserves_last_good_digest(self):
        auth = "Bearer " + desktop.issue(self.root)
        before = set(self.root.iterdir())
        with patch("desktop.os.replace", side_effect=OSError("interrupted")), self.assertRaises(OSError):
            desktop.issue(self.root)
        self.assertEqual(before, set(self.root.iterdir()))
        self.assertEqual(200, self.send(auth)[0])
        (self.root / desktop.SECRET).write_bytes(b"not-a-digest")
        self.assertEqual((401, b""), self.send(auth))

    @unittest.skipUnless(os.name == "posix", "Linux permissions in the runtime image")
    def test_digest_is_owner_only_and_does_not_follow_symlinks(self):
        auth = "Bearer " + desktop.issue(self.root)
        path = self.root / desktop.SECRET
        self.assertEqual(0o600, path.stat().st_mode & 0o777)
        path.chmod(0o644)
        self.assertEqual((401, b""), self.send(auth))
        path.chmod(0o600)
        other = path.rename(self.root / "moved")
        path.symlink_to(other)
        self.assertEqual((401, b""), self.send(auth))

    def test_only_real_telemetry_and_codex_fields_are_projected(self):
        auth = "Bearer " + desktop.issue(self.root)
        self.app.accept(SAMPLE)
        self.app.db.pair(dict(kind="node", name="pending"))
        invite = self.app.db.pair(dict(kind="node", name="工作站"))
        token = self.app.db.worker("/agent/join", "", json.dumps(dict(kind="node", code=invite["code"])).encode())
        self.assertEqual(dict(id=invite["id"], name="工作站", online=False), self.get(auth)["nodes"][1])
        self.app.db.worker("/agent/report", "Bearer " + token["token"], json.dumps(SAMPLE).encode())
        t = int(time.time())
        cfg = dict(hub="https://hidden.invalid/pulse", version=1, labels={"seoul":"云港"})
        (self.root / "device-profile.json").write_text(json.dumps(cfg))
        quota = dict(id="codex-local", measuredAt=t, name="not for display", windows=[
            dict(label="5h", remaining=62.5, resetsAt=t+60, secret="discard"),
            dict(label="7d", remaining=0, resetsAt=t-1)])
        path = self.root / "codex.json"
        path.write_text(json.dumps(dict(subscriptions=[quota], other="discard")))
        data = self.get(auth)
        self.assertEqual({"version", "generatedAt", "nodes", "subscriptions"}, set(data))
        self.assertEqual(["云港", "工作站"], [row["name"] for row in data["nodes"]])
        for row in data["nodes"]:
            self.assertEqual({"id", "name", "online", "measuredAt", "cpuPercent", "memoryPercent"}, set(row))
            self.assertTrue(row["online"])
            self.assertEqual((15, 39), (row["cpuPercent"], row["memoryPercent"]))
        self.assertEqual([dict(id="codex-local", name="Codex", measuredAt=t, windows=[
            dict(label="5h", remaining=62.5, resetsAt=t+60)])], data["subscriptions"])
        path.write_text("broken")
        self.assertEqual([], self.get(auth)["subscriptions"])
        self.app.db.manage("remove", {"id": invite["id"]})
        self.assertEqual(["seoul"], [v["id"] for v in self.get(auth)["nodes"]])

    def test_age_boundary_and_no_invented_readings(self):
        t = 1700000000
        nodes = {
            "linux": dict(name="自用", sample=dict(cpu=0, memory=100, seen=t-35)),
            "windows": dict(name="https://hidden.invalid", sample=dict(cpu=1, memory=3, seen=t-36)),
            "pc": dict(name="192.0.2.77", sample=dict(cpu=50, seen=t+1)),
            "seoul": dict(name="a" * 43, sample=dict(cpu=float("nan"), memory=True, seen=t)),
            "private": dict(sample=dict(cpu=5, seen=t)),
        }
        with patch("desktop.time.time", return_value=t):
            data = desktop.snapshot(nodes, dict(id="codex-local", measuredAt=t-7201, windows=[
                dict(label="5h", remaining=2)]), rss_unread=True)
        self.assertEqual([dict(id="linux", name="自用", online=True, cpuPercent=0, memoryPercent=100, measuredAt=t-35),
                          dict(id="windows", name="Windows", online=False, cpuPercent=1, memoryPercent=3, measuredAt=t-36),
                          dict(id="pc", name="主电脑", online=False),
                          dict(id="seoul", name="服务器", online=False, measuredAt=t)], data["nodes"])
        self.assertEqual([], data["subscriptions"])
        self.assertNotIn("rssUnread", data)

    def test_revoke_during_unread_request_denies_entire_snapshot(self):
        auth = "Bearer " + desktop.issue(self.root)
        def revoke(cfg):
            desktop.revoke(self.root)
            return 5
        self.app.desktop_count = desktop.UnreadCount(lambda: RSS, revoke)
        self.assertEqual((401, b""), self.send(auth))

    def test_freshrss_reads_one_total_and_no_articles(self):
        auth = "Bearer " + desktop.issue(self.root)
        manage.import_config(self.root, "rss", json.dumps(RSS).encode())
        counts = [{"id":"feed/1", "count":15}, {"id":"user/-/label/Ideas", "count":15}, {"id":TOTAL, "count":"23"}]
        with patch("desktop.HTTPSConnection") as tls:
            tls.return_value.getresponse.side_effect = [
                reply(b"SID=discard\nAuth=fixture-token\n"), reply(json.dumps({"unreadcounts":counts}).encode())]
            self.assertEqual(23, self.get(auth)["rssUnread"])
            self.assertEqual(23, self.get(auth)["rssUnread"])
            self.assertEqual([call("rss.example.org", None, timeout=2)] * 2, tls.call_args_list)
            self.assertEqual([
                call("POST", "/home/api/greader.php/accounts/ClientLogin", "Email=reader&Passwd=fixture-only",
                     {"Content-Type": "application/x-www-form-urlencoded"}),
                call("GET", "/home/api/greader.php/reader/api/0/unread-count?output=json",
                     headers={"Authorization":"GoogleLogin auth=fixture-token"})
            ], tls.return_value.request.call_args_list)

    def test_rss_failure_or_removal_does_not_hide_other_metrics(self):
        auth = "Bearer " + desktop.issue(self.root)
        self.app.accept(SAMPLE)
        manage.import_config(self.root, "rss", json.dumps(RSS).encode())
        with patch("desktop.HTTPSConnection") as tls:
            tls.return_value.getresponse.return_value = reply(b"session", 302)
            self.assertNotIn("rssUnread", self.get(auth))
            self.assertEqual(15, self.get(auth)["nodes"][0]["cpuPercent"])
            self.assertEqual(1, tls.call_count)
            (self.root / "rss.json").unlink()
            self.assertNotIn("rssUnread", self.get(auth))


def reply(body, status=200):
    response = io.BytesIO(body)
    response.status = status
    return response


class UnreadTests(unittest.TestCase):
    def test_missing_duplicate_invalid_and_large_are_unknown_not_zero(self):
        for counts in ([], [dict(id="feed/1", count=23)], [dict(id=TOTAL, count=1)]*2,
                       [dict(id=TOTAL, count=-1)], [dict(id=TOTAL, count=True)],
                       [dict(id=TOTAL, count=2147483648)]):
            with patch("desktop.HTTPSConnection") as tls:
                tls.return_value.getresponse.side_effect = [
                    reply(b"Auth=ok"), reply(json.dumps(dict(unreadcounts=counts)).encode())]
                self.assertIsNone(desktop.UnreadCount(lambda: RSS).get())
        with patch("desktop.HTTPSConnection") as tls:
            payload = json.dumps(dict(unreadcounts=[dict(id=TOTAL, count=35)])).encode().ljust(2097153)
            tls.return_value.getresponse.side_effect = [reply(b"Auth=ok"), reply(payload)]
            self.assertIsNone(desktop.UnreadCount(lambda: RSS).get())
        with patch("desktop.HTTPSConnection") as tls:
            self.assertIsNone(desktop.UnreadCount(lambda: dict(RSS, base="http://rss.invalid")).get())
            tls.assert_not_called()

    def test_account_credential_scope_expiry_and_recovery(self):
        cfg = dict(RSS)
        fetch = Mock(side_effect=[0, 7, 10, 22, TimeoutError(), 3])
        counter = desktop.UnreadCount(lambda: dict(cfg), fetch)
        with patch("desktop.time.monotonic", return_value=1) as now:
            self.assertEqual(0, counter.get("first"))
            now.return_value = 60
            self.assertEqual(0, counter.get("first"))
            self.assertEqual(7, counter.get("second"))
            cfg["user"] = "new"
            self.assertEqual(10, counter.get("second"))
            cfg["password"] = "new-fixture"
            self.assertEqual(22, counter.get("second"))
            now.return_value = 120
            self.assertIsNone(counter.get("second"))
            now.return_value = 134
            self.assertIsNone(counter.get("second"))
            now.return_value = 135
            self.assertEqual(3, counter.get("second"))
            self.assertEqual(6, fetch.call_count)

    def test_slow_read_is_bounded_and_coalesces_without_leaking_old_account(self):
        cfg = dict(RSS)
        started, finish = threading.Event(), threading.Event()
        def fetch(current):
            if current["user"] == "reader":
                started.set()
                finish.wait(5)
                return 8
            return 9
        get_count = Mock(side_effect=fetch)
        probe = threading.current_thread()

        # The fetch can start before the first caller reads WAIT. Only the
        # concurrent probe should time out immediately, never the first caller.
        class ProbeCounter(desktop.UnreadCount):
            @property
            def WAIT(self):
                if threading.current_thread() is probe and not finish.is_set():
                    return 0
                return super().WAIT

        counter = ProbeCounter(lambda: dict(cfg), get_count)
        with ThreadPoolExecutor(max_workers=1) as pool:
            first = pool.submit(counter.get)
            try:
                self.assertTrue(started.wait(2))
                self.assertIsNone(counter.get())
                self.assertEqual(1, get_count.call_count)
                self.assertFalse(first.done())
                cfg["user"] = "another"
            finally:
                finish.set()
            self.assertIsNone(first.result(3))
        self.assertEqual(9, counter.get())
        self.assertEqual(2, get_count.call_count)
