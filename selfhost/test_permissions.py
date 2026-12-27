"""Synthetic offline B1 permission matrix and per-device revocation tests."""

import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import hashlib
from http.server import BaseHTTPRequestHandler
import io
import json
import os
from pathlib import Path
import secrets
import sqlite3
import tempfile
import threading
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from cryptography.hazmat.primitives.asymmetric import ec

import desktop
import desktop_grants
import desktop_music
import gateway
import manage
from sync import grants as sync_grants
from sync import relay, vault
from test_device_access import signed

PATH = "/pulse-edge/desktop"
LINK = PATH + "/link"
PAIR = PATH + "/pair"
NETEASE = PATH + "/netease"
ALL_SYNC = set(vault.KINDS)


def field(**values):
    return json.dumps(values, separators=(",", ":")).encode()


class DesktopGrantTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        with patch.object(gateway.ops.Ops, "start"):
            self.app = gateway.Gateway(self.root, monitor=False)
        self.phone = ec.generate_private_key(ec.SECP256R1())
        request = signed(self.phone, "/device/activate", manage.pair(self.root).encode())
        self.assertTrue(self.app.phone["hub"].verify(request))
        self.calls = []

        class Count:
            def get(inner, auth):
                self.calls.append(auth)
                return 23

        self.app.desktop_count = Count()
        (self.root / "codex.json").write_text(
            json.dumps({"subscriptions": [{
                "id": "codex-local", "measuredAt": int(time.time()),
                "windows": [{"label": "5h", "remaining": 50.0}],
            }]}), encoding="ascii")

    def send(self, path=PATH, method="GET", body=b"", scheme="https", **extra):
        env = {"wsgi.url_scheme": scheme, "PATH_INFO": path, "REQUEST_METHOD": method,
               "wsgi.input": io.BytesIO(body), "CONTENT_LENGTH": str(len(body)), **extra}
        response = []
        raw = b"".join(self.app(env, lambda status, values: response.extend([status, dict(values)])))
        return int(response[0][:3]), raw

    def signed_link(self, body, scheme="https"):
        headers = signed(self.phone, "/desktop/link", body, audience="seoul").headers
        env = {"HTTP_" + key.upper().replace("-", "_"): value for key, value in headers.items()
               if key.startswith("X-")}
        return self.send(LINK, "POST", body, scheme=scheme, **env)

    def link(self, payload=None, **kwargs):
        payload = payload if payload is not None else kwargs
        status, raw = self.signed_link(field(**payload))
        return status, json.loads(raw) if raw else None

    def pair(self, payload=None, raw_payload=None, **kwargs):
        payload = payload if payload is not None else kwargs
        body = raw_payload if raw_payload is not None else field(**payload)
        status, raw = self.send(PAIR, "POST", body)
        return status, json.loads(raw) if raw else None

    def issue(self, grants):
        status, reply = self.link(v=2, action="issue", grants=grants)
        self.assertEqual(200, status, reply)
        return reply["code"]

    def enroll(self, grants):
        code = self.issue(grants)
        status, reply = self.pair(v=2, code=code, grants=grants)
        self.assertEqual(200, status, reply)
        self.assertEqual(sorted(grants), reply["grants"])
        return reply["token"], reply["device"]

    def get(self, token):
        status, raw = self.send(HTTP_AUTHORIZATION="Bearer " + token)
        return status, json.loads(raw) if raw else None

    def rebind_same_phone(self):
        code = manage.pair(self.root, replace=True)
        request = signed(self.phone, "/device/activate", code.encode())
        self.assertTrue(self.app.phone["hub"].verify(request))

    def test_link_rebind_after_scope_rejects_old_v2_management(self):
        token, device = self.enroll(["monitor"])
        status, offer = self.link(v=2, action="issue", grants=["monitor"])
        self.assertEqual(200, status)
        ticket = offer["ticketId"]
        state = self.root / desktop_grants.FILE
        before = state.read_bytes()
        sync = desktop_music.sync_scope

        def rotate(*args, **kwargs):
            result = sync(*args, **kwargs)
            self.rebind_same_phone()  # Same key and address, different generation.
            return result

        for payload in (dict(action="issue", grants=[], booksOnly=True),
                        dict(action="cancel", ticketId=ticket),
                        dict(action="status"), dict(action="devices"),
                        dict(action="revoke", device=device)):
            with self.subTest(action=payload["action"]):
                with patch.object(desktop_music, "sync_scope", side_effect=rotate) as scope:
                    status, raw = self.signed_link(field(v=2, **payload))
                scope.assert_called_once()
                self.assertIn(status, (401, 403))
                self.assertFalse(raw)
                self.assertTrue(before == state.read_bytes())
                self.assertEqual([ticket], self.link(v=2, action="status")[1]["pendingIds"])

        self.assertEqual(200, self.get(token)[0])
        status, books = self.link(v=2, action="issue", grants=[], booksOnly=True)
        self.assertEqual(200, status)
        self.assertEqual(1, self.link(v=2, action="cancel", ticketId=books["ticketId"])[1]["cancelled"])
        self.assertEqual(200, self.pair(v=2, code=offer["code"], grants=["monitor"])[0])

    def test_link_revoke_after_verify_blocks_legacy_and_scope_side_effects(self):
        legacy = desktop.issue(self.root)
        self.assertEqual(200, self.link(action="issue")[0])
        self.set_netease(self.app.db, "a" * 32)
        self.issue(["netease"])
        self.set_netease(self.app.db, "b" * 32)
        files = (self.root / desktop.SECRET, self.root / desktop_grants.FILE)
        before = [path.read_bytes() for path in files]
        access = self.app.phone["seoul"]
        verify = access.verify

        def revoke(handler):
            self.assertTrue(verify(handler))
            manage.revoke(self.root)  # Policy disabled, old binding row still present.
            return True

        for payload in (dict(action="status"), dict(action="issue"), dict(action="cancel"),
                        dict(action="revoke"), dict(v=2, action="status")):
            with self.subTest(payload=payload):
                with patch.object(access, "verify", side_effect=revoke) as verified:
                    status, raw = self.signed_link(field(**payload))
                self.rebind_same_phone()
                verified.assert_called_once()
                self.assertIn(status, (401, 403))
                self.assertFalse(raw)
                self.assertTrue(before == [path.read_bytes() for path in files])

        self.assertTrue(self.link(action="status")[1]["enabled"])
        self.assertEqual(200, self.get(legacy)[0])
        # Only a current request may reconcile the changed scope.
        self.assertEqual([], self.link(v=2, action="status")[1]["pendingIds"])

    def test_link_requires_verified_generation_and_fingerprint(self):
        access = self.app.phone["seoul"]
        verify = access.verify

        def mismatch(handler):
            self.assertTrue(verify(handler))
            generation, _ = handler.verified_binding
            handler.verified_binding = (generation, "0" * 64) if present else None
            return True

        for present in (False, True):
            with self.subTest(present=present), patch.object(access, "verify", side_effect=mismatch):
                self.assertEqual((401, b""), self.signed_link(field(v=2, action="status")))

    def test_link_holds_binding_lock_during_actual_read_and_write(self):
        def check_locked(operation):
            def checked(*args, **kwargs):
                # A rotation uses this same transaction. No sleep or thread scheduling.
                with closing(sqlite3.connect(self.app.phone["seoul"].db, timeout=0)) as other:
                    with self.assertRaisesRegex(sqlite3.OperationalError, "locked"):
                        other.execute("BEGIN IMMEDIATE")
                return operation(*args, **kwargs)
            return checked

        for module, read, write, body in (
                (desktop, "_state", "_replace", field(action="issue")),
                (desktop_grants, "_read_state", "_write_state",
                 field(v=2, action="issue", grants=[], booksOnly=True))):
            with self.subTest(module=module.__name__), \
                    patch.object(module, read, side_effect=check_locked(getattr(module, read))) as reads, \
                    patch.object(module, write, side_effect=check_locked(getattr(module, write))) as writes:
                self.assertEqual(200, self.signed_link(body)[0])
                reads.assert_called_once()
                writes.assert_called_once()

    def test_shared_monitor_fixture_signed_phone_two_desktops_and_late_revoke(self):
        path = Path(__file__).resolve().parent / "qa/monitor-sample.fixture"
        fixture = json.loads(path.read_text(encoding="utf-8"))
        expected = fixture["desktop"]
        sample = fixture["phone"]["nodes"]["seoul"]
        self.app.reading = sample
        (self.root / "codex.json").write_text(json.dumps({"subscriptions": [fixture["quota"]]}))
        with patch("time.time", return_value=expected["generatedAt"]):
            windows, device = self.enroll(expected["grants"])
            mac, other = self.enroll(expected["grants"])
            old, _ = self.enroll(["monitor", "details"])
            auth = desktop.issue(self.root)
            status, state = self.link(v=2, action="status")
            self.assertEqual(200, status)
            self.assertEqual(["flow"], state["sampleSupported"])
            self.assertIn("nodes", state["unsupported"])
            self.assertEqual(["flow"], next(r for r in state["devices"]
                                             if r["device"] == device)["sampleGrants"])
            for token, key in ((windows, device), (mac, other)):
                self.assertEqual((200, dict(expected, device=key)), self.get(token))
            self.assertNotIn("traffic", self.get(old)[1]["nodes"][0])
            self.assertEqual(fixture["legacy"]["nodes"], self.get(auth)[1]["nodes"])
            headers = signed(self.phone, "/node", audience="seoul").headers
            status, raw = self.send("/pulse-edge/node", **{
                "HTTP_" + k.upper().replace("-", "_"): v for k, v in headers.items()
                if k.startswith("X-")})
            self.assertEqual(200, status)
            self.assertEqual(sample["traffic"], json.loads(raw)["traffic"])
            self.assertEqual(401, self.send("/pulse-edge/node", HTTP_AUTHORIZATION="Bearer " + mac)[0])

            def revoke_before_delivery(data, nodes, principal):
                project(data, nodes, principal)
                self.assertTrue(self.link(v=2, action="revoke", device=device)[1]["revoked"])

            project = desktop.include_monitor
            with patch.object(desktop, "include_monitor", side_effect=revoke_before_delivery):
                self.assertEqual((401, None), self.get(windows))
            self.assertEqual((401, None), self.get(windows))
            self.assertEqual((200, dict(expected, device=other)), self.get(mac))
            self.assertEqual(200, self.get(old)[0])
            self.assertEqual(200, self.get(auth)[0])

    def test_shared_nas_requires_its_own_device_grant_until_delivery(self):
        path = Path(__file__).resolve().parent / "qa/monitor-sample.fixture"
        nas = json.loads(path.read_text(encoding="utf-8"))["nas"]
        safe = gateway.gateway_status._status(json.dumps(dict(nas, private="omit")).encode())
        self.assertEqual(nas, json.loads(safe))
        allowed, device = self.enroll(["nas"])
        other, _ = self.enroll(["nas"])
        base, _ = self.enroll(["monitor", "details", "flow"])

        def read_nas(token):
            return self.send(PATH + "/insights/nas", HTTP_AUTHORIZATION="Bearer " + token)

        with patch.object(gateway.gateway_status, "read", return_value=safe) as source:
            self.assertEqual(403, read_nas(base)[0])
            source.assert_not_called()
            self.assertEqual((200, safe), read_nas(allowed))

        def revoke_before_delivery():
            self.assertTrue(self.link(v=2, action="revoke", device=device)[1]["revoked"])
            return safe

        with patch.object(gateway.gateway_status, "read", side_effect=revoke_before_delivery):
            self.assertEqual(401, read_nas(allowed)[0])
        with patch.object(gateway.gateway_status, "read", return_value=safe) as source:
            self.assertEqual(401, read_nas(allowed)[0])
            source.assert_not_called()
            self.assertEqual((200, safe), read_nas(other))

    def test_monitor_scopes_are_explicit_disjoint_and_bounded(self):
        for grants in (["flow"], ["flow", "flow", "monitor"], ["monitor", "nodes"]):
            self.assertEqual(400, self.link(v=2, action="issue", grants=grants)[0])
        code = self.issue(["monitor"])
        self.assertEqual(403, self.pair(v=2, code=code, grants=["monitor", "flow"])[0])
        self.assertEqual(200, self.pair(v=2, code=code, grants=["monitor"])[0])
        self.enroll(list(desktop_grants.SUPPORTED))
        now = int(time.time())
        self.app.reading = dict(seen=now, cpu=0, memory=0, disk=5, services=["private"],
                                traffic=dict(rxBytes=0, txBytes=True, rxToday=1, since=now-3,
                                             txToday=0, secret="discard"))
        token, _ = self.enroll(["flow", "monitor"])
        report = self.get(token)[1]
        self.assertNotIn("subscriptions", report)
        row = report["nodes"][0]
        self.assertEqual({"rxBytes": 0}, row["traffic"])
        self.assertNotIn("disk", row)
        self.assertNotIn("services", row)
        for key in ("QUERY_STRING", "HTTP_TRANSFER_ENCODING"):
            self.assertEqual(400, self.send(HTTP_AUTHORIZATION="Bearer " + token, **{key: "x"})[0])
        self.assertEqual(403, self.send(PATH + "/insights/summary",
                                       HTTP_AUTHORIZATION="Bearer " + token)[0])
        for delta, fields, state in ((35, {"cpu": 0}, "valid"), (36, {"cpu": 1}, "stale"),
                                     (1, {"load": 0.7}, "missing"), (-10, {"cpu": 1}, "missing"),
                                     (2, {"cpu": 1, "online": False}, "offline")):
            with patch("time.time", return_value=now):
                self.app.reading = dict(fields, seen=now-delta)
                row = self.get(token)[1]["nodes"][0]
                self.assertEqual(state, row["status"])
                self.assertEqual(state == "valid", row["online"])
                if "load" in fields:
                    self.assertNotIn("cpuPercent", row)

    def test_collector_counters_require_opt_in_and_use_measured_bytes(self):
        import sampler
        fake = SimpleNamespace(
            net_io_counters=lambda: SimpleNamespace(bytes_recv=4096, bytes_sent=0),
            cpu_percent=lambda interval: 0, cpu_count=lambda: 4, boot_time=lambda: 1000,
            virtual_memory=lambda: SimpleNamespace(percent=37.5, total=16 * 2**30),
            disk_usage=lambda path: SimpleNamespace(used=32 * 2**30, total=128 * 2**30))
        with patch.object(sampler, "psutil", fake), patch.object(sampler, "Path") as path:
            path.home.return_value.anchor = "/"
            for setting in ("", "0", "1"):
                with patch.dict(os.environ, LITZ_MONITOR_COUNTERS=setting):
                    sample = next(sampler.samples())
                self.assertEqual(0, sample["rx"])
                if setting == "1":
                    self.assertEqual((4096, 0), (sample["rx_bytes"], sample["tx_bytes"]))
                else:
                    self.assertNotIn("rx_bytes", sample)
                    self.assertNotIn("tx_bytes", sample)

    def test_observed_traffic_never_integrates_rates_or_spans_counter_resets(self):
        from test_gateway import SAMPLE
        start = 1735660800
        def collect(offset, rx, tx, previous=None, uptime=350):
            return self.app.db.telemetry(dict(SAMPLE, rx_bytes=rx, tx_bytes=tx, uptime=uptime,
                                              traffic={"rxToday": 999}), previous, start + offset)
        first = collect(1, 100, 100)
        self.assertNotIn("rxToday", json.loads(first)["traffic"])
        second = collect(11, 200, 100, first)
        third = collect(21, 205, 101, second)
        self.assertEqual(dict(rxBytes=205, txBytes=101, since=start+1, rxToday=105, txToday=1),
                         json.loads(third)["traffic"])
        for after in (collect(31, 100, 102, third), collect(31, 300, 102, third, 1),
                      collect(86400, 305, 103, third), collect(11, 205, 101, third)):
            self.assertNotIn("rxToday", json.loads(after)["traffic"])
        for bad in (None, True, -1, 3.5, 2**63):
            self.assertNotIn("traffic", json.loads(collect(1, bad, 100)))
        for bad in (None, [], {"since": "bad"}, dict(json.loads(third)["traffic"], rxToday=-1)):
            previous = json.dumps(dict(json.loads(third), traffic=bad))
            self.assertNotIn("rxToday", json.loads(collect(31, 250, 101, previous))["traffic"])
        self.assertNotIn("traffic", json.loads(self.app.db.telemetry(SAMPLE, third, start + 40)))
        self.assertEqual({"rxBytes": 205, "txBytes": 101},
                         desktop.traffic_fields(json.loads(third)["traffic"], start+21, start+86400))

    def test_extended_desktop_reads_are_separate_scoped_and_revocable(self):
        self.app.reading = dict(cpu=17, memory=45, disk=33, cores=8, memory_gb=12,
                                seen=int(time.time()), private="not-for-projection")
        base, _ = self.enroll(["monitor"])
        self.assertNotIn("disk", self.get(base)[1]["nodes"][0])
        full, device = self.enroll(["monitor", "details", "ops"])
        status, listing = self.link(v=2, action="status")
        self.assertEqual(200, status)
        self.assertNotIn("details", listing["supported"])
        self.assertIn("ops", listing["extraSupported"])
        row = next(d for d in listing["devices"] if d["device"] == device)
        self.assertEqual(["monitor"], row["grants"])
        self.assertEqual(["details", "ops"], row["extraGrants"])
        node = self.get(full)[1]["nodes"][0]
        self.assertEqual(33, node["disk"])
        self.assertNotIn("private", node)
        self.assertEqual(400, self.link(v=2, action="issue", grants=["processes"])[0])
        def read(token, path="summary", **kw):
            return self.send(PATH + "/insights/" + path, HTTP_AUTHORIZATION="Bearer " + token, **kw)[0]
        self.assertEqual(403, read(base))
        self.assertEqual(403, read(full, "nas"))
        self.assertEqual(403, read(full, "processes/seoul"))
        self.assertEqual(401, read(full, scheme="http"))
        self.assertEqual(405, read(full, method="POST"))
        with patch.object(gateway.ops.Ops, "enabled", return_value=True), patch.object(
                self.app.ops, "summary", return_value={"v": 1}), patch.object(
                self.app.ops, "history", return_value={}), patch.object(
                self.app.ops, "events", return_value={}):
            self.assertEqual(200, read(full))
            self.assertEqual(200, read(full, "history/nas"))
            self.assertEqual(200, read(full, "events/0"))
            for path in ("report", "history/unknown", "events/-1", "events/9223372036854775808"):
                self.assertEqual(404, read(full, path))
            self.assertEqual(200, self.link(v=2, action="revoke", device=device)[0])
            self.assertEqual(401, read(full))
        extra, _ = self.enroll(["monitor", "processes", "nas"])
        with patch.object(self.app.db, "phone", return_value={"waiting": True}) as phone, patch.object(
                gateway.gateway_status, "read", return_value=b"{}"):
            self.assertEqual(200, read(extra, "processes/seoul"))
            phone.assert_called_once_with("/processes/seoul")
            self.assertEqual(200, read(extra, "nas"))
            self.assertEqual(403, read(extra))

    def test_matrix_filters_each_read_only_project(self):
        desktop_grants.sync_netease_scope(self.root, "a" * 32)
        windows, win_dev = self.enroll(["monitor", "usage"])
        mac, mac_dev = self.enroll(["unread", "netease"])
        guest, guest_dev = self.enroll([])
        legacy = desktop.issue(self.root)

        status, data = self.get(windows)
        self.assertEqual(200, status)
        self.assertEqual(["monitor", "usage"], data["grants"])
        self.assertIn("nodes", data)
        self.assertIn("subscriptions", data)
        self.assertNotIn("rssUnread", data)
        self.assertNotIn("netease", data)

        self.assertEqual(0, len(self.calls))
        status, data = self.get(mac)
        self.assertEqual(200, status)
        self.assertEqual(["netease", "unread"], sorted(data["grants"]))
        self.assertEqual(23, data["rssUnread"])
        self.assertNotIn("nodes", data)
        self.assertNotIn("subscriptions", data)
        self.assertEqual(1, len(self.calls))

        status, data = self.get(guest)
        self.assertEqual(200, status)
        self.assertTrue({"version", "generatedAt", "device", "grants"} <= set(data))
        self.assertFalse({"nodes", "subscriptions", "rssUnread"} & set(data))
        self.assertEqual([], data["grants"])
        status, raw = self.send(NETEASE, "POST", field(op="lists"),
                                HTTP_AUTHORIZATION="Bearer " + guest)
        self.assertEqual(403, status)

        status, data = self.get(legacy)
        self.assertEqual(200, status)
        self.assertEqual({"version", "generatedAt", "nodes", "subscriptions", "rssUnread"}, set(data))
        self.assertNotIn("grants", data)
        self.assertNotIn("device", data)

        # NetEase is a separate grant from the monitoring snapshot.
        owner = SimpleNamespace(
            engine=SimpleNamespace(limit=threading.Semaphore(1), start=lambda: None),
            personal=SimpleNamespace(session_lock=threading.Lock(), cards=lambda _: []),
        )
        with patch.object(desktop_music, "_bound_scope", return_value="a" * 32):
            status, data = desktop_music.handle(self.root, owner, "Bearer " + mac, b'{"op":"lists"}')
            self.assertEqual(200, status)
            self.assertEqual([], data["items"])
            status, data = desktop_music.handle(
                self.root, owner, "Bearer " + windows, b'{"op":"lists"}')
            self.assertEqual(403, status)
            status, data = desktop_music.handle(
                self.root, owner, "Bearer " + mac, b'{"op":"lists"}')
            self.assertEqual(200, status)
        # The list action for the phone reads all three device rows including
        # the legacy binding as an explicit synthetic id.
        status, listed = self.link(v=2, action="devices")
        self.assertEqual(200, status)
        by_device = {row["device"]: row for row in listed["devices"]}
        self.assertEqual(["monitor", "usage"], by_device[win_dev]["grants"])
        self.assertEqual(["netease", "unread"], by_device[mac_dev]["grants"])
        self.assertEqual([], by_device[guest_dev]["grants"])
        self.assertEqual(["monitor", "unread", "usage"], by_device["legacy"]["grants"])
        self.assertTrue(by_device["legacy"]["legacy"])

    def test_revoke_one_device_leaves_other_two_and_phone_intact(self):
        windows, win_dev = self.enroll(["monitor", "usage"])
        mac, mac_dev = self.enroll(["monitor", "usage", "unread"])
        legacy = desktop.issue(self.root)

        status, reply = self.link(v=2, action="revoke", device=win_dev)
        self.assertEqual(200, status)
        self.assertEqual({"v": 2, "device": win_dev, "revoked": True}, reply)
        self.assertEqual(401, self.send(HTTP_AUTHORIZATION="Bearer " + windows)[0])
        status, data = self.get(mac)
        self.assertEqual(200, status)
        self.assertIn("nodes", data)
        self.assertEqual(23, data["rssUnread"])
        self.assertEqual(200, self.get(legacy)[0])
        status, listed = self.link(v=2, action="devices")
        self.assertNotIn(win_dev, {row["device"] for row in listed["devices"]})
        self.assertIn(mac_dev, {row["device"] for row in listed["devices"]})
        # Idempotent second revoke and phone remains able to manage.
        status, reply = self.link(v=2, action="revoke", device=win_dev)
        self.assertEqual((200, {"v": 2, "device": win_dev, "revoked": False}), (status, reply))
        self.assertEqual(200, self.link(v=2, action="status")[0])
        status, old = self.signed_link(field(action="status"))
        self.assertEqual(200, status)

    def test_old_protocol_and_new_protocol_never_silently_cross(self):
        # Legacy phone issue -> legacy pair returns only {"token"} and old
        # snapshot; new v2 pair cannot redeem that old code.
        status, old_code = self.signed_link(field(action="issue"))
        self.assertEqual(200, status)
        old_code = json.loads(old_code)["code"]
        status, body = self.pair({"v": 2, "code": old_code, "grants": ["monitor"]})
        self.assertEqual(401, status)
        status, raw = self.send(PAIR, "POST", field(code=old_code))
        self.assertEqual(200, status)
        self.assertEqual({"token"}, set(json.loads(raw)))
        legacy = json.loads(raw)["token"]
        self.assertEqual({"version", "generatedAt", "nodes", "subscriptions", "rssUnread"},
                         set(self.get(legacy)[1]))

        # New v2 code cannot be redeemed by the old protocol body.
        code = self.issue(["monitor"])
        self.assertEqual(401, self.pair({"code": code})[0])
        status, reply = self.pair({"v": 2, "code": code, "grants": ["monitor"]})
        self.assertEqual(200, status)
        new_token = reply["token"]
        self.assertEqual(200, self.get(new_token)[0])

        # Invalid and unsupported capability requests fail explicitly.
        for payload in (
            {"v": 2, "action": "issue"},
            {"v": 2, "action": "issue", "grants": ["unknown"]},
            {"v": 2, "action": "issue", "grants": ["nodes"]},
            {"v": 2, "action": "issue", "grants": ["ledger"]},
            {"v": 2, "action": "issue", "grants": ["remote"]},
            {"v": 2, "action": "issue", "grants": ["original"]},
            {"v": 2, "action": "issue", "grants": ["books"]},
            {"v": 2, "action": "issue", "grants": ["monitor", "monitor"]},
            {"v": 2, "action": "revoke"},
            {"action": "issue", "grants": ["monitor"]},
        ):
            status, reply = self.link(payload)
            self.assertEqual(400, status, payload)
        status, reply = self.link(v=2, action="issue", grants=["nodes"])
        self.assertIn("nodes", reply["unsupported"])
        code = self.issue(["monitor"])
        for payload in (
            {"v": 2, "code": code},
            {"v": 2, "code": code, "grants": ["monitor", "extra"]},
            {"v": 2, "code": code, "grants": ["monitor"], "x": 1},
            {"code": code, "grants": ["monitor"]},
        ):
            self.assertEqual(400, self.pair(payload)[0], payload)
        self.assertEqual(403, self.pair({"v": 2, "code": code, "grants": ["usage"]})[0])
        self.assertEqual(200, self.pair({"v": 2, "code": code, "grants": ["monitor"]})[0])
        self.assertEqual(401, self.pair({"v": 2, "code": code, "grants": ["monitor"]})[0])
        # Old global revoke stays fail-safe for v2 devices too.
        code = self.issue(["monitor"])
        status, reply = self.pair({"v": 2, "code": code, "grants": ["monitor"]})
        newer = reply["token"]
        self.assertEqual(200, self.link(v=2, action="status")[0])
        status, raw = self.signed_link(field(action="revoke"))
        self.assertEqual(200, status)
        self.assertEqual(401, self.send(HTTP_AUTHORIZATION="Bearer " + newer)[0])
        self.assertEqual(401, self.send(HTTP_AUTHORIZATION="Bearer " + legacy)[0])

    def test_address_only_and_revoked_and_unread_service_failures_are_closed(self):
        self.assertEqual(401, self.send()[0])
        token, device = self.enroll(["unread"])
        # Revocation during the optional RSS request fails the whole snapshot.
        original = self.app.desktop_count

        class Revoking:
            def get(inner, auth):
                desktop_grants.handle_link(
                    self.root, field(v=2, action="revoke", device=device))
                return 5

        self.app.desktop_count = Revoking()
        self.assertEqual(401, self.send(HTTP_AUTHORIZATION="Bearer " + token)[0])
        self.app.desktop_count = original

        # A stale new-device store fails closed instead of falling back to a
        # legacy account.
        legacy = desktop.issue(self.root)
        (self.root / desktop_grants.FILE).write_bytes(b"broken")
        self.assertEqual(401, self.send(HTTP_AUTHORIZATION="Bearer " + legacy)[0])

    def test_admin_netease_off_blocks_v2_invites_and_does_not_revive_grants(self):
        desktop_grants.sync_netease_scope(self.root, "a" * 32)
        device, device_id = self.enroll(["monitor", "netease"])
        other, other_id = self.enroll(["monitor", "unread"])
        pending_netease = self.issue(["netease", "monitor"])
        pending_other = self.issue(["monitor"])
        owner = SimpleNamespace(
            engine=SimpleNamespace(limit=threading.Semaphore(1), start=lambda: None),
            personal=SimpleNamespace(session_lock=threading.Lock(), cards=lambda _: []),
        )
        with patch.object(desktop_music, "_bound_scope", return_value="a" * 32):
            self.assertEqual(200, desktop_music.handle(
                self.root, owner, "Bearer " + device, b'{"op":"lists"}')[0])
            # Administrator explicitly disables the old NetEase grant.
            desktop_music.disable(self.root)
            self.assertEqual(403, desktop_music.handle(
                self.root, owner, "Bearer " + device, b'{"op":"lists"}')[0])
        status, data = self.get(device)
        self.assertEqual(200, status)
        self.assertEqual(["monitor"], data["grants"])
        self.assertIn("nodes", data)
        status, data = self.get(other)
        self.assertEqual(200, status)
        self.assertEqual(["monitor", "unread"], data["grants"])
        self.assertEqual(23, data["rssUnread"])
        # Pending invite containing netease is invalidated; an unrelated one
        # remains usable, and netease cannot be newly issued while disabled.
        self.assertNotEqual(200, self.pair(
            {"v": 2, "code": pending_netease, "grants": ["monitor"]})[0])
        self.assertEqual(403, self.link(v=2, action="issue", grants=["netease"])[0])
        status, reply = self.pair({"v": 2, "code": pending_other, "grants": ["monitor"]})
        self.assertEqual(200, status)
        self.assertEqual(["monitor"], reply["grants"])
        # Re-enabling only affects future explicit grants (even with no legacy
        # token present); stripped device stays stripped and old invite is dead.
        with patch.object(desktop_music, "_bound_scope", return_value="a" * 32):
            desktop_music.allow(self.root, owner)
        status, data = self.get(device)
        self.assertEqual(["monitor"], data["grants"])
        with patch.object(desktop_music, "_bound_scope", return_value="a" * 32):
            self.assertEqual(403, desktop_music.handle(
                self.root, owner, "Bearer " + device, b'{"op":"lists"}')[0])
        self.assertNotEqual(200, self.pair(
            {"v": 2, "code": pending_netease, "grants": ["netease", "monitor"]})[0])
        code = self.issue(["netease"])
        status, reply = self.pair({"v": 2, "code": code, "grants": ["netease"]})
        self.assertEqual(200, status)
        with patch.object(desktop_music, "_bound_scope", return_value="a" * 32):
            self.assertEqual(200, desktop_music.handle(
                self.root, owner, "Bearer " + reply["token"], b'{"op":"lists"}')[0])
        self.assertEqual(200, self.get(other)[0])
        self.assertNotEqual(device_id, other_id)


    def test_pending_invite_cap_32_releases_and_reloads(self):
        token, _ = self.enroll(["monitor"])
        codes = [self.issue([]) for _ in range(32)]
        path = self.root / desktop_grants.FILE
        before = path.read_bytes()
        status, reply = self.link(v=2, action="issue", grants=[])
        self.assertEqual((400, {"v": 2, "error": "capacity"}), (status, reply))
        self.assertNotIn("code", reply)
        self.assertNotIn("token", reply)
        self.assertEqual(before, path.read_bytes())
        self.assertEqual(200, self.get(token)[0])
        status, summary = self.link(v=2, action="status")
        self.assertEqual((200, 32), (status, summary["pending"]))
        # Reload the state with a fresh gateway and redeem a previously issued code.
        self.app = gateway.Gateway(self.root, monitor=False)
        status, paired = self.pair(v=2, code=codes[-1], grants=[])
        self.assertEqual((200, []), (status, paired["grants"]))
        self.assertEqual(200, self.get(token)[0])
        # Pairing frees one slot, so exactly one new invitation fits.
        self.issue([])
        at_cap = path.read_bytes()
        self.assertEqual((400, {"v": 2, "error": "capacity"}),
                         self.link(v=2, action="issue", grants=[]))
        self.assertEqual(at_cap, path.read_bytes())
        # The untouched legacy endpoint still issues its own single code.
        status, raw = self.signed_link(field(action="issue"))
        self.assertEqual(200, status)
        self.assertIn("code", json.loads(raw))

    def test_valid_devices_and_pending_invites_share_independent_caps(self):
        tokens = [self.enroll([])[0] for _ in range(16)]
        codes = [self.issue([]) for _ in range(32)]
        path = self.root / desktop_grants.FILE
        before = path.read_bytes()
        self.assertEqual((400, {"v": 2, "error": "capacity"}),
                         self.link(v=2, action="issue", grants=[]))
        self.assertEqual(before, path.read_bytes())
        self.app = gateway.Gateway(self.root, monitor=False)
        self.assertEqual(200, self.get(tokens[0])[0])
        self.assertEqual(200, self.get(tokens[-1])[0])
        status, summary = self.link(v=2, action="status")
        self.assertEqual((200, 16, 32), (status, len(summary["devices"]), summary["pending"]))
        # Full paired capacity keeps existing 409 error semantics and leaves
        # every pending invitation untouched.
        before = path.read_bytes()
        self.assertEqual((409, {"v": 2, "error": "capacity"}),
                         self.pair(v=2, code=codes[0], grants=[]))
        self.assertEqual(before, path.read_bytes())
        self.assertEqual(200, self.get(tokens[-1])[0])

    def test_expired_and_cancelled_invites_release_pending_slots(self):
        def issue():
            return desktop_grants.handle_link(
                self.root, field(v=2, action="issue", grants=[]))

        with patch.object(desktop_grants.time, "time", return_value=1000):
            status, first = issue()
            self.assertEqual(200, status)
        with patch.object(desktop_grants.time, "time", return_value=1001):
            for _ in range(31):
                self.assertEqual(200, issue()[0])
            self.assertEqual((400, {"v": 2, "error": "capacity"}), issue())
        # At t=1900 first (expires 1900) is pruned; the other 31 expire at 1901.
        with patch.object(desktop_grants.time, "time", return_value=1900):
            self.assertEqual(200, issue()[0])
            self.assertEqual((401, None), desktop_grants.handle_pair(
                self.root, field(v=2, code=first["code"], grants=[])))
            status, cancelled = desktop_grants.handle_link(
                self.root, field(v=2, action="cancel"))
            self.assertEqual((200, 32), (status, cancelled["cancelled"]))
            self.assertEqual(200, issue()[0])

    def test_concurrent_issue_takes_only_the_last_pending_slot(self):
        token, _ = self.enroll(["monitor"])
        for _ in range(31):
            self.issue([])

        def issue_once(_):
            return desktop_grants.handle_link(
                self.root, field(v=2, action="issue", grants=[]))

        with ThreadPoolExecutor(max_workers=8) as pool:
            results = list(pool.map(issue_once, range(8)))
        statuses = [status for status, _ in results]
        self.assertEqual(1, statuses.count(200))
        self.assertEqual(7, statuses.count(400))
        for status, reply in results:
            if status == 400:
                self.assertEqual({"v": 2, "error": "capacity"}, reply)
        state = desktop_grants._read_state(self.root)
        self.assertEqual(32, len(state["pending"]))
        self.assertEqual(1, len(state["devices"]))
        self.assertEqual(200, self.get(token)[0])
        self.assertEqual(32, self.link(v=2, action="status")[1]["pending"])

    def test_legacy_over_limit_pending_state_is_preserved(self):
        token, _ = self.enroll(["monitor"])
        codes = [self.issue([]) for _ in range(32)]
        state = desktop_grants._read_state(self.root)
        for index in range(16):
            state["pending"][f"{index:064x}"] = {
                "grants": [], "expires": int(time.time()) + 3600}
        desktop_grants._write_state(self.root, state)
        path = self.root / desktop_grants.FILE
        self.assertEqual(48, len(desktop_grants._read_state(self.root)["pending"]))
        before = path.read_bytes()
        status, summary = self.link(v=2, action="status")
        self.assertEqual((200, 48), (status, summary["pending"]))
        self.assertEqual(before, path.read_bytes())
        self.assertEqual((400, {"v": 2, "error": "capacity"}),
                         self.link(v=2, action="issue", grants=[]))
        self.assertEqual(before, path.read_bytes())
        self.assertEqual(200, self.get(token)[0])
        # Existing invitations remain redeemable after reload; consuming one
        # preserves the remaining legacy overflow rather than dropping data.
        self.app = gateway.Gateway(self.root, monitor=False)
        status, paired = self.pair(v=2, code=codes[0], grants=[])
        self.assertEqual((200, []), (status, paired["grants"]))
        self.assertEqual(47, len(desktop_grants._read_state(self.root)["pending"]))
        after = path.read_bytes()
        self.assertEqual((400, {"v": 2, "error": "capacity"}),
                         self.link(v=2, action="issue", grants=[]))
        self.assertEqual(after, path.read_bytes())
        self.assertEqual(200, self.get(token)[0])


    def music_owner(self, library, cards, songs):
        return SimpleNamespace(
            connect=library.connect,
            engine=SimpleNamespace(
                limit=threading.Semaphore(1), start=lambda: None,
                query=lambda action, params: list(songs)),
            personal=SimpleNamespace(
                session_lock=library.personal.session_lock,
                cards=lambda _owner: list(cards), MAX=3000),
        )

    @staticmethod
    def set_netease(library, scope, bound="1"):
        with library.connect() as conn:
            conn.execute("INSERT OR REPLACE INTO options VALUES('netease_bound',?)", (bound,))
            conn.execute("INSERT OR REPLACE INTO options VALUES('netease_scope',?)", (scope,))

    def test_v2_ticket_contract_multi_code_replace_precise_cancel_and_old_state(self):
        first_status, first = self.link(v=2, action="issue", grants=["monitor"])
        self.assertEqual(200, first_status)
        self.assertRegex(first["ticketId"], "^[0-9a-f]{32}$")
        self.assertNotIn(first["ticketId"],
                         hashlib.sha256(first["code"].encode()).hexdigest())
        second_status, second = self.link(v=2, action="issue", grants=["usage"])
        self.assertEqual(200, second_status)
        self.assertNotEqual(first["ticketId"], second["ticketId"])
        summary = self.link(v=2, action="status")[1]
        self.assertEqual(2, summary["pending"])
        self.assertEqual(sorted([first["ticketId"], second["ticketId"]]),
                         summary["pendingIds"])
        # Replace exactly one valid ticket atomically; old code/ticket die.
        status, replaced = self.link(
            v=2, action="issue", grants=["unread"], replaceId=first["ticketId"])
        self.assertEqual(200, status)
        self.assertNotIn(replaced["ticketId"], (first["ticketId"], second["ticketId"]))
        self.assertEqual((401, None), self.pair(
            v=2, code=first["code"], grants=["monitor"]))
        summary = self.link(v=2, action="status")[1]
        self.assertEqual(2, summary["pending"])
        self.assertEqual(sorted([replaced["ticketId"], second["ticketId"]]),
                         summary["pendingIds"])
        path = self.root / desktop_grants.FILE
        before = path.read_bytes()
        status, reply = self.link(
            v=2, action="issue", grants=["monitor"], replaceId=first["ticketId"])
        self.assertEqual((409, {"v": 2, "error": "not_found"}), (status, reply))
        self.assertEqual(before, path.read_bytes())
        # Strict field and id validation preserves existing 400 semantics.
        for payload in (
            {"v": 2, "action": "issue", "grants": [], "replaceId": "A" * 32},
            {"v": 2, "action": "issue", "grants": [], "replaceId": "a" * 31},
            {"v": 2, "action": "issue", "grants": [], "replaceId": 1},
            {"v": 2, "action": "issue", "grants": [], "replaceId": "a" * 32,
             "extra": True},
            {"v": 2, "action": "cancel", "ticketId": "A" * 32},
            {"v": 2, "action": "cancel", "ticketId": "a" * 31},
            {"v": 2, "action": "cancel", "ticketId": 1},
            {"v": 2, "action": "cancel", "ticketId": "a" * 32, "extra": True},
        ):
            self.assertEqual(400, self.link(payload)[0], payload)
        # Precise cancel removes only that ticket; unknown id is an idempotent 0.
        status, cancelled = self.link(
            v=2, action="cancel", ticketId=replaced["ticketId"])
        self.assertEqual((200, 1), (status, cancelled["cancelled"]))
        self.assertEqual((401, None), self.pair(
            v=2, code=replaced["code"], grants=["unread"]))
        status, cancelled = self.link(
            v=2, action="cancel", ticketId="f" * 32)
        self.assertEqual((200, 0), (status, cancelled["cancelled"]))
        summary = self.link(v=2, action="status")[1]
        self.assertEqual((1, [second["ticketId"]]),
                         (summary["pending"], summary["pendingIds"]))
        status, cancelled = self.link(v=2, action="cancel")
        self.assertEqual((200, 1), (status, cancelled["cancelled"]))
        self.assertEqual((401, None), self.pair(
            v=2, code=second["code"], grants=["usage"]))
        self.assertEqual((0, []), (lambda s: (s["pending"], s["pendingIds"]))(
            self.link(v=2, action="status")[1]))
        # Old tickets without ticketId stay redeemable, count in pending, and
        # never appear in pendingIds or get removed by precise cancel.
        now = int(time.time())
        old_codes = ["A" * 20, "B" * 20]
        state = desktop_grants._read_state(self.root)
        for code in old_codes:
            state["pending"][desktop_grants._digest(code)] = {
                "grants": ["monitor"], "expires": now + 900}
        desktop_grants._write_state(self.root, state)
        fresh = self.issue(["unread"])
        fresh_id = self.link(v=2, action="status")[1]["pendingIds"][0]
        summary = self.link(v=2, action="status")[1]
        self.assertEqual((3, [fresh_id]), (summary["pending"], summary["pendingIds"]))
        self.assertEqual(200, self.pair(
            v=2, code=old_codes[0], grants=["monitor"])[0])
        status, cancelled = self.link(v=2, action="cancel", ticketId=fresh_id)
        self.assertEqual((200, 1), (status, cancelled["cancelled"]))
        self.assertEqual(200, self.pair(
            v=2, code=old_codes[1], grants=["monitor"])[0])
        self.assertEqual(0, self.link(v=2, action="status")[1]["pending"])

    def test_replace_at_pending_cap_is_atomic_and_concurrent_safe(self):
        issued = []
        for _ in range(32):
            status, reply = self.link(v=2, action="issue", grants=[])
            self.assertEqual(200, status)
            issued.append(reply)
        target = issued[0]
        status, replaced = self.link(
            v=2, action="issue", grants=["monitor"], replaceId=target["ticketId"])
        self.assertEqual(200, status)
        self.assertEqual(32, self.link(v=2, action="status")[1]["pending"])
        self.assertEqual((401, None), self.pair(
            v=2, code=target["code"], grants=[]))
        before = (self.root / desktop_grants.FILE).read_bytes()
        self.assertEqual((400, {"v": 2, "error": "capacity"}),
                         self.link(v=2, action="issue", grants=[]))
        self.assertEqual(before, (self.root / desktop_grants.FILE).read_bytes())

        def replace_once(_):
            return desktop_grants.handle_link(self.root, field(
                v=2, action="issue", grants=["usage"],
                replaceId=replaced["ticketId"]))

        with ThreadPoolExecutor(max_workers=2) as pool:
            outcomes = list(pool.map(replace_once, range(2)))
        self.assertEqual([200, 409], sorted(status for status, _ in outcomes))
        loser = next(reply for status, reply in outcomes if status == 409)
        self.assertEqual({"v": 2, "error": "not_found"}, loser)
        summary = self.link(v=2, action="status")[1]
        self.assertEqual(32, summary["pending"])
        self.assertNotIn(replaced["ticketId"], summary["pendingIds"])
        self.assertEqual(32, len(summary["pendingIds"]))

    def desktop_catalog(self):
        from unittest.mock import Mock
        library = self.app.db
        scope = "a" * 32
        self.set_netease(library, scope)
        desktop_music.allow(self.root, library)
        token, device = self.enroll(["netease"])
        song = dict(key="8" * 24, id="42", name="Fixture", album="Sample", duration=90,
                    source="qq", kind="song", artist="Group", extra=dict(priv="private"))
        library.engine.query = Mock(return_value=[song, dict(song, source="netease", key="9" * 24)])
        library.preview_item = Mock()

        def request(action, expected=200, who=token, **fields):
            payload = dict(scope=scope)
            if action in ("play", "words"):
                payload.update(op=action, catalog=True)
            else:
                payload.update(op="lookup", action=action)
            if action == "search":
                payload.update(q="Fixture", source="qq")
            payload.update(fields)
            status, raw = self.send(NETEASE, "POST", field(**payload), HTTP_AUTHORIZATION="Bearer " + who)
            self.assertEqual(expected, status, action)
            if status == 409:
                self.assertEqual(b"", raw)
            if status == 200:
                self.assertNotIn(b"private", raw)
                return raw if action == "play" else json.loads(raw)

        return library, request, device, song

    def test_desktop_catalog_selection_and_playback_are_scoped_and_transient(self):
        from email.message import Message
        import desktop_catalog
        library, request, device, song = self.desktop_catalog()
        other, _ = self.enroll(["netease"])
        request("search", 403)
        desktop_catalog.allow(self.root, library, device)
        request("search", 403, who=other)
        request("search", 400, source="unknown")
        request("search", 400, q="https://example.invalid")
        request("search", 400, path="untrusted")
        library.engine.query.assert_not_called()
        found = request("search")
        self.assertFalse(found["playable"])
        self.assertEqual([song["key"]], [s["key"] for s in found["items"]])
        library.engine.query.assert_called_once_with("search", dict(q="Fixture", type="song", sources=["qq"]))
        selection = dict(key=found["key"], track=song["key"])
        request("play", 403, **selection)
        request("status", 403, **selection)
        desktop_music.allow_playback(self.root, library, device)
        request("play", 403, who=other, **selection)
        request("play", 409, key=found["key"], track="9" * 24)
        request("play", 400, url="unexpected", **selection)
        library.preview_item.assert_not_called()
        feed = io.BytesIO(bytes(16))
        feed.headers = Message()
        feed.headers["Content-Type"] = "audio/wav"
        feed.headers["Content-Length"] = "16"
        library.preview_item.return_value = feed
        self.assertEqual(bytes(16), request("play", **selection))
        self.assertTrue(feed.closed)
        self.assertEqual("qq", library.preview_item.call_args[0][0]["source"])
        with library.connect() as c:
            self.assertEqual((0, 0), tuple(c.execute(
                "SELECT (SELECT COUNT(*) FROM tracks), (SELECT COUNT(*) FROM jobs)").fetchone()))
        with patch.object(desktop_catalog.time, "monotonic", return_value=time.monotonic() + 2000):
            request("words", 409, **selection)
        def revoke(*args):
            desktop_catalog.disable(self.root)
            return [song]
        library.engine.query.side_effect = revoke
        request("search", 403)
        library.engine.query.side_effect = None
        desktop_catalog.allow(self.root, library, device)
        self.assertTrue(request("search")["playable"])
        desktop_music.disable(self.root)
        request("search", 403)

    def test_desktop_catalog_requires_confirmation_for_current_nas_and_deduplicates(self):
        import desktop_catalog
        library, request, device, song = self.desktop_catalog()
        desktop_catalog.allow(self.root, library, device)

        def join():
            receiver = library.pair(dict(kind="nas", name="Fixture"))
            reply = library.worker("/agent/join", "", field(kind="nas", code=receiver["code"]))
            desktop_music.allow_nas(self.root, library, device)
            return receiver["id"], "Bearer " + reply["token"]

        first, _ = join()
        selected = dict(key=request("search")["key"], track=song["key"])
        initial = request("status", **selected)
        self.assertEqual("new", initial["state"])
        request("queue", 400, **selected)
        request("queue", 409, proof="0" * 32, **selected)
        library.manage("remove", dict(id=first))
        _, receiver = join()
        request("queue", 409, proof=initial["proof"], **selected)
        with library.connect() as c:
            self.assertEqual(0, c.execute("SELECT COUNT(*) FROM tracks").fetchone()[0])
        proof = request("status", **selected)["proof"]
        for _ in range(2):
            self.assertEqual("waiting", request("queue", proof=proof, **selected)["state"])
        with library.connect() as c:
            self.assertEqual([(song["key"], "auto")], [tuple(row) for row in c.execute(
                "SELECT track,quality FROM jobs")])
        claim = library.worker("/agent/claim", receiver, field())
        self.assertEqual("working", request("status", **selected)["state"])
        self.assertTrue(claim.get("job"))
        with library.connect() as c:
            c.execute("UPDATE jobs SET state='failed', lease=NULL")
        retry = request("status", **selected)
        self.assertTrue(retry["proof"])
        request("queue", 409, proof=proof, **selected)
        self.assertEqual("waiting", request("queue", proof=retry["proof"], **selected)["state"])
        desktop_music.disable_nas(self.root)
        request("status", 403, **selected)
        desktop_catalog.allow(self.root, library, device)
        request("play", 409, **selected)
        self.set_netease(library, "d" * 32)
        request("search", 409)

    def failed_catalog_job(self):
        import desktop_catalog
        library, request, device, _ = self.desktop_catalog()
        desktop_catalog.allow(self.root, library, device)
        receiver = library.pair(dict(kind="nas", name="Fixture"))
        joined = library.worker("/agent/join", "", field(kind="nas", code=receiver["code"]))
        desktop_music.allow_nas(self.root, library, device)
        result = request("search", source="netease")
        selected = dict(key=result["key"], track=result["items"][0]["key"])
        proof = request("status", **selected)["proof"]
        self.assertEqual("waiting", request("queue", proof=proof, **selected)["state"])
        auth = "Bearer " + joined["token"]
        claim = library.worker("/agent/claim", auth, field())
        library.worker("/agent/finish", auth, field(job=claim["job"], lease=claim["lease"], detail="storage"))
        return library, request, selected, claim["job"]

    def test_desktop_catalog_cannot_read_or_retry_previous_account_jobs(self):
        import desktop_catalog
        library, request, original, job = self.failed_catalog_job()
        old_proof = request("status", **original)["proof"]
        library.personal.finish_change(library, True)
        scope = library.personal.account_scope(library)
        self.assertNotEqual("a" * 32, scope)
        desktop_music.allow(self.root, library)
        token, device = self.enroll(["netease"])
        desktop_catalog.allow(self.root, library, device)
        desktop_music.allow_nas(self.root, library, device)
        fresh = request("search", who=token, scope=scope, source="netease")
        self.assertEqual(original["track"], fresh["items"][0]["key"])
        selected = dict(who=token, scope=scope, key=fresh["key"], track=original["track"])
        for state in ("failed", "waiting", "working", "done"):
            with self.subTest(state=state):
                with library.connect() as c:
                    c.execute("UPDATE jobs SET state=? WHERE id=?", (state, job))
                request("status", 409, **selected)
                request("queue", 409, proof=old_proof, **selected)
                with library.connect() as c:
                    self.assertEqual([(job, state, "a" * 32)], [tuple(row) for row in c.execute(
                        "SELECT j.id,j.state,n.scope FROM jobs j LEFT JOIN nas_job_origin n ON n.job=j.id")])

    def test_desktop_catalog_missing_origin_invalidates_an_existing_confirmation(self):
        library, request, selected, job = self.failed_catalog_job()
        proof = request("status", **selected)["proof"]
        self.assertTrue(proof)
        with library.connect() as c:
            c.execute("DELETE FROM nas_job_origin WHERE job=?", (job,))
        request("queue", 409, proof=proof, **selected)
        request("status", 409, **selected)
        with library.connect() as c:
            self.assertEqual([(job, "failed", "storage")], [tuple(row) for row in c.execute(
                "SELECT id,state,detail FROM jobs")])
            self.assertEqual(0, c.execute("SELECT COUNT(*) FROM nas_job_origin").fetchone()[0])

    def test_desktop_catalog_current_account_can_confirm_one_retry(self):
        library, request, selected, job = self.failed_catalog_job()
        failed = request("status", **selected)
        self.assertEqual("failed", failed["state"])
        self.assertTrue(failed["proof"])
        for _ in range(2):
            self.assertEqual("waiting", request("queue", proof=failed["proof"], **selected)["state"])
        with library.connect() as c:
            self.assertEqual([(job, "waiting", "a" * 32)], [tuple(row) for row in c.execute(
                "SELECT j.id,j.state,n.scope FROM jobs j LEFT JOIN nas_job_origin n ON n.job=j.id")])

    def test_desktop_nas_requires_specific_opt_in_and_rechecks_after_fetch(self):
        from fnos import inventory
        from test_playlist_follow import card, song
        from unittest.mock import Mock

        library = self.app.db
        scope = "a" * 32
        self.set_netease(library, scope)
        desktop_music.allow(self.root, library)
        token, device = self.enroll(["netease"])
        other, _ = self.enroll(["netease"])
        songs = [song(101), song(102)]
        key = card()["key"]
        library.engine.query = Mock(side_effect=lambda op, _: [card()] if op == "user_playlists" else songs)
        library.preview_item = Mock()

        def pair_receiver():
            data = library.pair({"kind": "nas", "name": "Fixture"})
            joined = library.worker("/agent/join", "", field(kind="nas", code=data["code"]))
            return data["id"], "Bearer " + joined["token"]

        def request(action, who=token, expected=200, **extra):
            body = field(op="backup", action=action, key=key, scope=scope, **extra)
            status, raw = self.send(NETEASE, "POST", body, HTTP_AUTHORIZATION="Bearer " + who)
            self.assertEqual(expected, status, action)
            if status == 200:
                self.assertNotIn(b"cookie", raw)
                self.assertNotIn(b"streams", raw)
                return json.loads(raw)

        receiver, auth = pair_receiver()
        library.worker("/agent/claim", auth, field(catalog=True))
        request("state", expected=403)
        desktop_music.allow_playback(self.root, library, device)
        request("state", expected=403)
        desktop_music.disable_playback(self.root)
        desktop_music.allow_nas(self.root, library, device)
        request("state", other, expected=403)
        request("state", expected=400, url="unexpected")
        request("stop", expected=400)
        self.assertEqual(403, self.send(
            NETEASE, "POST", field(op="play", scope=scope, key=key, track=songs[0]["key"]),
            HTTP_AUTHORIZATION="Bearer " + token)[0])
        library.engine.query.assert_not_called()
        library.preview_item.assert_not_called()
        initial = request("state")
        self.assertFalse(initial["catalog"]["usable"])
        rev = initial["revision"]
        self.assertEqual("pending", request("scan", revision=rev)["catalog"]["state"])
        claim = library.worker("/agent/claim", auth, field(catalog=True))
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        (folder / ("Trio - Sample [" + songs[0]["key"][:12] + "].mp3")).write_bytes(b"ID3" + bytes(2050))
        # A suffix on an unrelated file is not a receiver filename.
        (folder / ("Other [" + songs[1]["key"][:12] + "].mp3")).write_bytes(b"ID3" + bytes(2050))

        def submit(op, body, _):
            return library.worker("/agent/" + op, auth, json.dumps(body))

        self.assertIsNotNone(inventory.publish(claim, "synthetic", submit, [folder]))
        audit = request("inspect", revision=rev)["audit"]
        self.assertEqual((1, 1), (audit["found"], audit["missing"]))
        request("repair", revision=rev, proof="0" * 32, expected=409)

        def revoke(op, _):
            if op == "user_playlists":
                return [card()]
            desktop_music.disable_nas(self.root)
            return songs

        library.engine.query.side_effect = revoke
        request("repair", revision=rev, proof=audit["proof"], expected=403)
        with library.connect() as c:
            self.assertEqual(0, c.execute("SELECT count(*) FROM jobs").fetchone()[0])
            self.assertEqual(0, c.execute("SELECT count(*) FROM playlist_follows").fetchone()[0])
        library.engine.query.side_effect = lambda op, _: [card()] if op == "user_playlists" else songs
        desktop_music.allow_nas(self.root, library, device)
        updated = request("repair", revision=rev, proof=audit["proof"])
        self.assertEqual(("active", 1), (updated["state"], updated["added"]))
        request("repair", revision=rev, proof=audit["proof"], expected=409)
        with library.connect() as c:
            self.assertEqual({songs[1]["key"]: "waiting"}, dict(c.execute("SELECT track,state FROM jobs")))
        self.assertEqual("paused", request("pause", revision=updated["revision"])["state"])
        library.manage("remove", {"id": receiver})
        pair_receiver()
        request("state", expected=403)
        desktop_music.allow_nas(self.root, library, device)
        self.set_netease(library, "d" * 32)
        request("state", expected=409)
        desktop_music.disable(self.root)
        self.assertFalse((self.root / desktop_music.NAS).exists())

    def test_desktop_selection_only_expands_the_authorized_repair_body(self):
        from test_playlist_follow import card, song
        from unittest.mock import Mock

        library = self.app.db
        scope = "c" * 32
        self.set_netease(library, scope)
        desktop_music.allow(self.root, library)
        token, device = self.enroll(["netease"])
        other, _ = self.enroll(["netease"])
        pair = library.pair({"kind": "nas", "name": "Fixture"})
        receiver = library.worker("/agent/join", "", field(kind="nas", code=pair["code"]))
        auth = "Bearer " + receiver["token"]
        library.worker("/agent/claim", auth, field(catalog=True))
        songs = [song(i) for i in range(1, 102)]
        key = card()["key"]

        def upstream(op, _):
            return [card(count=len(songs))] if op == "user_playlists" else songs

        def request(data, expected=200, who=token):
            status, raw = self.send(NETEASE, "POST", data, HTTP_AUTHORIZATION="Bearer " + who)
            self.assertEqual(expected, status)
            if status == 200:
                self.assertNotIn(b"streams", raw)
                self.assertNotIn(b"scope", raw)
                self.assertNotIn(b"cookie", raw)
                return json.loads(raw)

        library.engine.query = Mock(side_effect=upstream)
        library.preview_item = Mock()
        base = dict(op="backup", key=key, scope=scope)
        desktop_music.allow_nas(self.root, library, device)
        initial = request(field(action="state", **base))
        self.assertTrue(initial["selective"])
        base["revision"] = initial["revision"]
        request(field(action="scan", **base))
        claim = library.worker("/agent/claim", auth, field(catalog=True))
        library.worker("/agent/catalog", auth, field(scan=claim["scan"], offset=0, end=True))
        preview = field(action="inspect", selective=True, **base)
        request(preview.ljust(513), 400)
        request(preview, 403, other)
        library.engine.query.assert_not_called()
        audit = request(preview)["audit"]
        self.assertEqual(101, len(audit["items"]))
        keys = [row["key"] for row in audit["items"][:100]]
        selected = field(action="repair_selected", keys=keys, proof=audit["proof"], **base)
        self.assertGreater(len(selected), 512)
        self.assertLessEqual(len(selected), 4096)
        request(selected.ljust(4097), 400)
        request(selected, 403, other)
        request(field(action="repair_selected", keys=keys, proof=audit["proof"],
                      **dict(base, scope="d" * 32)), 409)

        def revoke(op, params):
            if op == "playlist":
                desktop_music.disable_nas(self.root)
            return upstream(op, params)

        library.engine.query.side_effect = revoke
        request(selected, 403)
        with library.connect() as c:
            self.assertEqual(0, c.execute("SELECT count(*) FROM jobs").fetchone()[0])
        desktop_music.allow_nas(self.root, library, device)
        library.engine.query.side_effect = upstream
        result = request(selected)
        self.assertEqual(("off", 100, 100), (result["state"], result["added"], result["audit"]["queued"]))
        self.assertEqual(keys, [r["key"] for r in result["audit"]["items"] if r["reason"] == "queued"])
        request(selected, 409)
        request(field(op="play", key=key, scope=scope, track=keys[0]), 403)
        library.preview_item.assert_not_called()

    def test_desktop_stream_requires_separate_grant_live_playlist_and_scope(self):
        from email.message import Message
        from unittest.mock import Mock
        library = self.app.db
        scope = "a" * 32
        self.set_netease(library, scope)
        desktop_music.allow(self.root, library)
        token, device = self.enroll(["netease"])
        other, _ = self.enroll(["netease"])
        key, track = "b" * 24, "c" * 24
        card = dict(key=key, id="31", name="List", kind="playlist", source="netease")
        song = dict(key=track, name="Sample", kind="song", source="netease")
        library.engine.start = Mock()
        library.engine.query = Mock(side_effect=lambda op, args: [card if op == "user_playlists" else song])
        library.preview_item = Mock()

        def request(op, who=token, **fields):
            return self.send(PATH + "/netease", "POST", field(op=op, key=key, scope=scope, **fields),
                             HTTP_AUTHORIZATION="Bearer " + who, HTTP_X_LITZ_PLAYBACK="1")

        self.assertNotIn("streams", json.loads(request("open")[1]))
        self.assertEqual(403, request("play", track=track)[0])
        desktop_music.allow_playback(self.root, library, device)
        self.assertEqual([track], json.loads(request("open")[1])["streams"])
        legacy_reply = self.send(PATH + "/netease", "POST", field(op="open", key=key, scope=scope),
                                 HTTP_AUTHORIZATION="Bearer " + token)
        self.assertNotIn("streams", json.loads(legacy_reply[1]))
        self.assertEqual(403, request("play", other, track=track)[0])
        self.assertEqual(409, request("play", track="f" * 24)[0])
        self.assertEqual(400, request("play", track=track, url="unexpected")[0])
        library.preview_item.assert_not_called()
        feed = io.BytesIO(bytes(16))
        feed.headers = Message()
        feed.headers["Content-Type"] = "audio/wav"
        feed.headers["Content-Length"] = "16"
        library.preview_item.return_value = feed
        self.assertEqual((200, bytes(16)), request("play", track=track))
        self.assertTrue(feed.closed)
        library.preview_item.return_value = io.BytesIO(b"[00:01]fixture")
        self.assertEqual("[00:01]fixture", json.loads(request("words", track=track)[1])["lyric"])
        def revoke(*_):
            desktop_music.disable_playback(self.root)
            return io.BytesIO(b"unavailable")
        library.preview_item.side_effect = revoke
        self.assertEqual(403, request("words", track=track)[0])
        library.preview_item.reset_mock()
        self.assertEqual(403, request("words", track=track)[0])
        self.assertEqual(200, request("open")[0])
        desktop_music.allow_playback(self.root, library, device)
        self.set_netease(library, "d" * 32)
        self.assertEqual(409, request("play", track=track)[0])

    def test_netease_rebind_and_restart_invalidate_only_old_v2_grants(self):
        library = self.app.db
        self.set_netease(library, "a" * 32)
        desktop_music.allow(self.root, library)
        cards_a = [{"key": "1" * 24, "name": "Account A", "id": "31", "duration": 1}]
        cards_b = [{"key": "2" * 24, "name": "Account B", "id": "32", "duration": 1}]
        owner_a = self.music_owner(library, cards_a, [])
        device, _ = self.enroll(["monitor", "netease"])
        legacy = desktop.issue(self.root)
        desktop_music.allow(self.root, library)
        pending_net = self.issue(["netease", "unread"])
        pending_monitor = self.issue(["monitor"])
        state = desktop_grants._read_state(self.root)
        net_ticket = state["pending"][desktop_grants._digest(pending_net)]["ticketId"]
        self.assertEqual(200, self.get(device)[0])
        status, data = desktop_music.handle(
            self.root, owner_a, "Bearer " + device, b'{"op":"lists"}')
        self.assertEqual((200, [{"key": "1" * 24, "name": "Account A", "count": 1}]),
                         (status, data["items"]))
        self.assertEqual(200, desktop_music.handle(
            self.root, owner_a, "Bearer " + legacy, b'{"op":"lists"}')[0])
        # A -> B rotates the gateway generation and shrinks every old netease
        # grant/ticket while preserving monitor/unread and other pending codes.
        library.personal.finish_change(library, True)
        status, listed = self.get(device)
        self.assertEqual((200, ["monitor"]), (status, listed["grants"]))
        status, _ = desktop_music.handle(
            self.root, owner_a, "Bearer " + device, b'{"op":"lists"}')
        self.assertEqual(403, status)
        status, _ = desktop_music.handle(
            self.root, owner_a, "Bearer " + legacy, b'{"op":"lists"}')
        self.assertEqual(403, status)
        self.assertEqual(401, self.pair(
            v=2, code=pending_net, grants=["netease", "unread"])[0])
        summary = self.link(v=2, action="status")[1]
        self.assertNotIn(net_ticket, summary["pendingIds"])
        self.assertEqual(1, summary["pending"])
        self.assertEqual(200, self.pair(
            v=2, code=pending_monitor, grants=["monitor"])[0])
        # Explicit admin re-enable only permits new explicit grants; old v2
        # device remains stripped and new v2 device reads B.
        desktop_music.allow(self.root, library)
        owner_b = self.music_owner(library, cards_b, [])
        self.assertEqual(403, desktop_music.handle(
            self.root, owner_b, "Bearer " + device, b'{"op":"lists"}')[0])
        new_code = self.issue(["monitor", "netease"])
        status, paired = self.pair(
            v=2, code=new_code, grants=["monitor", "netease"])
        self.assertEqual(200, status)
        status, data = desktop_music.handle(
            self.root, owner_b, "Bearer " + paired["token"], b'{"op":"lists"}')
        self.assertEqual((200, [{"key": "2" * 24, "name": "Account B", "count": 1}]),
                         (status, data["items"]))
        restarted = gateway.Gateway(self.root, monitor=False)
        self.app = restarted
        library = restarted.db
        owner_b = self.music_owner(library, cards_b, [])
        self.assertEqual(200, self.get(paired["token"])[0])
        self.assertEqual(403, desktop_music.handle(
            self.root, owner_b, "Bearer " + device, b'{"op":"lists"}')[0])
        # Admin disable then restart stays revoked and does not revive.
        pending_b_net = self.issue(["netease"])
        desktop_music.disable(self.root)
        restarted = gateway.Gateway(self.root, monitor=False)
        self.app = restarted
        library = restarted.db
        owner_b = self.music_owner(library, cards_b, [])
        status, data = self.get(paired["token"])
        self.assertEqual((200, ["monitor"]), (status, data["grants"]))
        self.assertEqual(403, desktop_music.handle(
            self.root, owner_b, "Bearer " + paired["token"], b'{"op":"lists"}')[0])
        self.assertEqual(403, self.pair(
            v=2, code=pending_b_net, grants=["netease"])[0])

    def test_direct_first_music_read_rejects_unscoped_grants_after_upgrade(self):
        library = self.app.db
        self.set_netease(library, "a" * 32)
        desktop_music.allow(self.root, library)
        device, _ = self.enroll(["monitor", "netease"])
        pending_net = self.issue(["netease"])
        pending_monitor = self.issue(["monitor"])
        state = desktop_grants._read_state(self.root)
        state.pop("neteaseScope")
        desktop_grants._write_state(self.root, state)
        # Simulate a legacy installation upgraded after a change of account.
        # No intervening pairing/status call may be needed to block this read.
        self.set_netease(library, "b" * 32)
        owner = self.music_owner(library, [], [])
        with patch.object(desktop_music, "_read") as fetch:
            for _ in range(2):
                status, result = desktop_music.handle(
                    self.root, owner, "Bearer " + device, b'{"op":"lists"}')
                self.assertEqual((403, None), (status, result))
            fetch.assert_not_called()
        self.assertEqual(["monitor"], self.get(device)[1]["grants"])
        self.assertEqual(401, self.pair(v=2, code=pending_net, grants=["netease"])[0])
        self.assertEqual(200, self.pair(v=2, code=pending_monitor, grants=["monitor"])[0])

    def test_missing_netease_generation_cannot_authorize_old_v2_device(self):
        library = self.app.db
        self.set_netease(library, "a" * 32)
        desktop_music.allow(self.root, library)
        cards = [{"key": "1" * 24, "name": "A", "id": "31", "duration": 1}]
        owner = self.music_owner(library, cards, [])
        device, _ = self.enroll(["monitor", "netease"])
        pending_net = self.issue(["netease"])
        pending_monitor = self.issue(["monitor"])
        state = desktop_grants._read_state(self.root)
        state.pop("neteaseScope", None)
        desktop_grants._write_state(self.root, state)
        with library.connect() as conn:
            conn.execute("DELETE FROM options WHERE k='netease_scope'")
        # Missing generation is denied immediately, never treated as match.
        self.assertEqual(403, desktop_music.handle(
            self.root, owner, "Bearer " + device, b'{"op":"lists"}')[0])
        # Creating the generation for an old installation still cannot bind
        # pre-existing v2 netease grants or tickets to the new account.
        scope = library.personal.account_scope(library)
        self.assertRegex(scope, "^[0-9a-f]{32}$")
        self.assertNotEqual("a" * 32, scope)
        status, data = self.get(device)
        self.assertEqual((200, ["monitor"]), (status, data["grants"]))
        self.assertEqual(403, desktop_music.handle(
            self.root, owner, "Bearer " + device, b'{"op":"lists"}')[0])
        self.assertEqual(401, self.pair(
            v=2, code=pending_net, grants=["netease"])[0])
        self.assertEqual(200, self.pair(
            v=2, code=pending_monitor, grants=["monitor"])[0])

    def test_old_global_revoke_failure_is_visible_retryable_and_has_no_secret(self):
        token, _ = self.enroll(["monitor", "netease"])
        legacy = desktop.issue(self.root)
        code = self.issue(["monitor"])
        path = self.root / desktop_grants.FILE
        before = path.read_bytes()
        with patch.object(desktop_grants, "revoke_all_locked",
                          side_effect=RuntimeError("synthetic-secret-marker")):
            status, raw = self.signed_link(field(action="revoke"))
        self.assertEqual(503, status)
        self.assertNotIn(b"synthetic-secret-marker", raw)
        self.assertEqual(before, path.read_bytes())
        self.assertEqual(200, self.get(token)[0])
        self.assertFalse(desktop.authorized(self.root, "Bearer " + legacy))
        # Retry is idempotent and now clears v2 devices/tickets.
        status, raw = self.signed_link(field(action="revoke"))
        self.assertEqual(200, status)
        self.assertEqual({"enabled": False, "expiresAt": 0}, json.loads(raw))
        self.assertEqual(401, self.get(token)[0])
        self.assertEqual(401, self.pair(v=2, code=code, grants=["monitor"])[0])
        self.assertEqual(200, self.signed_link(field(action="revoke"))[0])
        # CLI revoke also propagates generically and can be retried.
        token2, _ = self.enroll(["monitor"])
        with patch.object(desktop_grants, "revoke_all_locked",
                          side_effect=ValueError("second-synthetic-secret")):
            with self.assertRaises(OSError) as error:
                desktop.revoke(self.root)
            self.assertNotIn("second-synthetic-secret", str(error.exception))
        self.assertEqual(200, self.get(token2)[0])
        desktop.revoke(self.root)
        self.assertEqual(401, self.get(token2)[0])
        desktop.revoke(self.root)

    def test_status_pending_upper_bound_with_old_no_id_and_legacy_code(self):
        now = int(time.time())
        state = desktop_grants._read_state(self.root)
        for index in range(48):
            state["pending"][f"{index:064x}"] = {
                "grants": [], "expires": now + 900}
        desktop_grants._write_state(self.root, state)
        status, offer = desktop.link(self.root, field(action="issue"))
        self.assertEqual(200, status)
        self.assertRegex(offer["code"], "^[A-Z2-7]{20}$")
        status, summary = self.link(v=2, action="status")
        self.assertEqual((200, 49, [], True),
                         (status, summary["pending"], summary["pendingIds"],
                          summary["enabled"]))
        self.assertEqual(48, len(desktop_grants._read_state(self.root)["pending"]))
        self.assertEqual((200, {"v": 2, "cancelled": 48}),
                         self.link(v=2, action="cancel"))

    def test_legacy_pending_count_matrix_binding_validity_and_v2_tickets(self):
        now = 1700000000
        token = "A" * 43
        v2_path = self.root / desktop_grants.FILE
        for bound in (False, True):
            for valid in (True, False):
                for count, with_ids in ((0, True), (32, True), (48, False)):
                    state = desktop_grants._read_state(self.root)
                    state["devices"] = {}
                    state["pending"] = {}
                    for index in range(count):
                        row = {"grants": [], "expires": now + 900}
                        if with_ids:
                            row["ticketId"] = f"{index + 1:032x}"
                        state["pending"][f"{index:064x}"] = row
                    desktop_grants._write_state(self.root, state)
                    legacy_pending = desktop_grants._digest("B" * 20)
                    desktop._replace(
                        self.root,
                        desktop._digest(token) if bound else "",
                        legacy_pending,
                        now + 900 if valid else now,
                    )
                    legacy_path = self.root / desktop.SECRET
                    legacy_before = legacy_path.read_bytes()
                    v2_before = v2_path.read_bytes()
                    with patch.object(desktop_grants.time, "time", return_value=now):
                        status, summary = desktop_grants.handle_link(
                            self.root, field(v=2, action="status"))
                    expected = count + (1 if valid else 0)
                    label = (bound, valid, count)
                    self.assertEqual(200, status, label)
                    self.assertEqual(expected, summary["pending"], label)
                    self.assertEqual(
                        count if with_ids else 0, len(summary["pendingIds"]), label)
                    self.assertIs(bound, summary["legacy"], label)
                    self.assertEqual(bound, desktop.authorized(
                        self.root, "Bearer " + token), label)
                    self.assertEqual(v2_before, v2_path.read_bytes(), label)
                    self.assertEqual(legacy_before, legacy_path.read_bytes(), label)
                    self.assertEqual(count, len(desktop_grants._read_state(
                        self.root)["pending"]), label)

    def test_legacy_pending_expiry_boundaries_match_old_protocol(self):
        now = 1700000000
        pending = desktop_grants._digest("B" * 20)
        for offset, valid in ((-1, False), (0, False), (1, True),
                              (900, True), (901, False)):
            with self.subTest(offset=offset):
                desktop._replace(self.root, "", pending, now + offset)
                with patch.object(desktop_grants.time, "time", return_value=now):
                    status, old = desktop.link(self.root, field(action="status"))
                self.assertEqual(200, status)
                self.assertEqual(now + offset if valid else 0, old["expiresAt"])
                # Recreate because legacy status prunes expired pending state.
                desktop._replace(self.root, "", pending, now + offset)
                with patch.object(desktop_grants.time, "time", return_value=now):
                    status, summary = desktop_grants.handle_link(
                        self.root, field(v=2, action="status"))
                self.assertEqual(200, status)
                self.assertEqual(1 if valid else 0, summary["pending"])
                self.assertFalse(summary["legacy"])
                self.assertFalse(desktop.authorized(
                    self.root, "Bearer " + ("A" * 43)))

    def test_legacy_revoke_preserves_other_tickets_and_treats_expired_as_absent(self):
        now = 1700000000
        token, _ = self.enroll(["monitor"])
        state = desktop_grants._read_state(self.root)
        state["pending"] = {
            f"{index:064x}": {
                "grants": ["monitor"], "expires": now + 900,
                "ticketId": f"{index + 1:032x}"} for index in range(2)}
        desktop_grants._write_state(self.root, state)
        v2_path = self.root / desktop_grants.FILE
        v2_before = v2_path.read_bytes()
        pending = desktop_grants._digest("B" * 20)
        with patch.object(desktop_grants.time, "time", return_value=now):
            desktop._replace(self.root, desktop._digest("L" * 43), pending, now + 900)
            status, reply = desktop_grants.handle_link(
                self.root, field(v=2, action="revoke", device="legacy"))
        self.assertEqual((200, {"v": 2, "device": "legacy", "revoked": True}),
                         (status, reply))
        self.assertFalse(desktop.authorized(self.root, "Bearer " + ("L" * 43)))
        self.assertEqual(v2_before, v2_path.read_bytes())
        self.assertEqual(200, self.get(token)[0])
        with patch.object(desktop_grants.time, "time", return_value=now):
            status, summary = desktop_grants.handle_link(
                self.root, field(v=2, action="status"))
        self.assertEqual((200, 2, ["00000000000000000000000000000001",
                                   "00000000000000000000000000000002"]),
                         (status, summary["pending"], summary["pendingIds"]))
        # Expired pending code with no bound legacy token is not reported and
        # revoking legacy does not touch v2 tickets or their authorization.
        v2_before = v2_path.read_bytes()
        with patch.object(desktop_grants.time, "time", return_value=now):
            desktop._replace(self.root, "", pending, now)
            status, summary = desktop_grants.handle_link(
                self.root, field(v=2, action="status"))
            self.assertEqual((200, 2, False, 2), (
                status, summary["pending"], summary["legacy"],
                len(summary["pendingIds"])))
            status, reply = desktop_grants.handle_link(
                self.root, field(v=2, action="revoke", device="legacy"))
        self.assertEqual((200, {"v": 2, "device": "legacy", "revoked": False}),
                         (status, reply))
        self.assertEqual(v2_before, v2_path.read_bytes())
        self.assertEqual(200, self.get(token)[0])
        self.assertTrue(desktop_grants._read_state(self.root)["pending"])


class SyncGrantTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name)
        self.app = relay.create(self.path / "state")
        self.check = secrets.token_hex(32)
        self.first = self.app.store.owner_code()["code"]
        self.owner = self.pair_old(self.first, self.check)

    def send(self, action, body=None, auth=None, *, status=200):
        data = body if isinstance(body, bytes) else json.dumps({} if body is None else body).encode()
        env = {"PATH_INFO": relay.PREFIX + action, "REQUEST_METHOD": "POST",
               "CONTENT_TYPE": "application/json; charset=utf-8",
               "CONTENT_LENGTH": str(len(data)), "wsgi.input": io.BytesIO(data)}
        if auth:
            env["HTTP_AUTHORIZATION"] = "Bearer " + auth["token"]
        result = []
        raw = b"".join(self.app(env, lambda line, headers: result.extend([line, dict(headers)])))
        code = int(result[0][:3])
        if status is not None:
            self.assertEqual(status, code)
        self.assertEqual(len(raw), int(result[1]["Content-Length"]))
        reply = json.loads(raw) if raw else {}
        return (code, reply) if status is None else reply

    def pair_old(self, code, check=None):
        return self.send("pair", dict(code=code, check=check or self.check))

    def invite(self, grants=None, *, legacy=False):
        if legacy:
            return self.send("invite", {}, self.owner)["code"]
        return self.send("invite", {"v": 2, "grants": grants}, self.owner)

    def pair_new(self, code, grants):
        return self.send("pair", {"v": 2, "code": code, "check": self.check,
                                  "grants": grants})

    def row(self, kind, key=None, base=0, op=None, box=None):
        return {"kind": kind, "key": key or secrets.token_hex(32), "base": base,
                "op": op or secrets.token_hex(16),
                "box": box or secrets.token_urlsafe(88)}

    def pull(self, kind, after=0):
        return self.send("pull", {"kind": kind, "after": after, "wait": 0},
                         auth=getattr(self, "member", self.owner))

    def test_legacy_binding_keeps_old_shape_and_full_nine_kinds(self):
        self.assertEqual(set(self.owner), {"device", "token", "owner", "vault"})
        legacy_devices = self.send("devices", {}, self.owner)["devices"]
        self.assertEqual([{"device": self.owner["device"], "owner": True}], legacy_devices)
        listed = self.send("devices", {"v": 2}, self.owner)["devices"]
        self.assertEqual([self.owner["device"]], [row["device"] for row in listed])
        self.assertTrue(listed[0]["legacy"])
        self.assertEqual(ALL_SYNC, set(listed[0]["grants"]))
        for rev, kind in enumerate(sorted(ALL_SYNC), start=1):
            self.assertEqual({"rev": rev}, self.send("push", self.row(kind), self.owner))
            self.assertEqual(1, len(self.send("pull", {
                "kind": kind, "after": 0, "wait": 0}, self.owner)["rows"]))

    def test_new_v2_grants_are_explicit_and_filtered_for_push_pull_wait(self):
        invite = self.invite(["read", "star"])
        self.assertEqual(sorted(["read", "star"]), invite["grants"])
        self.assertRegex(invite["code"], "^M-[A-Z2-7]{26}$")
        member = self.pair_new(invite["code"], ["read", "star"])
        self.assertEqual(2, member["v"])
        self.assertEqual(sorted(["read", "star"]), member["grants"])
        self.assertFalse(member["owner"])
        self.member = member
        listed = {r["device"]: r for r in self.send("devices", {"v": 2}, self.owner)["devices"]}
        self.assertEqual(["read", "star"], listed[member["device"]]["grants"])
        self.assertFalse(listed[member["device"]]["legacy"])

        self.assertEqual({"rev": 1}, self.send("push", self.row("read"), member))
        self.assertEqual({"rev": 2}, self.send("push", self.row("star"), member))
        before = self.send("pull", {"kind": "read", "after": 0, "wait": 0}, self.owner)["cursor"]
        # Unpermitted push is rejected before any write or revision increment.
        self.assertEqual((403, {}), self.send(
            "push", self.row("playlist"), member, status=None))
        self.assertEqual(before, self.send("pull", {
            "kind": "read", "after": 0, "wait": 0}, self.owner)["cursor"])
        self.pull("read")
        self.assertEqual(1, len(self.send("pull", {
            "kind": "read", "after": 0, "wait": 0}, member)["rows"]))
        self.assertEqual((403, {}), self.send(
            "pull", {"kind": "playlist", "after": 0, "wait": 0}, member, status=None))
        self.assertEqual((403, {}), self.send(
            "wait", {"cursors": {"read": 0, "playlist": 0}, "wait": 1},
            member, status=None))
        self.assertEqual({"changed": True}, self.send(
            "wait", {"cursors": {"read": 0, "star": 0}, "wait": 0}, member))

        empty = self.pair_new(self.invite([])["code"], [])
        self.assertEqual([], empty["grants"])
        for action, body in (("push", self.row("read")),
                             ("pull", {"kind": "read", "after": 0, "wait": 0}),
                             ("wait", {"cursors": {"read": 0}, "wait": 0})):
            self.assertEqual((403, {}), self.send(action, body, empty, status=None))
        # Old and new pair protocols cannot cross a pending invitation.
        old_invite = self.invite(legacy=True)
        self.assertEqual((403, {}), self.send(
            "pair", {"v": 2, "code": old_invite, "check": self.check,
                     "grants": ["read"]}, status=None))
        legacy_invited = self.send("pair", dict(
            code=old_invite, check=self.check), status=200)
        self.assertIs(False, legacy_invited["owner"])
        self.assertNotIn("v", legacy_invited)
        self.assertEqual({"device", "token", "owner", "vault"}, set(legacy_invited))
        new_invite = self.invite(["read"])["code"]
        self.assertEqual((403, {}), self.send("pair", dict(
            code=new_invite, check=self.check), status=None))

    def test_invalid_unknown_and_mismatched_grants_are_rejected(self):
        for body in (
            {"v": 2, "code": self.invite(["read"])["code"], "check": self.check},
            {"v": 2, "code": self.invite(["read"])["code"], "check": self.check,
             "grants": ["read", "unknown"]},
            {"v": 2, "code": self.invite(["read"])["code"], "check": self.check,
             "grants": ["read", "read"]},
            {"v": 2, "code": self.invite(["read"])["code"], "check": self.check,
             "grants": "read"},
        ):
            self.assertEqual((400, {}), self.send("pair", body, status=None))
        for body in (
            {"v": 2},
            {"v": 2, "grants": ["read", "unknown"]},
            {"v": 2, "grants": ["ledger"]},
            {"v": 2, "grants": ["remote"]},
            {"v": 2, "grants": ["original"]},
            {"v": 2, "grants": ["nodes"]},
            {"grants": ["read"]},
        ):
            self.assertEqual((400, {}), self.send("invite", body, self.owner, status=None))
        code = self.invite(["read"])["code"]
        self.assertEqual((403, {}), self.send(
            "pair", {"v": 2, "code": code, "check": self.check,
                     "grants": ["read", "star"]}, status=None))
        # The failed mismatch did not consume the invitation.
        self.assertEqual(2, self.send(
            "pair", {"v": 2, "code": code, "check": self.check,
                     "grants": ["read"]}, status=200)["v"])

    def test_revoke_one_device_and_late_retry_sees_one_committed_row(self):
        self.member = self.pair_new(self.invite(["read"])["code"], ["read"])
        served = self.member
        legacy_member = self.pair_old(self.invite(legacy=True))
        first = self.row("read")
        self.assertEqual({"rev": 1}, self.send("push", first, served))
        code = self.invite(["read"])["code"]
        other = self.pair_new(code, ["read"])
        # Revocation of one device does not touch owner, legacy member or the
        # other scoped device. The old token cannot replay its lost ack.
        status, reply = self.send("revoke", {"v": 2, "device": served["device"]},
                                  self.owner, status=None)
        self.assertEqual((200, {"v": 2, "device": served["device"], "revoked": True}),
                         (status, reply))
        self.assertEqual((401, {}), self.send("push", first, served, status=None))
        self.assertEqual((401, {}), self.send(
            "pull", {"kind": "read", "after": 0, "wait": 0}, served, status=None))
        self.assertEqual((401, {}), self.send(
            "wait", {"cursors": {"read": 0}, "wait": 1}, served, status=None))
        self.assertEqual((200, {"v": 2, "device": served["device"], "revoked": False}),
                         self.send("revoke", {"v": 2, "device": served["device"]},
                                   self.owner, status=None))
        rows = self.send("pull", {"kind": "read", "after": 0, "wait": 0}, self.owner)["rows"]
        self.assertEqual([first | {"rev": 1}], rows)
        self.assertEqual([first | {"rev": 1}], self.send(
            "pull", {"kind": "read", "after": 0, "wait": 0}, other)["rows"])
        self.assertEqual(1, len(self.send("pull", {
            "kind": "read", "after": 0, "wait": 0}, legacy_member)["rows"]))
        self.assertEqual(2, self.send("devices", {"v": 2}, self.owner)["v"])

    def test_member_v2_devices_are_limited_to_own_grants_while_legacy_shape_remains(self):
        member_a = self.pair_new(self.invite(["read"])["code"], ["read"])
        member_b = self.pair_new(self.invite(["star"])["code"], ["star"])
        listed = self.send("devices", {"v": 2}, self.owner)["devices"]
        self.assertEqual({self.owner["device"], member_a["device"], member_b["device"]},
                         {row["device"] for row in listed})
        for member in (member_a, member_b):
            reply = self.send("devices", {"v": 2}, member)
            self.assertEqual(2, reply["v"])
            self.assertEqual([member["device"]], [row["device"] for row in reply["devices"]])
            own = reply["devices"][0]
            self.assertEqual([member["device"] == member_a["device"] and "read" or "star"],
                             own["grants"])
        legacy_member = self.pair_old(self.invite(legacy=True))
        reply = self.send("devices", {"v": 2}, legacy_member)
        self.assertEqual([legacy_member["device"]], [row["device"] for row in reply["devices"]])
        self.assertEqual(ALL_SYNC, set(reply["devices"][0]["grants"]))
        self.assertTrue(reply["devices"][0]["legacy"])
        # Old-protocol {} still lists the legacy shape for every member.
        old = self.send("devices", {}, member_a)["devices"]
        self.assertEqual(4, len(old))
        self.assertEqual({"device", "owner"}, set(old[0]))

    def test_true_old_database_migrates_once_to_explicit_legacy_rows(self):
        old_state = self.path / "legacy"
        old_state.mkdir(mode=0o700)
        if os.name == "posix":
            os.chmod(old_state, 0o700)
        db_path = old_state / vault.DB_FILE
        with closing(sqlite3.connect(db_path)) as db:
            db.executescript(vault.SCHEMA)
            vault_id = "11" * 16
            db.execute("INSERT INTO space VALUES(1,?,?,0,0,0)", (vault_id, self.check))
            owner_token = "a" * 43
            member_token = "b" * 43
            db.execute("INSERT INTO devices VALUES(?,?,?)",
                       ("01" * 8, 1, vault.digest(owner_token)))
            db.execute("INSERT INTO devices VALUES(?,?,?)",
                       ("02" * 8, 0, vault.digest(member_token)))
            old_code = "M-" + "A" * 26
            db.execute("INSERT INTO codes VALUES(?,?,?)",
                       ("M", vault.digest(old_code), int(time.time()) + 900))
            db.commit()
        if os.name == "posix":
            os.chmod(db_path, 0o600)
        self.app = relay.create(old_state)
        old_owner = dict(token=owner_token, device="01" * 8)
        old_member = dict(token=member_token, device="02" * 8)
        listed = self.send("devices", {"v": 2}, old_owner)["devices"]
        self.assertEqual(2, len(listed))
        for row in listed:
            self.assertTrue(row["legacy"])
            self.assertEqual(ALL_SYNC, set(row["grants"]))
        self.assertEqual(ALL_SYNC, set(self.send(
            "devices", {"v": 2}, old_member)["devices"][0]["grants"]))
        self.assertEqual({"rev": 1}, self.send("push", self.row("read"), old_member))
        legacy_new = self.pair_old(old_code)
        self.assertIs(False, legacy_new["owner"])
        with closing(vault.connect(self.app.store.path)) as db, db:
            row = db.execute("SELECT grants,legacy FROM sync_device_grants WHERE device=?",
                             (legacy_new["device"],)).fetchone()
        self.assertEqual(1, row["legacy"])
        self.assertEqual(ALL_SYNC, set(sync_grants.decode(row["grants"])))

    def test_upgraded_database_missing_rows_rebuild_and_bad_format_do_not_expand(self):
        member = self.pair_new(self.invite(["read"])["code"], ["read"])
        corrupt = self.pair_new(self.invite(["star"])["code"], ["star"])
        self.assertEqual({"rev": 1}, self.send("push", self.row("read"), member))
        with closing(sqlite3.connect(self.app.store.path)) as db, db:
            db.execute("DELETE FROM sync_device_grants WHERE device=?", (member["device"],))
            db.execute("UPDATE sync_device_grants SET grants='not-json' WHERE device=?",
                       (corrupt["device"],))
        for token in (member, corrupt):
            for action, body in (
                ("push", self.row("read")),
                ("pull", {"kind": "read", "after": 0, "wait": 0}),
                ("wait", {"cursors": {"read": 0}, "wait": 0}),
            ):
                self.assertEqual((403, {}), self.send(action, body, token, status=None))
            reply = self.send("devices", {"v": 2}, token)
            self.assertEqual([], reply["devices"][0]["grants"])
            self.assertFalse(reply["devices"][0]["legacy"])
        # Legacy explicit row deleted in an already-upgraded database is denied.
        with closing(sqlite3.connect(self.app.store.path)) as db, db:
            db.execute("DELETE FROM sync_device_grants WHERE device=?", (self.owner["device"],))
        self.assertEqual((403, {}), self.send("push", self.row("book"), self.owner, status=None))
        # Drop grant tables and the marker: the surviving codes.grants column
        # still proves this is an upgraded database, so recreation must never
        # re-materialize devices as legacy/all-nine.
        with closing(sqlite3.connect(self.app.store.path)) as db, db:
            db.execute("DELETE FROM sync_device_grants")
            db.execute("DROP TABLE sync_device_grants")
            db.execute("DROP TABLE sync_invite_grants")
            db.execute("DROP TABLE sync_grant_meta")
        self.app = relay.create(self.path / "state")
        for token in (self.owner, member, corrupt):
            self.assertEqual((403, {}), self.send(
                "pull", {"kind": "read", "after": 0, "wait": 0}, token, status=None))
        listed = self.send("devices", {"v": 2}, self.owner)["devices"]
        self.assertEqual({self.owner["device"], member["device"], corrupt["device"]},
                         {row["device"] for row in listed})
        self.assertTrue(all(row["grants"] == [] and not row["legacy"] for row in listed))
        # Old-protocol new pairing gets an explicit legacy row, not an implicit
        # fallback that would survive a later missing row.
        old_member = self.pair_old(self.invite(legacy=True))
        with closing(vault.connect(self.app.store.path)) as db, db:
            row = db.execute("SELECT grants,legacy FROM sync_device_grants WHERE device=?",
                             (old_member["device"],)).fetchone()
            self.assertEqual(1, row["legacy"])
            db.execute("DELETE FROM sync_device_grants WHERE device=?",
                       (old_member["device"],))
            db.commit()
        self.assertEqual((403, {}), self.send(
            "push", self.row("interest"), old_member, status=None))
        # Malformed invite grant metadata is denied rather than downgraded.
        bad_invite = self.invite(["read"])["code"]
        with closing(sqlite3.connect(self.app.store.path)) as db, db:
            db.execute("UPDATE sync_invite_grants SET grants='bad' WHERE role='M'")
        self.assertEqual((403, {}), self.send(
            "pair", {"v": 2, "code": bad_invite, "check": self.check,
                     "grants": ["read"]}, status=None))
        with closing(sqlite3.connect(self.app.store.path)) as db, db:
            db.execute("DELETE FROM sync_invite_grants WHERE role='M'")
            db.execute("UPDATE codes SET grants='bad' WHERE role='M'")
        self.assertEqual((403, {}), self.send(
            "pair", {"v": 2, "code": bad_invite, "check": self.check,
                     "grants": ["read"]}, status=None))

    def test_owner_recovery_revoke_and_invite_lifecycle_clean_only_related_grants(self):
        member = self.pair_new(self.invite(["read"])["code"], ["read"])
        other = self.pair_new(self.invite(["star"])["code"], ["star"])
        pending = self.invite(["interest"])["code"]
        # Owner recovery removes owner row/invites, keeps member grants.
        recovery = self.app.store.owner_code(recovery=True)["code"]
        with closing(vault.connect(self.app.store.path)) as db, db:
            self.assertIsNone(db.execute(
                "SELECT 1 FROM sync_device_grants WHERE device=?", (self.owner["device"],)
            ).fetchone())
            self.assertIsNotNone(db.execute(
                "SELECT 1 FROM sync_device_grants WHERE device=?", (member["device"],)
            ).fetchone())
            self.assertEqual(0, db.execute("SELECT count(*) FROM sync_invite_grants").fetchone()[0])
        self.assertEqual(401, self.send("devices", {"v": 2}, self.owner, status=None)[0])
        self.assertEqual((401, {}), self.send(
            "pair", {"v": 2, "code": pending, "check": self.check,
                     "grants": ["interest"]}, status=None))
        self.assertEqual({"rev": 1}, self.send("push", self.row("read"), member))
        self.assertEqual((403, {}), self.send("push", self.row("star"), member, status=None))
        new_owner = self.pair_new(recovery, ["read"])
        self.assertTrue(new_owner["owner"])
        self.assertEqual(["read"], new_owner["grants"])
        expired = self.send("invite", {"v": 2, "grants": ["star"]}, new_owner)["code"]
        with closing(vault.connect(self.app.store.path)) as db, db:
            db.execute("UPDATE codes SET expires=1 WHERE role='M'")
        self.assertEqual((401, {}), self.send(
            "pair", {"v": 2, "code": expired, "check": self.check,
                     "grants": ["star"]}, status=None))
        with closing(vault.connect(self.app.store.path)) as db, db:
            self.assertEqual(0, db.execute("SELECT count(*) FROM sync_invite_grants").fetchone()[0])
        # Owner revoke cleans only the revoked device and all pending invite
        # grants; the remaining member keeps working.
        pending2 = self.send("invite", {"v": 2, "grants": ["star"]}, new_owner)["code"]
        status, reply = self.send("revoke", {"v": 2, "device": new_owner["device"]},
                                  new_owner, status=None)
        self.assertEqual((200, {"v": 2, "device": new_owner["device"], "revoked": True}),
                         (status, reply))
        with closing(vault.connect(self.app.store.path)) as db, db:
            self.assertIsNone(db.execute(
                "SELECT 1 FROM sync_device_grants WHERE device=?", (new_owner["device"],)
            ).fetchone())
            self.assertEqual(0, db.execute("SELECT count(*) FROM sync_invite_grants").fetchone()[0])
            self.assertIsNotNone(db.execute(
                "SELECT 1 FROM sync_device_grants WHERE device=?", (member["device"],)
            ).fetchone())
        self.assertEqual((401, {}), self.send(
            "pair", {"v": 2, "code": pending2, "check": self.check,
                     "grants": ["star"]}, status=None))
        self.assertEqual({"rev": 2}, self.send("push", self.row("read"), member))
        self.assertEqual((403, {}), self.send("push", self.row("star"), member, status=None))


if __name__ == "__main__":
    unittest.main()
