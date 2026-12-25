"""Synthetic local contract tests for the independent ops service. No real hosts or accounts."""
import copy
import hashlib
import hmac
import io
import json
import math
import os
import secrets
import sqlite3
import tempfile
import time
import unittest
from contextlib import closing
from pathlib import Path
from unittest.mock import patch
from wsgiref.util import setup_testing_defaults

from cryptography.hazmat.primitives.asymmetric import ec

import gateway
import manage
import ops
from music_shelf import Problem
from test_device_access import signed


class OpsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.secret_text = secrets.token_hex(32)
        self.secret_path = self.root / "ops-report.key"
        self.secret_path.write_text(self.secret_text, encoding="ascii")
        self.env = patch.dict(os.environ, {
            "LITZ_OPS_ENABLED": "1",
            "LITZ_OPS_REPORT_FILE": str(self.secret_path),
            "LITZ_OPS_CHECK_SECONDS": "3600",
        })
        self.env.start()
        self.addCleanup(self.env.stop)
        self.fake_now = [int(time.time())]
        self.app = gateway.Gateway(self.root, monitor=False)
        self.app.ops.clock = lambda: self.fake_now[0]
        self.addCleanup(self.app.ops.close)
        self.key = ec.generate_private_key(ec.SECP256R1())

    def now(self):
        return self.fake_now[0]

    def send(self, suffix, method="GET", body=b"", headers=None, https=True):
        env = {}
        setup_testing_defaults(env)
        path, _, query = suffix.partition("?")
        env.update({
            "PATH_INFO": "/pulse-edge" + path,
            "QUERY_STRING": query,
            "REQUEST_METHOD": method,
            "CONTENT_LENGTH": str(len(body)),
            "wsgi.input": io.BytesIO(body),
            "wsgi.url_scheme": "https" if https else "http",
        })
        for key, value in (headers or {}).items():
            lower = key.lower()
            if lower == "content-type":
                env["CONTENT_TYPE"] = value
            elif lower == "content-length":
                pass
            else:
                env["HTTP_" + key.upper().replace("-", "_")] = value
        response = []
        data = b"".join(self.app(env, lambda status, values: response.extend([status, dict(values)])))
        self.assertEqual("no-store", response[1]["Cache-Control"])
        self.assertEqual(len(data), int(response[1]["Content-Length"]))
        return int(response[0][:3]), data

    def activate_phone(self):
        code = manage.pair(self.root)
        request = signed(self.key, "/device/activate", code.encode(), audience="seoul")
        code_now, body = self.send(
            "/device/activate", "POST", code.encode(), dict(request.headers),
        )
        self.assertEqual((204, b""), (code_now, body))

    def api(self, path, method="GET", body=None, key=None, audience="seoul"):
        raw = None
        if isinstance(body, (dict, list)):
            raw = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode()
        elif isinstance(body, str):
            raw = body.encode()
        elif isinstance(body, bytes):
            raw = body
        if method == "GET" and raw is None:
            request = signed(key or self.key, path, None, audience=audience)
            return self.send(path, "GET", b"", dict(request.headers))
        request = signed(key or self.key, path, raw, audience=audience)
        return self.send(path, request.command, raw or b"", dict(request.headers))

    def signed_report(self, body, time_value=None, nonce=None, signature=None, secret=None):
        when = self.now() if time_value is None else time_value
        if isinstance(body, (dict, list)):
            body = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode()
        nonce = nonce or secrets.token_hex(16)
        message = "\n".join((
            "litz-ops-1", "POST", "/ops/v1/report", str(when), nonce,
            hashlib.sha256(body).hexdigest(),
        )).encode("ascii")
        key = bytes.fromhex(secret if secret is not None else self.secret_text)
        digest = hmac.new(key, message, hashlib.sha256).hexdigest()
        headers = {
            "X-Ops-Time": str(when),
            "X-Ops-Nonce": nonce,
            "X-Ops-Signature": digest if signature is None else signature,
            "Content-Type": "application/json",
        }
        return body, headers

    def report(self, value_or_body, headers=None, https=True, time_value=None, nonce=None, secret=None):
        body = value_or_body
        if isinstance(body, (dict, list)):
            body = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode()
        signed_body, signed_headers = self.signed_report(
            body, time_value=time_value, nonce=nonce, secret=secret,
        )
        merged = signed_headers if headers is None else {**signed_headers, **headers}
        if isinstance(value_or_body, (dict, list)):
            body = signed_body
        elif headers is not None and "X-Ops-Time" in headers:
            # body string may be raw; headers override applies
            pass
        return self.send("/ops/v1/report", "POST", body, merged, https=https)

    def base_report(self, checked=None, **overrides):
        checked = self.now() if checked is None else checked
        value = {
            "v": 1,
            "checked": checked,
            "scheduled": True,
            "hosts": [
                {
                    "id": "ca", "reachable": True, "total": 80000000000,
                    "free": 40000000000, "mem": 8192, "avail": 3200,
                    "load": 28.5, "logs": 8.2, "checks": 4, "issues": [],
                    "services": [{"id": "web", "state": "up"}],
                    "defender": {"running": True, "realtime": True,
                                 "working": 512, "cpu": 12.5},
                },
                {
                    "id": "gz", "reachable": True, "total": 100000000000,
                    "free": 60000000000, "mem": 4096, "avail": 2000,
                    "load": 0.4, "logs": 2.5, "journal": 1.25, "cap": 100.5,
                    "checks": 3, "containers": 5, "pending": 1, "rotated": 2,
                    "verified": 3, "emptyBooks": 0, "maintainedAt": checked - 3600,
                    "freedBytes": 1024, "retained": 100, "issues": [],
                    "services": [{"id": "database", "state": "up"}],
                },
                {"id": "seoul", "reachable": True, "total": 200000000000,
                 "free": 100000000000, "mem": 8192, "avail": 5000,
                 "load": 0.8, "logs": 4.0, "checks": 5, "issues": []},
                {"id": "tw", "reachable": True, "total": 200000000000,
                 "free": 90000000000, "mem": 8192, "avail": 4000,
                 "load": 0.6, "logs": 3.5, "checks": 2, "issues": []},
                {"id": "west", "reachable": True, "total": 200000000000,
                 "free": 80000000000, "mem": 8192, "avail": 3000,
                 "load": 0.5, "logs": 3.0, "checks": 2, "issues": []},
                {"id": "nas", "reachable": True, "issues": [],
                 "total": 4000000000000, "free": 2000000000000,
                 "verified": 10, "emptyBooks": 0},
            ],
            "backups": [
                {"host": "ca", "group": "site", "mode": "daily",
                 "versions": 5, "pending": 0, "failed": False, "empty": False,
                 "collectedAt": checked - 3600, "uploadedAt": checked - 3000,
                 "presentAt": checked - 2800, "verifiedAt": checked - 2400,
                 "drillAt": checked - 86400, "days": 30, "months": 12, "keep": 5},
                {"host": "gz", "group": "library", "mode": "book",
                 "versions": 2, "pending": 0, "failed": False, "empty": True},
                {"host": "seoul", "group": "rss", "mode": "change",
                 "versions": 1, "pending": 0, "failed": False, "empty": False},
                {"host": "tw", "group": "release", "mode": "release",
                 "versions": 3, "pending": 0, "failed": False, "empty": False},
                {"host": "west", "group": "conf", "mode": "manual",
                 "versions": 1, "pending": 0, "failed": False, "empty": False},
            ],
            "issues": [],
            "backupAt": checked - 600,
            "drillAt": checked - 7200,
            "pgDrillAt": checked - 10800,
        }
        value.update(overrides)
        return value

    def summary(self):
        code, raw = self.api("/ops/v1/summary")
        self.assertEqual(200, code, raw)
        return json.loads(raw)

    def history(self, host_id):
        code, raw = self.api(f"/ops/v1/history/{host_id}")
        self.assertEqual(200, code, raw)
        return json.loads(raw)

    def events(self, after=0):
        code, raw = self.api(f"/ops/v1/events/{after}")
        self.assertEqual(200, code, raw)
        return json.loads(raw)

    def test_default_disabled_and_gateway_isolation(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with patch.dict(os.environ, {"LITZ_OPS_ENABLED": "0"}):
                app = gateway.Gateway(root, monitor=False)
                self.assertFalse((root / "ops.sqlite3").exists())
                env = {}
                setup_testing_defaults(env)
                env.update({"PATH_INFO": "/healthz", "REQUEST_METHOD": "GET",
                            "CONTENT_LENGTH": "0", "wsgi.input": io.BytesIO(b""),
                            "wsgi.url_scheme": "https"})
                response = []
                data = b"".join(app(env, lambda s, h: response.extend([s, dict(h)])))
                self.assertEqual(204, int(response[0][:3]))
                self.assertEqual(b"", data)
                env.update({"PATH_INFO": "/pulse-edge/ops/v1/summary", "REQUEST_METHOD": "GET"})
                response = []
                data = b"".join(app(env, lambda s, h: response.extend([s, dict(h)])))
                self.assertEqual(404, int(response[0][:3]))
                self.assertFalse((root / "ops.sqlite3").exists())

    def test_open_door_requires_phone_and_https(self):
        self.activate_phone()
        report = self.base_report()
        body, headers = self.signed_report(report)
        # Plain HTTP is rejected before auth.
        self.assertEqual(403, self.send("/ops/v1/report", "POST", body, headers, https=False)[0])
        self.assertEqual(403, self.send("/ops/v1/summary", https=False)[0])
        # Missing/incorrect signature, time skew, malformed nonce/signature/time.
        no_auth = {"Content-Type": "application/json"}
        self.assertEqual(401, self.send("/ops/v1/report", "POST", body, no_auth)[0])
        self.assertEqual(401, self.report(report, headers={"X-Ops-Signature": "0" * 64})[0])
        self.assertEqual(401, self.report(report, headers={"X-Ops-Nonce": "A" * 32})[0])
        self.assertEqual(401, self.report(report, headers={"X-Ops-Time": "abc"})[0])
        old_body, old_headers = self.signed_report(body, time_value=self.now() - 121)
        self.assertEqual(401, self.send("/ops/v1/report", "POST", old_body, old_headers)[0])
        self.assertEqual(401, self.report(report, secret="00" * 32)[0])
        # Wrong content type and oversized requests.
        self.assertEqual(400, self.report(report, headers={"Content-Type": "text/plain"})[0])
        huge = b" " * (ops.MAX_REPORT + 1)
        self.assertEqual(413, self.send("/ops/v1/report", "POST", huge, headers)[0])
        # Invalid JSON shapes.
        for bad in (b"{", b"[]", b"null", b'{"v":1,"v":1}', b'{"v":NaN}'):
            self.assertEqual(400, self.report(bad)[0], bad[:20])
        # Method / query / transfer encoding.
        self.assertEqual(405, self.send("/ops/v1/report", "GET")[0])
        self.assertEqual(400, self.send("/ops/v1/report?x=1", "POST", body, headers)[0])
        self.assertEqual(400, self.send("/ops/v1/report", "POST", body,
                                        {**headers, "Transfer-Encoding": "chunked"})[0])
        # Missing/invalid credential file is unavailable, not accepted.
        with patch.dict(os.environ, {"LITZ_OPS_REPORT_FILE": str(self.root / "missing.key")}):
            self.assertEqual(503, self.report(report)[0])
        self.secret_path.write_text(self.secret_text.upper(), encoding="ascii")
        self.assertEqual(503, self.report(report)[0])
        self.secret_path.write_text(self.secret_text + "\n", encoding="ascii")
        self.assertEqual(204, self.report(report, headers=None, time_value=self.now())[0])

    def test_report_requires_phone_signature_for_reads_and_isolates_credentials(self):
        self.activate_phone()
        # Phone credentials cannot write report.
        report = self.base_report()
        raw, phone_headers = self.signed_report(report)
        code, _ = self.api("/ops/v1/report", "POST", raw)
        self.assertEqual(401, code)
        # Writer headers cannot read summary/history/events.
        body, headers = self.signed_report(report)
        self.assertEqual(204, self.send("/ops/v1/report", "POST", body, headers)[0])
        self.assertEqual(401, self.send("/ops/v1/summary")[0])
        self.assertEqual(401, self.send("/ops/v1/summary", headers=headers)[0])
        self.assertEqual(401, self.send("/ops/v1/history/ca", headers=headers)[0])
        self.assertEqual(401, self.send("/ops/v1/events/0", headers=headers)[0])
        # Hub audience, wrong key, malformed/unknown read paths.
        other = ec.generate_private_key(ec.SECP256R1())
        self.assertEqual(401, self.api("/ops/v1/summary", key=other)[0])
        self.assertEqual(401, self.api("/ops/v1/summary", audience="hub")[0])
        self.assertEqual(404, self.api("/ops/v1/history/unknown")[0])
        self.assertEqual(404, self.api("/ops/v1/history/ca/extra")[0])
        self.assertEqual(400, self.api("/ops/v1/events/-1")[0])
        self.assertEqual(400, self.api("/ops/v1/events/abc")[0])
        self.assertEqual(404, self.api("/ops/v1/nope")[0])
        # Replaying the exact signed request fails on the nonce.
        self.assertEqual(401, self.send("/ops/v1/report", "POST", body, headers)[0])
        self.assertEqual(200, self.api("/ops/v1/summary")[0])

    def test_validation_fields_and_latest_roundtrip(self):
        self.activate_phone()
        good = self.base_report()
        self.assertEqual((204, b""), self.report(good))
        summary = self.summary()
        self.assertEqual(good, summary["latest"])
        self.assertEqual("ok", summary["state"])
        checks = [
            lambda r: r.update(v=True),
            lambda r: r.update(v=2),
            lambda r: r.update(checked=0),
            lambda r: r.update(checked=True),
            lambda r: r.update(checked=1.5),
            lambda r: r.update(checked=10 ** 15),
            lambda r: r.update(scheduled=1),
            lambda r: r.update(extra=1),
            lambda r: r.update(issues=["stale"]),
            lambda r: r.update(issues=["other", "other"]),
            lambda r: r.update(issues=["nope"]),
            lambda r: r.update(hosts=r["hosts"][:-1]),
            lambda r: r.update(hosts=r["hosts"] + [r["hosts"][0]]),
            lambda r: r["hosts"][0].update(total=True),
            lambda r: r["hosts"][0].update(total=-1),
            lambda r: r["hosts"][0].update(free=1.5),
            lambda r: r["hosts"][0].update(free=r["hosts"][0]["total"] + 1),
            lambda r: r["hosts"][5].update(free=r["hosts"][5]["total"] + 1),
            lambda r: r["hosts"][0].update(mem=True),
            lambda r: r["hosts"][0].update(mem=-0.1),
            lambda r: r["hosts"][0].update(mem="8192"),
            lambda r: r["hosts"][0].update(avail=float("nan")),
            lambda r: r["hosts"][0].update(avail=r["hosts"][0]["mem"] + 0.01),
            lambda r: r["hosts"][0].update(load=True),
            lambda r: r["hosts"][0].update(load=-0.1),
            lambda r: r["hosts"][0].update(load=101),
            lambda r: r["hosts"][0].update(logs=True),
            lambda r: r["hosts"][0].update(logs=-1),
            lambda r: r["hosts"][0].update(checks=1.5),
            lambda r: r["hosts"][0].update(maintainedAt=0),
            lambda r: r["hosts"][0].update(maintainedAt=1.5),
            lambda r: r["hosts"][0].update(maintainedAt=10 ** 15),
            lambda r: r["hosts"][0].update(reachable=1),
            lambda r: r["hosts"][0].update(issues=["other", "other"]),
            lambda r: r["hosts"][0].update(extra="x"),
            lambda r: r["hosts"][0]["defender"].update(running=1),
            lambda r: r["hosts"][0]["defender"].update(realtime=1),
            lambda r: r["hosts"][0]["defender"].update(cpu=True),
            lambda r: r["hosts"][0]["defender"].update(cpu=-0.1),
            lambda r: r["hosts"][0]["defender"].update(cpu=101),
            lambda r: r["hosts"][0]["defender"].update(working=True),
            lambda r: r["hosts"][0]["defender"].update(working=-1.5),
            lambda r: r["hosts"][0]["defender"].update(working=float("inf")),
            lambda r: r["hosts"][0]["defender"].update(extra=1),
            lambda r: r["hosts"][1].update(defender={"running": True}),
            lambda r: r["hosts"][1].update(services=[{"id": "web", "state": "up"}] * 33),
            lambda r: r["hosts"][0].update(services=[{"id": "web", "state": "up"},
                                                     {"id": "web", "state": "down"}]),
            lambda r: r["hosts"][0].update(services=[{"id": "web", "state": "on"}]),
            lambda r: r["hosts"][0].update(services=[{"id": "web", "state": "up", "x": 1}]),
            lambda r: r["hosts"][5].update(mem=1),
            lambda r: r["hosts"][5].update(load=1),
            lambda r: r["hosts"][5].update(services=[]),
            lambda r: r["hosts"][5].update(extra=1),
            lambda r: r["backups"][0].update(host="nas"),
            lambda r: r["backups"][0].update(group="book"),
            lambda r: r["backups"][0].update(mode="hourly"),
            lambda r: r["backups"][0].update(versions=1.0),
            lambda r: r["backups"][0].update(pending=True),
            lambda r: r["backups"][0].update(failed=0),
            lambda r: r["backups"][0].update(empty=0),
            lambda r: r["backups"][0].update(days=-1),
            lambda r: r["backups"][0].update(days=1.5),
            lambda r: r["backups"][0].update(collectedAt=0),
            lambda r: r["backups"][0].update(uploadedAt=1.5),
            lambda r: r["backups"][0].update(uploadedAt=10 ** 15),
            lambda r: r["backups"][0].update(extra=1),
            lambda r: r["backups"].__setitem__(slice(None), r["backups"] * 20),
            lambda r: r.update(backupAt=0),
            lambda r: r.update(backupAt=10 ** 15),
            lambda r: r.update(drillAt=True),
            lambda r: r.update(extra=1),
        ]
        for index, mutate in enumerate(checks):
            bad = copy.deepcopy(good)
            mutate(bad)
            self.assertEqual(400, self.report(bad)[0], index)
        # All valid optional fields and decimal/integer forms roundtrip exactly.
        full = copy.deepcopy(good)
        ca = full["hosts"][0]
        ca.update({"journal": 2.75, "cap": 512.25, "containers": 3, "pending": 2,
                   "rotated": 4, "verified": 7, "emptyBooks": 1,
                   "maintainedAt": self.now() - 100, "freedBytes": 2048,
                   "retained": 9, "load": 99.5, "mem": 8192.5, "avail": 3200.25})
        ca["defender"]["working"] = 37.0
        full["hosts"][1]["services"] = [
            {"id": "other", "state": "down"}, {"id": "sync", "state": "unknown"},
            {"id": "backup", "state": "unexpected"},
        ]
        full["checked"] = self.now() + 1
        self.assertEqual(204, self.report(full)[0])
        self.assertEqual(full, self.summary()["latest"])

    def test_list_and_unhashable_enum_values_are_400(self):
        self.activate_phone()
        good = self.base_report()
        mutations = [
            lambda r: r.update(v=[]),
            lambda r: r.update(checked=[]),
            lambda r: r.update(scheduled=[]),
            lambda r: r.update(hosts={}),
            lambda r: r["hosts"][0].update(id=["ca"]),
            lambda r: r["hosts"][0].update(id={"id": "ca"}),
            lambda r: r["hosts"][0].update(issues=[["disk"]]),
            lambda r: r.update(issues=[{"code": "disk"}]),
            lambda r: r["hosts"][0].update(services=[{"id": ["web"], "state": "up"}]),
            lambda r: r["hosts"][0].update(services=[{"id": "web", "state": ["up"]}]),
            lambda r: r["backups"][0].update(host=["ca"]),
            lambda r: r["backups"][0].update(group={"group": "site"}),
            lambda r: r["backups"][0].update(mode=["daily"]),
            lambda r: r["hosts"][0].update(mem=[8192]),
            lambda r: r["hosts"][0]["defender"].update(working=["37.0"]),
        ]
        for index, mutate in enumerate(mutations):
            bad = copy.deepcopy(good)
            mutate(bad)
            code, raw = self.report(bad)
            self.assertEqual(400, code, (index, raw))
            self.assertNotIn(b"unavailable", raw)
        # Nothing valid was written.
        self.assertEqual("unconfigured", self.summary()["state"])

    def test_dedupe_conflict_late_replay_no_events_or_state_refresh(self):
        self.activate_phone()
        t0 = self.now()
        first = self.base_report(t0)
        self.assertEqual(204, self.report(first)[0])
        # Same checked + same canonical content with new nonce/time: idempotent.
        before = self.summary()
        self.assertEqual(204, self.report(first)[0])
        after = self.summary()
        self.assertEqual(before["events"], after["events"])
        self.assertEqual(before["cursor"], after["cursor"])
        self.assertEqual(first, after["latest"])
        # Same checked + different content: conflict.
        changed = copy.deepcopy(first)
        changed["hosts"][0]["issues"] = ["disk"]
        self.assertEqual(409, self.report(changed)[0])
        # A late snapshot containing an issue only fills history, never events.
        late = self.base_report(t0 - 3600)
        late["hosts"][0]["issues"] = ["offline"]
        self.assertEqual(204, self.report(late)[0])
        summary = self.summary()
        self.assertEqual(first, summary["latest"])
        self.assertEqual([], summary["events"])
        history = self.history("ca")
        self.assertEqual(2, len(history["points"]))
        self.assertEqual("issue", history["points"][0]["state"])
        self.assertEqual("ok", history["points"][1]["state"])
        # Late duplicate / late conflict.
        self.assertEqual(204, self.report(late)[0])
        late_bad = copy.deepcopy(late)
        late_bad["hosts"][1]["issues"] = ["load"]
        self.assertEqual(409, self.report(late_bad)[0])
        # Late snapshot cannot refresh stale timer.
        self.fake_now[0] = t0 + 5000
        self.assertEqual(204, self.report(self.base_report(t0 - 300))[0])
        self.fake_now[0] = t0 + 5401
        stale = self.summary()
        self.assertEqual("stale", stale["state"])
        open_stale = [e for e in stale["events"] if e["code"] == "stale" and e["phase"] == "open"]
        self.assertEqual(1, len(open_stale))
        self.assertEqual(t0 + 5400, open_stale[0]["since"])

    def test_stale_recovery_and_retroactive_replay(self):
        self.activate_phone()
        t0 = self.now()
        self.assertEqual(204, self.report(self.base_report(t0))[0])
        self.fake_now[0] = t0 + 6000
        fresh = self.base_report(t0 + 6000)
        self.assertEqual(204, self.report(fresh)[0])
        summary = self.summary()
        self.assertEqual("ok", summary["state"])
        events = self.events(0)["events"]
        stale = [e for e in events if e["code"] == "stale"]
        self.assertEqual(["open", "recovered"], [e["phase"] for e in stale])
        self.assertEqual(t0 + 5400, stale[0]["since"])
        self.assertEqual(stale[0]["seq"] + 1, stale[1]["seq"])
        self.assertEqual(stale[0]["since"], stale[1]["since"])
        # A late sample after stale does not recover stale or add events.
        self.fake_now[0] = t0 + 12100
        self.assertEqual("stale", self.summary()["state"])
        self.assertEqual(204, self.report(self.base_report(t0 + 5000))[0])
        self.assertEqual("stale", self.summary()["state"])

    def test_stale_is_based_on_real_checked_time_and_boundary(self):
        self.activate_phone()
        now = self.now()
        old = now - ops.STALE_AFTER - 1
        self.assertEqual(204, self.report(self.base_report(old))[0])
        summary = self.summary()
        self.assertEqual("stale", summary["state"])
        self.assertEqual(old, summary["latest"]["checked"])
        stale = [e for e in summary["events"] if e["code"] == "stale" and e["phase"] == "open"]
        self.assertEqual(1, len(stale))
        self.assertEqual(old + ops.STALE_AFTER, stale[0]["since"])
        # A valid fresh sample within the threshold recovers stale.
        fresh = now + 1
        self.assertEqual(204, self.report(self.base_report(fresh))[0])
        self.assertEqual("ok", self.summary()["state"])
        # Exactly 5400 seconds old still is not stale; 5401 is.
        self.fake_now[0] = fresh + ops.STALE_AFTER
        self.assertEqual("ok", self.summary()["state"])
        self.fake_now[0] = fresh + ops.STALE_AFTER + 1
        self.assertEqual("stale", self.summary()["state"])

    def test_newer_but_still_stale_sample_does_not_fabricate_recovery(self):
        self.activate_phone()
        t0 = self.now()
        self.assertEqual(204, self.report(self.base_report(t0))[0])
        self.fake_now[0] = t0 + 12000
        # Newer than the previous sample, but itself 6000s old relative to server now.
        self.assertEqual(204, self.report(self.base_report(t0 + 6000))[0])
        summary = self.summary()
        self.assertEqual("stale", summary["state"])
        self.assertEqual(t0 + 6000, summary["latest"]["checked"])
        stale = [e for e in self.events(0)["events"] if e["code"] == "stale"]
        self.assertEqual(["open"], [e["phase"] for e in stale])
        self.assertEqual(t0 + 5400, stale[0]["since"])
        # Only a sample within the stale window actually recovers.
        self.assertEqual(204, self.report(self.base_report(t0 + 12000))[0])
        self.assertEqual("ok", self.summary()["state"])
        recovered = [e for e in self.events(0)["events"]
                     if e["code"] == "stale" and e["phase"] == "recovered"]
        self.assertEqual(1, len(recovered))
        self.assertEqual(t0 + 5400, recovered[0]["since"])

    def test_clock_89_90_91_minutes_marks_only_reporter_stale(self):
        self.activate_phone()
        t0 = self.now()
        self.assertEqual(204, self.report(self.base_report(t0))[0])
        for minutes, expected in ((89, "ok"), (90, "ok"), (91, "stale")):
            self.fake_now[0] = t0 + minutes * 60
            summary = self.summary()
            self.assertEqual(expected, summary["state"], minutes)
            if minutes < 91:
                self.assertEqual([], summary["events"])
            else:
                # A stopped reporter creates one fleet stale event, never five
                # invented host offline events for the computers that stopped
                # sending their samples.
                self.assertEqual([("fleet", "stale", "open")],
                                 [(e["host"], e["code"], e["phase"])
                                  for e in summary["events"]])

    def test_host_fault_is_distinct_from_reporter_stale(self):
        self.activate_phone()
        t0 = self.now()
        report = self.base_report(t0)
        gz = next(h for h in report["hosts"] if h["id"] == "gz")
        gz["reachable"] = False
        gz["issues"] = []
        self.assertEqual(204, self.report(report)[0])
        for minutes, expected in ((89, "issue"), (90, "issue"), (91, "stale")):
            self.fake_now[0] = t0 + minutes * 60
            summary = self.summary()
            self.assertEqual(expected, summary["state"], minutes)
            events = {(e["host"], e["code"], e["phase"]) for e in summary["events"]}
            self.assertIn(("gz", "offline", "open"), events)
            self.assertEqual(minutes >= 91, ("fleet", "stale", "open") in events)
            self.assertEqual(1, sum(e["code"] == "offline" for e in summary["events"]))

    def test_stale_newer_report_cannot_recover_host_events(self):
        self.activate_phone()
        t0 = self.now()
        report = self.base_report(t0)
        gz = next(h for h in report["hosts"] if h["id"] == "gz")
        gz["reachable"] = False
        gz["issues"] = []
        self.assertEqual(204, self.report(report)[0])
        self.fake_now[0] = t0 + 12000
        newer_stale = self.base_report(t0 + 6000)
        self.assertEqual(204, self.report(newer_stale)[0])
        summary = self.summary()
        self.assertEqual("stale", summary["state"])
        events = [(e["host"], e["code"], e["phase"]) for e in summary["events"]]
        self.assertIn(("gz", "offline", "open"), events)
        self.assertNotIn(("gz", "offline", "recovered"), events)
        # Only a fresh sample (inside the 90-minute window) can recover it.
        fresh = self.base_report(t0 + 12000)
        self.assertEqual(204, self.report(fresh)[0])
        recovered = {(e["host"], e["code"], e["phase"])
                     for e in self.events(0)["events"]}
        self.assertIn(("gz", "offline", "recovered"), recovered)
        self.assertIn(("fleet", "stale", "recovered"), recovered)

    def test_backlog_sample_after_stale_open_keeps_since_until_current_sample(self):
        self.activate_phone()
        t0 = self.now()
        self.assertEqual(204, self.report(self.base_report(t0))[0])
        # Server observes stale at t0+7800 and keeps the original incident since.
        self.fake_now[0] = t0 + 7800
        self.assertTrue(self.app.ops.maintenance())
        stale_summary = self.summary()
        self.assertEqual("stale", stale_summary["state"])
        # A queued sample collected at t0+1800 is newer than t0 but already
        # expired at server time t0+7800; it must not close or reopen stale.
        self.assertEqual(204, self.report(self.base_report(t0 + 1800))[0])
        self.assertEqual("stale", self.summary()["state"])
        stale = [e for e in self.events(0)["events"] if e["code"] == "stale"]
        self.assertEqual(["open"], [e["phase"] for e in stale])
        self.assertEqual(t0 + 5400, stale[0]["since"])
        # Only a current fresh sample recovers, preserving the original since.
        self.assertEqual(204, self.report(self.base_report(t0 + 7800))[0])
        self.assertEqual("ok", self.summary()["state"])
        stale = [e for e in self.events(0)["events"] if e["code"] == "stale"]
        self.assertEqual(["open", "recovered"], [e["phase"] for e in stale])
        self.assertEqual(t0 + 5400, stale[0]["since"])
        self.assertEqual(stale[0]["since"], stale[1]["since"])

    def test_late_history_backfill_never_recovers_active_event(self):
        self.activate_phone()
        t0 = self.now()
        first = self.base_report(t0)
        first["hosts"][0]["issues"] = ["disk"]
        self.assertEqual(204, self.report(first)[0])
        # Older healthy-looking snapshot backfills an hour but cannot close the open event.
        late = self.base_report(t0 - 3600)
        self.assertEqual(204, self.report(late)[0])
        summary = self.summary()
        self.assertEqual("issue", summary["state"])
        self.assertEqual(first, summary["latest"])
        disk = [e for e in self.events(0)["events"]
                if e["host"] == "ca" and e["code"] == "disk"]
        self.assertEqual(["open"], [e["phase"] for e in disk])
        history = self.history("ca")
        self.assertEqual(2, len(history["points"]))
        self.assertEqual("ok", history["points"][0]["state"])
        self.assertEqual("issue", history["points"][1]["state"])

    def test_very_old_late_snapshot_is_noop_and_huge_length_is_413(self):
        self.activate_phone()
        t0 = self.now()
        self.assertEqual(204, self.report(self.base_report(t0))[0])
        ancient = t0 - ops.RETENTION - 3600
        old = self.base_report(ancient)
        old["hosts"][0]["issues"] = ["disk"]
        self.assertEqual(204, self.report(old)[0])
        self.assertEqual([], self.events(0)["events"])
        history = self.history("ca")
        self.assertEqual(1, len(history["points"]))
        self.assertEqual(t0, history["points"][0]["checked"])
        # Oversized declared Content-Length is 413 before auth.
        body, headers = self.signed_report(self.base_report(t0 + 60))
        env = {}
        setup_testing_defaults(env)
        env.update({
            "PATH_INFO": "/pulse-edge/ops/v1/report",
            "REQUEST_METHOD": "POST",
            "CONTENT_LENGTH": "999999999999999999",
            "wsgi.input": io.BytesIO(body),
            "wsgi.url_scheme": "https",
            "CONTENT_TYPE": "application/json",
            "REMOTE_ADDR": "127.0.0.1",
        })
        for key, value in headers.items():
            if key.lower() != "content-type":
                env["HTTP_" + key.upper().replace("-", "_")] = value
        response = []
        b"".join(self.app(env, lambda s, h: response.extend([s, dict(h)])))
        self.assertEqual(413, int(response[0][:3]))

    def run_ok(self):
        self.activate_phone()
        self.assertEqual(204, self.report(self.base_report(self.now()))[0])

    def report_at(self, checked, mutate=None):
        report = self.base_report(checked)
        if mutate is not None:
            mutate(report)
        self.fake_now[0] = checked
        code, data = self.report(report)
        self.assertEqual((204, b""), (code, data))
        return report

    def test_explicit_issues_services_offline_and_recovery(self):
        self.activate_phone()
        t0 = self.now()
        first = self.base_report(t0)
        first["hosts"][0]["issues"] = ["disk"]
        first["hosts"][1]["services"] = [
            {"id": "database", "state": "down"}, {"id": "sync", "state": "unknown"},
            {"id": "notify", "state": "unexpected"},
        ]
        first["hosts"][2]["reachable"] = False
        self.assertEqual(204, self.report(first)[0])
        open_events = self.events(0)["events"]
        keys = {(e["host"], e["code"], e.get("service"), e["phase"]) for e in open_events}
        self.assertIn(("ca", "disk", None, "open"), keys)
        self.assertIn(("gz", "service", "database", "open"), keys)
        self.assertIn(("gz", "service", "notify", "open"), keys)
        self.assertNotIn("sync", {e.get("service") for e in open_events if e["host"] == "gz"})
        self.assertIn(("seoul", "offline", None, "open"), keys)
        # Unreachable host must not recover its existing dependent event.
        second = self.base_report(t0 + 1200)
        second["hosts"][2]["reachable"] = False
        second["hosts"][0]["issues"] = ["disk"]
        second["hosts"][1]["services"] = [
            {"id": "database", "state": "up"}, {"id": "notify", "state": "up"},
            {"id": "sync", "state": "unknown"},
        ]
        self.assertEqual(204, self.report(second)[0])
        summary = self.summary()
        self.assertEqual("issue", summary["state"])
        events = self.events(0)["events"]
        rec = {(e["host"], e["code"], e.get("service")) for e in events if e["phase"] == "recovered"}
        self.assertIn(("gz", "service", "database"), rec)
        self.assertIn(("gz", "service", "notify"), rec)
        self.assertNotIn(("ca", "disk", None), rec)
        self.assertNotIn(("seoul", "offline", None), rec)
        # Duplicate report/ids do not create repeated events.
        third = self.base_report(t0 + 2400)
        third["hosts"][2]["reachable"] = True
        self.assertEqual(204, self.report(third)[0])
        events3 = self.events(0)["events"]
        seoul_offline = [e for e in events3 if e["host"] == "seoul" and e["code"] == "offline"]
        self.assertEqual(["open", "recovered"], [e["phase"] for e in seoul_offline])
        # Fleet explicit issues use host=fleet.
        fourth = self.base_report(t0 + 3600)
        fourth["issues"] = ["backup_failed", "clock"]
        self.assertEqual(204, self.report(fourth)[0])
        fleet = [e for e in self.events(0)["events"]
                 if e["host"] == "fleet" and e["phase"] == "open"]
        self.assertIn("backup_failed", {e["code"] for e in fleet})
        self.assertIn("clock", {e["code"] for e in fleet})

    def test_sustained_memory_load_disk_nas_and_log(self):
        self.activate_phone()
        t0 = self.now()
        # Single low sample does not open; a second low sample 15-90 min later opens.
        first = self.base_report(t0)
        first["hosts"][0]["mem"] = 1000
        first["hosts"][0]["avail"] = 50
        first["hosts"][1]["load"] = 2.0
        first["hosts"][2]["total"] = 100000000000
        first["hosts"][2]["free"] = 1000000000
        first["hosts"][5]["total"] = 1000000000000
        first["hosts"][5]["free"] = 50000000000
        first["hosts"][3]["logs"] = 10.0
        self.assertEqual(204, self.report(first)[0])
        self.assertEqual([], self.events(0)["events"])
        second = copy.deepcopy(first)
        second["checked"] = t0 + 1200
        second["hosts"][3]["logs"] = 50.0
        self.fake_now[0] = t0 + 1200
        self.assertEqual(204, self.report(second)[0])
        opens = [e for e in self.events(0)["events"] if e["phase"] == "open"]
        keys = {(e["host"], e["code"]) for e in opens}
        self.assertIn(("ca", "memory"), keys)
        self.assertIn(("gz", "load"), keys)
        self.assertIn(("seoul", "disk"), keys)
        self.assertIn(("nas", "nas"), keys)
        self.assertIn(("tw", "log"), keys)
        for event in opens:
            self.assertEqual(t0, event["since"])
            self.assertEqual(t0 + 1200, event["at"])
        self.assertEqual("issue", self.history("ca")["points"][-1]["state"])
        # Normal samples recover with new seq and original since.
        third = self.base_report(t0 + 2400)
        self.fake_now[0] = t0 + 2400
        self.assertEqual(204, self.report(third)[0])
        events = self.events(0)["events"]
        rec = [e for e in events if e["phase"] == "recovered"]
        self.assertEqual({("ca", "memory"), ("gz", "load"), ("seoul", "disk"),
                          ("nas", "nas"), ("tw", "log")},
                         {(e["host"], e["code"]) for e in rec})
        for event in rec:
            self.assertEqual(t0, event["since"])
            self.assertEqual(t0 + 2400, event["at"])
        # Gap shorter than 15 minutes or longer than 90 minutes cannot open.
        base_time = t0 + 3600
        for gap in (899, 5401):
            if gap == 5401:
                normal = self.base_report(base_time)
                self.fake_now[0] = base_time
                self.assertEqual(204, self.report(normal)[0])
                base_time += 1200
            start = copy.deepcopy(first)
            start["checked"] = base_time
            start["hosts"][4]["avail"] = 50
            start["hosts"][4]["mem"] = 1000
            self.fake_now[0] = base_time
            self.assertEqual(204, self.report(start)[0])
            end = copy.deepcopy(start)
            end["checked"] = base_time + gap
            self.fake_now[0] = end["checked"]
            self.assertEqual(204, self.report(end)[0])
            recent = [e for e in self.events(0)["events"]
                      if e["host"] == "west" and e["code"] == "memory"
                      and e["phase"] == "open"]
            self.assertEqual([], recent)
            base_time = end["checked"] + 1200

    def test_missing_or_zero_metrics_never_recover_sustained_event(self):
        self.activate_phone()
        t0 = self.now()
        first = self.base_report(t0)
        first["hosts"][0]["mem"] = 1000.0
        first["hosts"][0]["avail"] = 50.5
        self.assertEqual(204, self.report(first)[0])
        second = self.base_report(t0 + 1200)
        second["hosts"][0]["mem"] = 1000.0
        second["hosts"][0]["avail"] = 50.5
        self.fake_now[0] = t0 + 1200
        self.assertEqual(204, self.report(second)[0])
        opens = [e for e in self.events(0)["events"]
                 if e["host"] == "ca" and e["code"] == "memory" and e["phase"] == "open"]
        self.assertEqual(1, len(opens))
        # A report with zero totals and another with omitted metrics give no
        # healthy measurement evidence; neither may close the active event.
        zero = self.base_report(t0 + 2400)
        zero["hosts"][0].update({"mem": 0, "avail": 0})
        self.fake_now[0] = t0 + 2400
        self.assertEqual(204, self.report(zero)[0])
        missing = self.base_report(t0 + 3600)
        del missing["hosts"][0]["mem"]
        del missing["hosts"][0]["avail"]
        self.fake_now[0] = t0 + 3600
        self.assertEqual(204, self.report(missing)[0])
        rec = [e for e in self.events(0)["events"]
               if e["host"] == "ca" and e["code"] == "memory" and e["phase"] == "recovered"]
        self.assertEqual([], rec)
        normal = self.base_report(t0 + 4800)
        self.fake_now[0] = t0 + 4800
        self.assertEqual(204, self.report(normal)[0])
        rec = [e for e in self.events(0)["events"]
               if e["host"] == "ca" and e["code"] == "memory" and e["phase"] == "recovered"]
        self.assertEqual(1, len(rec))

    def test_backup_rules_empty_book_and_daily_timeout(self):
        self.activate_phone()
        t0 = self.now()
        first = self.base_report(t0)
        # Empty book backup never alerts, even without timestamps.
        first["backups"][1] = {
            "host": "gz", "group": "library", "mode": "book",
            "versions": 0, "pending": 0, "failed": False, "empty": True,
        }
        # Explicit failed backup (non-empty).
        first["backups"][2]["failed"] = True
        # Daily backup uploaded > 30 hours ago.
        first["backups"][0]["uploadedAt"] = t0 - 31 * 3600
        first["backups"][0]["collectedAt"] = t0 - 100
        # Top-level backup program > 90 minutes old.
        first["backupAt"] = t0 - 91 * 60
        # Manual/release/change are not daily timeout even old.
        first["backups"][3].update({"mode": "manual", "uploadedAt": t0 - 99 * 3600,
                                    "collectedAt": t0 - 99 * 3600})
        first["backups"][4].update({"mode": "release", "uploadedAt": t0 - 99 * 3600})
        self.assertEqual(204, self.report(first)[0])
        opens0 = {e["code"] for e in self.events(0)["events"] if e["phase"] == "open"}
        # First sample only opens explicit failure; sustained rules need two samples.
        self.assertIn("backup_failed", opens0)
        self.assertNotIn("backup_late", opens0)
        second = copy.deepcopy(first)
        second["checked"] = t0 + 1200
        second["backupAt"] = t0 + 1200 - 91 * 60
        second["backups"][0]["uploadedAt"] = t0 + 1200 - 31 * 3600
        self.fake_now[0] = t0 + 1200
        self.assertEqual(204, self.report(second)[0])
        open_events = [e for e in self.events(0)["events"] if e["phase"] == "open"]
        late = [e for e in open_events if e["code"] == "backup_late"]
        self.assertIn(("fleet", None), {(e["host"], e.get("group")) for e in late})
        self.assertIn(("ca", "site"), {(e["host"], e.get("group")) for e in late})
        self.assertFalse(any(e["host"] == "gz" and e["group"] == "library" for e in late))
        self.assertFalse(any(e["host"] in ("tw", "west") for e in late))
        # Fresh backup data recovers both late events and failed event.
        third = self.base_report(t0 + 2400)
        self.fake_now[0] = t0 + 2400
        self.assertEqual(204, self.report(third)[0])
        recovered = [e for e in self.events(0)["events"] if e["phase"] == "recovered"]
        rec_keys = {(e["host"], e["code"], e.get("group")) for e in recovered}
        self.assertIn(("fleet", "backup_late", None), rec_keys)
        self.assertIn(("ca", "backup_late", "site"), rec_keys)
        self.assertIn(("seoul", "backup_failed", "rss"), rec_keys)
        self.assertEqual("ok", self.summary()["state"])

    def test_backup_timeout_covers_daily_rights_and_valid_book(self):
        self.activate_phone()
        t0 = self.now()
        first = self.base_report(t0)
        first["backups"] = [
            {"host": "ca", "group": "site", "mode": "daily", "versions": 5,
             "pending": 0, "failed": False, "empty": False,
             "uploadedAt": t0 - 31 * 3600},
            {"host": "tw", "group": "identity", "mode": "rights", "versions": 1,
             "pending": 0, "failed": False, "empty": False,
             "uploadedAt": t0 - 31 * 3600},
            {"host": "gz", "group": "apps", "mode": "book", "versions": 2,
             "pending": 0, "failed": False, "empty": False,
             "uploadedAt": t0 - 31 * 3600},
            {"host": "gz", "group": "library", "mode": "book", "versions": 0,
             "pending": 0, "failed": True, "empty": True},
            {"host": "seoul", "group": "rss", "mode": "change", "versions": 1,
             "pending": 0, "failed": False, "empty": False,
             "uploadedAt": t0 - 99 * 3600},
            {"host": "west", "group": "conf", "mode": "manual", "versions": 1,
             "pending": 0, "failed": False, "empty": False,
             "uploadedAt": t0 - 99 * 3600},
            {"host": "west", "group": "release", "mode": "release", "versions": 1,
             "pending": 0, "failed": False, "empty": False,
             "uploadedAt": t0 - 99 * 3600},
        ]
        self.assertEqual(204, self.report(first)[0])
        opens0 = [e for e in self.events(0)["events"] if e["phase"] == "open"]
        failed0 = {(e["host"], e.get("group")) for e in opens0
                   if e["code"] == "backup_failed"}
        self.assertIn(("gz", "library"), failed0)
        self.assertFalse(any(e["code"] == "backup_late" for e in opens0))
        # Second consecutive sample: only daily, rights and valid-version book
        # become overdue; empty book never opens backup_late, explicit failed stays.
        second = copy.deepcopy(first)
        second["checked"] = t0 + 1200
        second["backupAt"] = t0 + 1200 - 600
        self.fake_now[0] = t0 + 1200
        self.assertEqual(204, self.report(second)[0])
        opens1 = [e for e in self.events(0)["events"] if e["phase"] == "open"]
        late = {(e["host"], e.get("group")) for e in opens1
                if e["code"] == "backup_late"}
        self.assertEqual({("ca", "site"), ("tw", "identity"), ("gz", "apps")}, late)
        self.assertNotIn(("gz", "library"), late)
        self.assertFalse(any(e["host"] == "seoul" and e["code"] == "backup_late"
                             for e in opens1))
        self.assertFalse(any(e["host"] == "west" and e["code"] == "backup_late"
                             for e in opens1))
        # Fresh successful uploads for the eligible modes and cleared failed flag
        # recover exactly the matching events.
        third = copy.deepcopy(second)
        third["checked"] = t0 + 2400
        third["backupAt"] = t0 + 2400 - 600
        for backup in third["backups"]:
            if backup["group"] == "library":
                backup["failed"] = False
            elif backup["mode"] in ("daily", "rights", "book"):
                backup["uploadedAt"] = t0 + 2400 - 600
        self.fake_now[0] = t0 + 2400
        self.assertEqual(204, self.report(third)[0])
        recovered = [e for e in self.events(0)["events"] if e["phase"] == "recovered"]
        rec_late = {(e["host"], e.get("group")) for e in recovered
                    if e["code"] == "backup_late"}
        self.assertEqual({("ca", "site"), ("tw", "identity"), ("gz", "apps")}, rec_late)
        rec_failed = {(e["host"], e.get("group")) for e in recovered
                      if e["code"] == "backup_failed"}
        self.assertIn(("gz", "library"), rec_failed)
        self.assertEqual("ok", self.summary()["state"])

    def test_legacy_backup_without_uploaded_at_uses_collected_expiry_only(self):
        self.activate_phone()
        t0 = self.now()
        first = self.base_report(t0)
        first["backups"] = [
            {"host": "ca", "group": "site", "mode": "daily", "versions": 5,
             "pending": 0, "failed": False, "empty": False,
             "collectedAt": t0 - 31 * 3600},
            {"host": "gz", "group": "apps", "mode": "book", "versions": 2,
             "pending": 0, "failed": False, "empty": False,
             "collectedAt": t0 - 31 * 3600},
        ]
        self.assertEqual(204, self.report(first)[0])
        self.assertEqual([], self.events(0)["events"])
        second = copy.deepcopy(first)
        second["checked"] = t0 + 1200
        second["backupAt"] = t0 + 1200 - 600
        for backup in second["backups"]:
            backup["collectedAt"] = t0 + 1200 - 31 * 3600
        self.fake_now[0] = t0 + 1200
        self.assertEqual(204, self.report(second)[0])
        opens = {(e["host"], e.get("group")) for e in self.events(0)["events"]
                 if e["code"] == "backup_late" and e["phase"] == "open"}
        self.assertEqual({("ca", "site"), ("gz", "apps")}, opens)
        # A fresh collectedAt today without uploadedAt is not upload success:
        # it must not close the active overdue events.
        third = copy.deepcopy(second)
        third["checked"] = t0 + 3600
        third["backupAt"] = t0 + 3600 - 600
        for backup in third["backups"]:
            backup["collectedAt"] = t0 + 3600
            backup["presentAt"] = t0 + 3600
            backup["verifiedAt"] = t0 + 3600
        self.fake_now[0] = t0 + 3600
        self.assertEqual(204, self.report(third)[0])
        self.assertEqual("issue", self.summary()["state"])
        rec = [e for e in self.events(0)["events"]
               if e["code"] == "backup_late" and e["phase"] == "recovered"]
        self.assertEqual([], rec)
        # A recent uploadedAt is real success evidence even if collectedAt is old.
        fourth = copy.deepcopy(third)
        fourth["checked"] = t0 + 4800
        fourth["backupAt"] = t0 + 4800 - 600
        for backup in fourth["backups"]:
            backup["collectedAt"] = t0 + 4800 - 99 * 3600
            backup["uploadedAt"] = t0 + 4800 - 600
        self.fake_now[0] = t0 + 4800
        self.assertEqual(204, self.report(fourth)[0])
        rec = [e for e in self.events(0)["events"]
               if e["code"] == "backup_late" and e["phase"] == "recovered"]
        self.assertEqual({("ca", "site"), ("gz", "apps")},
                         {(e["host"], e.get("group")) for e in rec})
        self.assertEqual("ok", self.summary()["state"])

    def test_backup_upload_proof_rejects_future_and_non_upload_evidence(self):
        self.activate_phone()
        t0 = self.now()
        first = self.base_report(t0)
        first["backupAt"] = t0 - 91 * 60
        first["backups"][0]["uploadedAt"] = t0 - 31 * 3600
        self.assertEqual(204, self.report(first)[0])
        second = copy.deepcopy(first)
        second["checked"] = t0 + 1200
        second["backupAt"] = t0 + 1200 - 91 * 60
        second["backups"][0]["uploadedAt"] = t0 + 1200 - 31 * 3600
        self.fake_now[0] = t0 + 1200
        self.assertEqual(204, self.report(second)[0])
        opens = [e for e in self.events(0)["events"]
                 if e["code"] == "backup_late" and e["phase"] == "open"]
        self.assertEqual({("ca", "site"), ("fleet", None)},
                         {(e["host"], e.get("group")) for e in opens})
        # Future upload time, present-at, verified-at, and future top-level
        # backupAt are not upload proof and cannot recover active overdue events.
        third = copy.deepcopy(second)
        third["checked"] = t0 + 2400
        third["backupAt"] = t0 + 2400 + 600
        third["backups"][0].update(uploadedAt=t0 + 99999, presentAt=t0 + 2400,
                                   verifiedAt=t0 + 2400)
        self.fake_now[0] = t0 + 2400
        self.assertEqual(204, self.report(third)[0])
        self.assertEqual("issue", self.summary()["state"])
        self.assertEqual([], [e for e in self.events(0)["events"]
                              if e["code"] == "backup_late" and e["phase"] == "recovered"])
        # A fresh uploadedAt and fresh top-level backupAt recover both events.
        fourth = copy.deepcopy(third)
        fourth["checked"] = t0 + 3600
        fourth["backupAt"] = t0 + 3600 - 600
        fourth["backups"][0]["uploadedAt"] = t0 + 3600 - 600
        fourth["backups"][0]["presentAt"] = t0 + 3600
        fourth["backups"][0]["verifiedAt"] = t0 + 3600
        self.fake_now[0] = t0 + 3600
        self.assertEqual(204, self.report(fourth)[0])
        rec = {(e["host"], e.get("group")) for e in self.events(0)["events"]
               if e["code"] == "backup_late" and e["phase"] == "recovered"}
        self.assertEqual({("ca", "site"), ("fleet", None)}, rec)
        self.assertEqual("ok", self.summary()["state"])

    def test_events_pagination_summary_and_history_shapes(self):
        self.activate_phone()
        t0 = (self.now() // 3600) * 3600 + 60
        self.fake_now[0] = t0
        first = self.base_report(t0)
        first["issues"] = list(ops.FAULT_CODES)
        for host in first["hosts"]:
            host["issues"] = list(ops.FAULT_CODES)
        first["hosts"][0]["issues"] = ["other"]
        first["hosts"][1]["issues"] = ["other"]
        # Make many distinct service fault keys.
        first["hosts"][2]["services"] = [
            {"id": sid, "state": "down"} for sid in ops.SERVICES[:32]
        ]
        first["hosts"][3]["services"] = [
            {"id": sid, "state": "down"} for sid in ops.SERVICES[:32]
        ]
        self.assertEqual(204, self.report(first)[0])
        page0 = self.events(0)
        self.assertEqual(1, page0["v"])
        self.assertEqual(100, len(page0["events"]))
        self.assertTrue(page0["more"])
        seqs = [e["seq"] for e in page0["events"]]
        self.assertEqual(sorted(seqs), seqs)
        last = seqs[-1]
        page1 = self.events(last)
        self.assertFalse(page1["more"])
        self.assertTrue(all(e["seq"] > last for e in page1["events"]))
        self.assertEqual([], self.events(999999)["events"])
        summary = self.summary()
        self.assertEqual(page0["v"], summary["v"])
        self.assertIsInstance(summary["cursor"], int)
        # Summary only includes current open plus latest 30 recovered.
        second = self.base_report(t0 + 1200)
        second["hosts"][2]["services"] = [
            {"id": sid, "state": "up"} for sid in ops.SERVICES[:32]
        ]
        second["hosts"][3]["services"] = [
            {"id": sid, "state": "up"} for sid in ops.SERVICES[:32]
        ]
        self.fake_now[0] = t0 + 1200
        self.assertEqual(204, self.report(second)[0])
        summary2 = self.summary()
        opened = [e for e in summary2["events"] if e["phase"] == "open"]
        rec = [e for e in summary2["events"] if e["phase"] == "recovered"]
        self.assertLessEqual(len(rec), 30)
        self.assertEqual([], opened)
        # History hourly aggregation and optional fields.
        history = self.history("ca")
        self.assertEqual("ca", history["id"])
        self.assertEqual(1, len(history["points"]))
        point = history["points"][0]
        self.assertEqual(t0 + 1200, point["checked"])
        self.assertEqual("issue", point["state"])
        self.assertAlmostEqual(28.5, point["load"], places=4)
        self.assertAlmostEqual((8192 - 3200) * 100 / 8192, point["memoryPct"], places=1)
        self.assertAlmostEqual(50.0, point["diskPct"], places=2)
        nas = self.history("nas")
        self.assertNotIn("load", nas["points"][0])
        self.assertNotIn("memoryPct", nas["points"][0])
        self.assertIn("diskPct", nas["points"][0])

    def test_history_retention_720_cap_and_old_events(self):
        self.activate_phone()
        t0 = (self.now() // 3600) * 3600 + 60
        self.fake_now[0] = t0
        # Seed 800 hourly buckets and old/new events directly through the isolated ops DB.
        self.assertEqual(204, self.report(self.base_report(t0))[0])
        with closing(sqlite3.connect(self.app.ops.db)) as conn:
            for hour in range(800):
                checked = t0 - hour * 3600
                conn.execute(
                    "INSERT OR REPLACE INTO history(host,hour,checked,state,issue,load,memory_pct,disk_pct) "
                    "VALUES(?,?,?,?,?,?,?,?)",
                    ("ca", checked // 3600, checked, "ok", 0, 1.0, 2.0, 3.0),
                )
            old = t0 - ops.RETENTION - 5000
            conn.execute(
                "INSERT INTO events(seq,host,code,phase,since,at,service,grp) "
                "VALUES(?,?,?,?,?,?,?,?)", (9001, "ca", "other", "open", old, old, "", ""),
            )
            conn.execute(
                "INSERT INTO events(seq,host,code,phase,since,at,service,grp) "
                "VALUES(?,?,?,?,?,?,?,?)", (9002, "ca", "other", "recovered", old, old + 60, "", ""),
            )
            conn.execute(
                "INSERT INTO events(seq,host,code,phase,since,at,service,grp) "
                "VALUES(?,?,?,?,?,?,?,?)", (9003, "ca", "other", "open", t0 - 100, t0 - 100, "", ""),
            )
            conn.execute(
                "INSERT INTO active(host,code,service,grp,seq,since,origin) "
                "VALUES(?,?,?,?,?,?,?)", ("ca", "other", "", "", 9003, t0 - 100, "explicit"),
            )
            conn.execute("UPDATE meta SET v='9004' WHERE k='next_seq'")
            conn.commit()
        history = self.history("ca")
        self.assertEqual(720, len(history["points"]))
        self.assertTrue(all(p["checked"] >= t0 - ops.RETENTION for p in history["points"]))
        events = self.events(9000)
        seqs = [e["seq"] for e in events["events"]]
        self.assertEqual([9003], seqs)
        summary = self.summary()
        self.assertEqual("issue", summary["state"])
        self.assertEqual(9003, summary["cursor"])
        # Recovering the active event appends a new seq; old rows stay pruned.
        second = self.base_report(t0 + 1200)
        self.fake_now[0] = t0 + 1200
        self.assertEqual(204, self.report(second)[0])
        kept = [e for e in self.events(0)["events"] if e["seq"] == 9003]
        self.assertEqual(["open"], [e["phase"] for e in kept])
        events2 = self.events(9003)
        self.assertTrue(events2["events"])
        self.assertEqual("recovered", events2["events"][0]["phase"])
        self.assertGreater(events2["events"][0]["seq"], 9003)

    def test_error_isolation_corrupt_or_unsupported_db_and_old_gateway_data(self):
        self.activate_phone()
        # Existing phone/collection files remain untouched by ops activation.
        old_files = sorted(p.name for p in self.root.iterdir() if p.name != "ops.sqlite3")
        old_files = [name for name in old_files if not name.startswith("ops.sqlite3")]
        self.assertEqual(204, self.report(self.base_report(self.now()))[0])
        new_files = sorted(p.name for p in self.root.iterdir())
        self.assertIn("ops.sqlite3", new_files)
        self.assertTrue(all(name in new_files for name in old_files))
        self.assertEqual(204, self.api("/device/check")[0])
        # Unsupported future schema returns fixed 503, reads stay isolated.
        with closing(sqlite3.connect(self.app.ops.db)) as conn:
            conn.execute("UPDATE meta SET v='99' WHERE k='schema'")
            conn.commit()
        self.assertEqual(503, self.report(self.base_report(self.now() + 60))[0])
        self.assertEqual(503, self.api("/ops/v1/summary")[0])
        env = {}
        setup_testing_defaults(env)
        env.update({"PATH_INFO": "/healthz", "REQUEST_METHOD": "GET",
                    "CONTENT_LENGTH": "0", "wsgi.input": io.BytesIO(b""),
                    "wsgi.url_scheme": "https"})
        response = []
        data = b"".join(self.app(env, lambda s, h: response.extend([s, dict(h)])))
        self.assertEqual(204, int(response[0][:3]))
        self.assertEqual(b"", data)
        # Corrupt DB is isolated too.
        self.app.ops.close()
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "ops.sqlite3").write_bytes(b"not sqlite")
            app = gateway.Gateway(root, monitor=False)
            app.ops.clock = lambda: self.now()
            self.addCleanup(app.ops.close)
            env = {}
            setup_testing_defaults(env)
            env.update({"PATH_INFO": "/pulse-edge/ops/v1/summary", "REQUEST_METHOD": "GET",
                        "CONTENT_LENGTH": "0", "wsgi.input": io.BytesIO(b""),
                        "wsgi.url_scheme": "https"})
            response = []
            data = b"".join(app(env, lambda s, h: response.extend([s, dict(h)])))
            self.assertIn(int(response[0][:3]), (401, 503))
            with self.assertRaises(Problem) as broken:
                app.ops.summary()
            self.assertEqual((503, "ops_unavailable"),
                             (broken.exception.status, broken.exception.code))
            app.ops.close()
            # Health route still works while ops is unavailable.
            env.update({"PATH_INFO": "/healthz"})
            response = []
            b"".join(app(env, lambda s, h: response.extend([s, dict(h)])))
            self.assertEqual(204, int(response[0][:3]))

    def test_waiting_unconfigured_and_independent_checker_thread(self):
        self.activate_phone()
        summary = self.summary()
        self.assertEqual("unconfigured", summary["state"])
        self.assertNotIn("latest", summary)
        self.assertEqual({"v", "now", "state", "events", "cursor"}, set(summary))
        t0 = self.now()
        manual = self.base_report(t0)
        manual["scheduled"] = False
        self.assertEqual(204, self.report(manual)[0])
        summary = self.summary()
        self.assertEqual("waiting", summary["state"])
        self.assertEqual([], summary["events"])
        # Independent background checker opens stale without any client read.
        self.app.ops.close()
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            key = root / "key"
            key.write_text(self.secret_text, encoding="ascii")
            fake = [int(time.time())]
            with patch.dict(os.environ, {
                "LITZ_OPS_ENABLED": "1", "LITZ_OPS_REPORT_FILE": str(key),
                "LITZ_OPS_CHECK_SECONDS": "0.05",
            }):
                app = gateway.Gateway(root, monitor=False)
                app.ops.clock = lambda: fake[0]
                self.addCleanup(app.ops.close)
                # helper bound to alternate gateway
                env = {}
                setup_testing_defaults(env)
                # Direct report through ops with signed headers.
                value = self.base_report(fake[0])
                body = json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode()
                nonce = secrets.token_hex(16)
                message = "\n".join((
                    "litz-ops-1", "POST", "/ops/v1/report", str(fake[0]), nonce,
                    hashlib.sha256(body).hexdigest(),
                )).encode("ascii")
                signature = hmac.new(bytes.fromhex(self.secret_text), message, hashlib.sha256).hexdigest()
                headers = {
                    "X-Ops-Time": str(fake[0]), "X-Ops-Nonce": nonce,
                    "X-Ops-Signature": signature, "Content-Type": "application/json",
                }
                env.update({
                    "PATH_INFO": "/pulse-edge/ops/v1/report",
                    "REQUEST_METHOD": "POST", "CONTENT_LENGTH": str(len(body)),
                    "wsgi.input": io.BytesIO(body), "wsgi.url_scheme": "https",
                    "CONTENT_TYPE": "application/json",
                })
                for name, value_h in headers.items():
                    if name.lower() == "content-type":
                        env["CONTENT_TYPE"] = value_h
                    else:
                        env["HTTP_" + name.upper().replace("-", "_")] = value_h
                response = []
                b"".join(app(env, lambda s, h: response.extend([s, dict(h)])))
                self.assertEqual(204, int(response[0][:3]))
                fake[0] += ops.STALE_AFTER + 1
                deadline = time.time() + 3
                found = False
                while time.time() < deadline:
                    with closing(sqlite3.connect(app.ops.db)) as conn:
                        row = conn.execute(
                            "SELECT 1 FROM active WHERE host='fleet' AND code='stale'"
                        ).fetchone()
                        if row:
                            found = True
                            break
                    time.sleep(0.05)
                self.assertTrue(found, "independent checker thread did not open stale event")
                app.ops.close()


if __name__ == "__main__":
    unittest.main()
