"""Synthetic monitors only. Never open a real mount, network or web session."""
from email.message import Message
import io
import json
import stat
import time
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, Mock, patch

import gateway_panels as panels
import test_permissions
from test_device_access import signed


def encoded(data):
    return json.dumps(data).encode("utf-8")


def node(**fields):
    return dict(dict(local=False, id=1, name="Example", online=True, last_seen=1700000000,
                     remote_ip="discard", commands=["discard"], report=dict(
                         os="Test", uptime=31, cpu_percent=4.9, hostname="discard",
                         memory={"used": 120, "total": 200}, disk={"used": 0, "total": 300},
                         net_rate={"sent": 66, "recv": 1.25})), **fields)


def envelope(rows, at=1700000010):
    return encoded({"success": True, "msg": "discard", "obj": {"server_time": at, "servers": rows}})


class FleetTests(unittest.TestCase):
    def test_projection_retains_offline_nodes_but_never_admin_fields_or_stale_readings(self):
        result = panels._fleet(envelope([
            node(local=True, id=0), node(), node(id=2, online=False),
            node(id=3, online=False, last_seen=0, report={"os": ""}),
        ]), 1700000010)
        self.assertEqual({"version", "at", "servers"}, result.keys())
        self.assertEqual([1, 2, 3], [s["id"] for s in result["servers"]])
        self.assertNotIn("discard", str(result))
        first, old, empty = result["servers"]
        self.assertEqual(first, dict(id=1, name="Example", online=True, lastSeen=1700000000,
                                     os="Test", uptime=31, cpu=4.9, memoryUsed=120, memoryTotal=200,
                                     diskUsed=0, diskTotal=300, sent=66, received=1.25))
        for key in ("uptime", "cpu", "memoryUsed", "memoryTotal", "diskUsed", "diskTotal", "sent", "received"):
            self.assertIsNone(old[key])
        self.assertEqual(1700000000, old["lastSeen"])
        self.assertIsNone(empty["lastSeen"])
        self.assertIsNone(empty["os"])
        self.assertEqual([], panels._fleet(envelope([]), 1700000010)["servers"])

    def test_gauge_age_and_clock_skew(self):
        now = 1700000010
        for data in (envelope([node()], at=now - 121), envelope([node()], at=now + 31),
                     envelope([node(last_seen=now + 31)]), envelope([node(last_seen=now - 121)])):
            with self.assertRaises(panels.Problem):
                panels._fleet(data, now)
        old = panels._fleet(envelope([node(online=False, last_seen=1)]), now)
        self.assertEqual(1, old["servers"][0]["lastSeen"])
        delayed = panels._fleet(envelope([node(last_seen=now - 125)], at=now - 90), now)
        self.assertIsNone(delayed["servers"][0]["cpu"])

    def test_bad_envelope_counts_types_and_limits_fail_closed(self):
        invalid = [encoded({"success": False}), encoded({"success": 1}), envelope([], at=0),
                   envelope([node(), node()]), envelope([node(id=i) for i in range(1, 130)])]
        for bad in (dict(id=True), dict(id=0), dict(local="false"), dict(name=" "),
                    dict(online=1), dict(name="x" * 81), dict(name="a\u202eb"), dict(last_seen=253402300800),
                    dict(report={"cpu_percent": 101}), dict(report={"os": "x" * 101}),
                    dict(report={"memory": {"used": 3, "total": 2}}),
                    dict(report={"net_rate": {"recv": -1}}), dict(report={"uptime": 2**63})):
            invalid.append(envelope([node(**bad)]))
        for raw in invalid:
            with self.subTest(size=len(raw)), self.assertRaises(panels.Problem):
                panels._fleet(raw, 1700000010)

    def test_fixed_request_does_not_forward_device_headers_or_follow_redirects(self):
        raw = envelope([node()])
        origin = "https://monitor.example.invalid"
        response = MagicMock(status=200)
        response.__enter__.return_value = response
        response.headers = Message()
        response.headers["Content-Type"] = "application/json; charset=utf-8"
        response.getheader.side_effect = response.headers.get
        response.read.return_value = raw
        with patch.object(panels, "HTTPSConnection") as tls, patch.object(panels, "HTTPConnection") as http:
            conn = tls.return_value
            conn.getresponse.return_value = response
            self.assertEqual(raw, panels._fetch(origin, b"fixture"))
            tls.assert_called_once_with("monitor.example.invalid", timeout=4)
            conn.request.assert_called_once_with("GET", "/apiv2/monitor/servers", headers={
                "X-Monitor-Key": b"fixture", "Accept": "application/json", "Accept-Encoding": "identity"})
            for status in (302, 401, 500):
                response.status = status
                with self.assertRaises(panels.Problem):
                    panels._fetch(origin, b"fixture")
            response.status = 200
            response.headers["Content-Length"] = str(panels.MAX_UPSTREAM + 1)
            with self.assertRaises(panels.Problem):
                panels._fetch(origin, b"fixture")
            self.assertEqual(5, conn.request.call_count)
            response.read.assert_called_once_with(panels.MAX_UPSTREAM + 1)
            http.assert_not_called()

    def test_oversized_chunked_payload_and_invalid_compression_are_rejected(self):
        response = MagicMock(status=200)
        response.__enter__.return_value = response
        response.headers = Message()
        response.headers["Content-Type"] = "application/json"
        response.headers["Transfer-Encoding"] = "chunked"
        response.getheader.side_effect = response.headers.get
        response.read.return_value = b"0" * (panels.MAX_UPSTREAM + 1)
        with patch.object(panels, "HTTPConnection") as local:
            local.return_value.getresponse.return_value = response
            with self.assertRaises(panels.Problem):
                panels._fetch("http://127.0.0.1:1234", b"fixture")
            response.headers["Content-Encoding"] = "gzip"
            with self.assertRaises(panels.Problem):
                panels._fetch("http://127.0.0.1:1234", b"fixture")
            self.assertEqual(1, response.read.call_count)


