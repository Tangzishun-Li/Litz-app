"""Synthetic offline desktop requests. No real account, socket or credential is needed."""
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
from pathlib import Path
from unittest.mock import Mock, call, patch
import io
import json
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
RSS = dict(base="https://rss.example.org/home/", user="reader", password="fixture-only")
TOTAL = "user/-/state/com.google/reading-list"


class DesktopAPI(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.app = gateway.Gateway(self.root, monitor=False)

    def send(self, auth="", path=PATH, method="GET", scheme="https", **extra):
        env = {"wsgi.url_scheme": scheme, "PATH_INFO": path, "REQUEST_METHOD": method,
               "wsgi.input": io.BytesIO(), "HTTP_AUTHORIZATION": auth, **extra}
        response = []
        data = b"".join(self.app(env, lambda status, headers: response.extend([status, dict(headers)])))
        self.assertEqual("no-store", response[1]["Cache-Control"])
        self.assertEqual(len(data), int(response[1]["Content-Length"]))
        return int(response[0][:3]), data

    def get(self, auth):
        status, raw = self.send(auth)
        self.assertEqual(200, status)
        return json.loads(raw)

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
        counter = desktop.UnreadCount(lambda: dict(cfg), get_count)
        with ThreadPoolExecutor(max_workers=1) as pool:
            first = pool.submit(counter.get)
            try:
                self.assertTrue(started.wait(2))
                with patch.object(counter, "WAIT", 0):
                    self.assertIsNone(counter.get())
                    self.assertEqual(1, get_count.call_count)
                cfg["user"] = "another"
            finally:
                finish.set()
            self.assertIsNone(first.result(3))
        self.assertEqual(9, counter.get())
        self.assertEqual(2, get_count.call_count)