class SettingsTests(unittest.TestCase):
    @staticmethod
    def files(origin, *, mode=0o400, owner=1, group=1, links=1, key=b"A" * 43):
        fs = Mock(O_NOFOLLOW=1, O_RDONLY=0, O_DIRECTORY=2, O_NONBLOCK=4)
        fs.geteuid.return_value = 1
        fs.getegid.return_value = 1
        cfg = encoded({"version": 1, "origin": origin})
        fs.open.side_effect = [10, 11, 12, 13, 14]
        directory = SimpleNamespace(st_uid=0, st_mode=0o750)

        def leaf(data):
            return SimpleNamespace(st_uid=owner, st_gid=group, st_nlink=links, st_mode=stat.S_IFREG | mode,
                                   st_size=len(data), st_ctime_ns=1)

        fs.fstat.side_effect = [directory] * 3 + [leaf(cfg)] * 2 + [leaf(key)] * 2
        fs.read.side_effect = [cfg, key]
        return fs

    def test_only_fixed_files_no_cross_panel_dependency(self):
        logan = "http://100.64.0.1:8092"
        with patch.object(panels, "os", self.files(logan)) as fs, patch.object(panels, "_fetch") as fetch:
            self.assertEqual({"version": 1, "origin": logan}, panels.read(panels.LOGAN))
            self.assertEqual(["/", "run", "litz-panels", "logan.json"], [c.args[0] for c in fs.open.call_args_list])
            fetch.assert_not_called()
            self.assertEqual(4, fs.close.call_count)
        fleet = "https://monitor.example.invalid"
        with patch.object(panels, "os", self.files(fleet, owner=0, mode=0o440, key=b"B" * 43 + b"\n")) as fs:
            self.assertEqual((fleet, b"B" * 43), panels._settings(panels.FLEET))
            self.assertEqual(["/", "run", "litz-panels", "fleet.json", "monitor.key"],
                             [c.args[0] for c in fs.open.call_args_list])
            self.assertEqual(5, fs.close.call_count)

    def test_origin_and_private_file_boundaries(self):
        invalid = [(panels.LOGAN, url) for url in (
            "http://100.63.255.255:8092", "http://100.128.0.1:8092", "http://100.64.0.1:8092/",
            "http://100.64.0.1:8092?x=1", "http://100.64.0.1:8080", "http://100.64.0.1@other:8092")]
        invalid += [(panels.FLEET, url) for url in (
            "http://other.invalid:1234", "https://a@other.invalid", "https://monitor.invalid/path",
            "https://monitor.invalid:65536", "https://test.invalid?x=1", "http://127.0.0.1:9000#other")]
        for path, origin in invalid:
            with self.subTest(origin=origin), patch.object(panels, "os", self.files(origin)), self.assertRaises(
                    panels.Problem) as error:
                panels._settings(path)
            self.assertEqual(503, error.exception.status)
        for values in (dict(owner=2), dict(links=2), dict(mode=0o644), dict(mode=0o440, owner=0, group=7),
                       dict(key=b"A" * 43 + b"\nextra")):
            with patch.object(panels, "os", self.files("http://127.0.0.1:8080", **values)), self.assertRaises(
                    panels.Problem) as error:
                panels._settings(panels.FLEET)
            self.assertEqual(503, error.exception.status)


class PanelAccessTests(unittest.TestCase):
    def setUp(self):
        self.f = test_permissions.DesktopGrantTests()
        self.f.setUp()
        self.addCleanup(self.f.doCleanups)

    def phone(self, path):
        headers = signed(self.f.phone, path, None, audience="seoul").headers
        return {"HTTP_" + k.upper().replace("-", "_"): v for k, v in headers.items() if k.startswith("X-")}

    def test_scope_legacy_and_rebinding(self):
        f = self.f
        fleet, logan = "/pulse-edge" + panels.FLEET, "/pulse-edge" + panels.LOGAN
        monitor, _ = f.enroll(["monitor"])
        ops_only, _ = f.enroll(["ops"])
        ops, device = f.enroll(["monitor", "ops"])
        nas, _ = f.enroll(["monitor", "nas"])
        _, issued = f.signed_link(test_permissions.field(action="issue"))
        _, legacy = f.pair({"code": json.loads(issued)["code"]})
        auth = {"HTTP_AUTHORIZATION": "Bearer " + ops}
        with patch.object(panels, "read", return_value={"version": 1}) as read:
            self.assertEqual((401, b""), f.send(fleet))
            self.assertEqual(401, f.send(fleet, scheme="http", **auth)[0])
            self.assertEqual(405, f.send(fleet, method="POST", **auth)[0])
            self.assertEqual(400, f.send(fleet, body=b"body", **auth)[0])
            self.assertEqual(400, f.send(fleet, QUERY_STRING="x=1", **auth)[0])
            self.assertEqual(400, f.send(fleet, HTTP_TRANSFER_ENCODING="chunked", **auth)[0])
            self.assertEqual(400, f.send(fleet, **auth, **self.phone(panels.FLEET))[0])
            self.assertEqual(404, f.send(fleet + "/other", **auth)[0])
            self.assertEqual(404, f.send("/pulse" + panels.FLEET, **auth)[0])
            for token in (monitor, ops_only, nas, legacy["token"]):
                self.assertEqual((403, b""), f.send(fleet, HTTP_AUTHORIZATION="Bearer " + token))
            self.assertEqual((403, b""), f.send(logan, **auth))
            read.assert_not_called()
            self.assertEqual(200, f.send(logan, HTTP_AUTHORIZATION="Bearer " + nas)[0])
            self.assertEqual(200, f.send(fleet, **auth)[0])
            once = self.phone(panels.FLEET)
            self.assertEqual(200, f.send(fleet, **once)[0])
            self.assertEqual((401, b""), f.send(fleet, **once))

            def rotate(_):
                f.rebind_same_phone()
                return {"sensitive": "discard"}

            def revoke(_):
                self.assertEqual(200, f.link(v=2, action="revoke", device=device)[0])
                return {"sensitive": "discard"}

            read.side_effect = revoke
            self.assertEqual((401, b""), f.send(fleet, **auth))
            read.side_effect = rotate
            self.assertEqual((401, b""), f.send(logan, **self.phone(panels.LOGAN)))

    def test_no_store_for_success_and_no_upstream_details_on_failure(self):
        env = {"wsgi.url_scheme": "https", "PATH_INFO": "/pulse-edge" + panels.FLEET,
               "REQUEST_METHOD": "GET", "wsgi.input": io.BytesIO(), **self.phone(panels.FLEET)}
        headers = {}
        with patch.object(panels, "_settings", return_value=("https://monitor.example.invalid", b"fixture")), \
                patch.object(panels, "_fetch", return_value=envelope([], at=int(time.time()))) as fetch:
            reply = b"".join(self.f.app(env, lambda status, pairs: headers.update(pairs)))
            self.assertEqual([], json.loads(reply)["servers"])
            self.assertEqual("no-store", headers["Cache-Control"])
            fetch.side_effect = OSError("discard")
            status, raw = self.f.send(env["PATH_INFO"], **self.phone(panels.FLEET))
            self.assertEqual(502, status)
            self.assertNotIn(b"discard", raw)
            self.assertNotIn(b"fixture", raw)
