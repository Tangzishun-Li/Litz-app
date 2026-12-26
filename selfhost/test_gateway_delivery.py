"""Synthetic delivery snapshots. No host, credential file or socket is used."""
from contextlib import closing
import json
import sqlite3
import stat
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import gateway_delivery as delivery
import manage
import test_permissions
from test_device_access import signed


def route(name="north", **changes):
    return dict(dict(id=name, state="active", expiresAt=0, online=True, rttMs=28, kbps=6400,
                     reads=6, bytes=1024, deliveredBytes=4000, busy=False, activeStreams=0), **changes)


def service(name="music", **changes):
    return dict(dict(service=name, revision=12, expiresAt=4600, observedAt=1000, startedAtMs=901000,
                     selected="north", lastDelivered="east", lastDeliveredAt=980, switchFrom="north",
                     switchTo="east", switchReason="failover", switchedAt=970,
                     routes=[route(), route("east", state="draining", busy=True, activeStreams=1)]),
                **changes)


def encode(*services, version=2):
    return json.dumps(dict(version=version, services=services)).encode()


class SnapshotTests(unittest.TestCase):
    def setUp(self):
        self.source = delivery.Delivery()

    def read(self, *services, now=1000):
        with patch.object(delivery, "_read", return_value=encode(*services)), patch.object(
                delivery.time, "time", return_value=now), patch.object(
                delivery.os, "environ", {"LITZ_GATEWAY_DELIVERY_FILE": delivery.LOCATION}):
            return json.loads(self.source.read())["services"]

    def test_independent_delivery_probe_switch_and_history(self):
        fallback = route("fallback", secret="discard")
        payload = self.read(service(fallback=fallback, secret="discard"), service("covers", selected=""),
                            service("books", revision=0, expiresAt=0), service("files"))
        self.assertNotIn("discard", json.dumps(payload))
        self.assertEqual(set(payload[0]["fallback"]), {"id", "reads", "bytes", "deliveredBytes", "busy", "activeStreams"})
        self.assertEqual(["north", "", "", "north"], [s["selected"] for s in payload])
        self.assertEqual(("east", "east", "failover"), tuple(payload[0][k] for k in (
            "lastDelivered", "switchTo", "switchReason")))
        self.assertEqual(4000, payload[0]["routes"][0]["deliveredBytes"])
        legacy = service(switchTo="north", switchFrom="east")
        for k in ("lastDelivered", "lastDeliveredAt", "expiresAt", "revision"):
            del legacy[k]
        for r in legacy["routes"]:
            del r["state"], r["expiresAt"]
        self.assertEqual([legacy], delivery.parse(encode(legacy, version=1))["services"])

    def test_bad_shape_counts_or_identifier_fail_closed(self):
        invalid = [b"", b"[]" * 33000, b"\xff", b'{"version":1,"version":2,"services":[]}',
                   encode(), encode(service(), service()), encode(service("other")), encode(service(), version=3)]
        for changes in (dict(revision=True), dict(expiresAt=0), dict(startedAtMs=1001000),
                        dict(lastDeliveredAt=1001), dict(lastDelivered=""), dict(switchReason="invalid"),
                        dict(selected="nowhere"), dict(routes=[route()] * 2), dict(routes=[route("fallback")]),
                        dict(routes=[route("n" + str(n)) for n in range(13)], selected=""),
                        dict(service="books", fallback=route("fallback"))):
            invalid.append(encode(service(**changes)))
        for changes in (dict(id="north/path"), dict(state="other"), dict(busy=0), dict(online="true"),
                        dict(deliveredBytes=-1), dict(kbps=2**63), dict(reads=1.2)):
            invalid.append(encode(service(routes=[route(**changes)])))
        for raw in invalid:
            with self.subTest(size=len(raw)), self.assertRaises(delivery.Problem) as error:
                delivery.parse(raw)
            self.assertEqual(502, error.exception.status)

    def test_stale_busy_disconnected_and_recovery(self):
        for changes in (dict(online=False), dict(busy=True), dict(activeStreams=1)):
            self.assertEqual("", self.read(service(routes=[route(**changes)]))[0]["selected"])
        self.assertEqual("north", self.read(service(routes=[route()]), now=1090)[0]["selected"])
        self.assertEqual("", self.read(service(), now=1091)[0]["selected"])
        for changes in (dict(state="testing"), dict(state="revoked"), dict(state="draining"),
                        dict(state="expired"), dict(expiresAt=999)):
            self.source = delivery.Delivery()
            self.assertEqual("", self.read(service(routes=[route(**changes)]))[0]["selected"])
        self.assertEqual("", self.read(service(revision=13, expiresAt=1000))[0]["selected"])

    def test_rollback_and_reconnection_do_not_resurrect(self):
        self.read(service(revision=13, routes=[route(state="revoked")]))
        for row in (service(), service(revision=13), service(revision=14, observedAt=999)):
            with self.assertRaises(delivery.Problem) as error:
                self.read(row)
            self.assertEqual(409, error.exception.status)
        self.assertEqual("north", self.read(service(revision=14))[0]["selected"])

    def test_expiry_repeated_and_mixed_revision_batches(self):
        for _ in range(2):
            self.assertEqual("", self.read(service(routes=[route(expiresAt=1000)]))[0]["selected"])
        with self.assertRaises(delivery.Problem):
            self.read(service(revision=11), service("covers", routes=[route(state="revoked")]))
        with self.assertRaises(delivery.Problem):
            self.read(service("covers"))

    def test_single_restricted_file_only(self):
        with patch.object(delivery.os, "environ", {}), patch.object(delivery, "_read") as read:
            self.assertIsNone(self.source.read())
            for path in ("../snapshot.json", "/run/other", "https://north.invalid/snapshot",
                         "/run/litz-delivery/../snapshot.json"):
                delivery.os.environ["LITZ_GATEWAY_DELIVERY_FILE"] = path
                with self.assertRaises(delivery.Problem):
                    self.source.read()
            read.assert_not_called()
        raw = encode(service())
        for mode, owner, links, size, ok in (
                (stat.S_IFREG | 0o400, 1, 1, len(raw), True),
                (stat.S_IFREG | 0o600, 1, 1, len(raw), True),
                (stat.S_IFIFO | 0o600, 1, 1, len(raw), False),
                (stat.S_IFREG | 0o644, 1, 1, len(raw), False),
                (stat.S_IFREG | 0o600, 2, 1, len(raw), False),
                (stat.S_IFREG | 0o600, 1, 2, len(raw), False),
                (stat.S_IFREG | 0o600, 1, 1, 65537, False)):
            fs = Mock(O_NOFOLLOW=1, O_RDONLY=0, O_DIRECTORY=2, O_NONBLOCK=4)
            fs.geteuid.return_value = 1
            fs.open.side_effect = [10, 11, 12, 13]
            directory = SimpleNamespace(st_uid=0, st_mode=0o755)
            leaf = SimpleNamespace(st_uid=owner, st_nlink=links, st_mode=mode, st_size=size, st_ctime_ns=1)
            fs.fstat.side_effect = [directory, directory, leaf, leaf]
            fs.read.return_value = raw
            with patch.object(delivery, "os", fs):
                if ok:
                    self.assertEqual(raw, delivery._read())
                    self.assertEqual([("/", 3), ("run", 3), ("litz-delivery", 3), ("snapshot.json", 5)],
                                     [c.args for c in fs.open.call_args_list])
                else:
                    with self.assertRaises(delivery.Problem):
                        delivery._read()
                    fs.read.assert_not_called()
                self.assertEqual(4, fs.close.call_count)


class AccessTests(unittest.TestCase):
    def setUp(self):
        f = test_permissions.DesktopGrantTests()
        f.setUp()
        self.addCleanup(f.doCleanups)
        self.fixture = f

    def test_optional_capability_requires_scoped_nas_and_does_not_change_grants(self):
        f = self.fixture
        base, _ = f.enroll(["monitor"])
        nas, device = f.enroll(["monitor", "nas"])
        _, issued = f.signed_link(test_permissions.field(action="issue"))
        _, legacy = f.pair({"code": json.loads(issued)["code"]})
        self.assertNotIn("gatewayDelivery", f.get(base)[1])
        self.assertNotIn("gatewayDelivery", f.get(legacy["token"])[1])
        with patch.object(f.app.delivery, "read") as read:
            status, report = f.get(nas)
            self.assertEqual(200, status)
            self.assertIs(report.pop("gatewayDelivery"), True)
            self.assertEqual(["monitor", "nas"], report["grants"])
            self.assertEqual(device, report["device"])
            # The old dispatcher's unknown-path fallback requires a phone signature.
            self.assertEqual(401, f.send("/pulse-edge/gateway/unknown",
                                         HTTP_AUTHORIZATION="Bearer " + nas)[0])
            self.assertEqual(200, f.get(nas)[0])
            read.assert_not_called()
        self.assertEqual(200, f.link(v=2, action="revoke", device=device)[0])
        self.assertEqual(401, f.get(nas)[0])

    def test_phone_receipt_checked_once_and_rejected_after_revoke_or_rebind(self):
        f = self.fixture
        phone = f.app.phone["seoul"]
        path = "/gateway/delivery"

        def request():
            headers = signed(f.phone, path, None, audience="seoul").headers
            return {"HTTP_" + k.upper().replace("-", "_"): v for k, v in headers.items() if k.startswith("X-")}

        def rebind():
            # Even the same installation at the same origin gets a new binding generation.
            code = manage.pair(f.root, replace=True)
            self.assertTrue(f.app.phone["hub"].verify(signed(f.phone, "/device/activate", code.encode())))
            return encode(service())

        def replace_key():
            with closing(sqlite3.connect(phone.db)) as db, db:
                db.execute("UPDATE binding SET fingerprint=? WHERE id=1", ("0" * 64,))
            return encode(service())

        def revoke():
            manage.revoke(f.root)
            return encode(service())

        with patch.object(f.app.delivery, "read", return_value=encode(service())) as read, patch.object(
                phone, "verify", wraps=phone.verify) as verify:
            once = request()
            self.assertEqual(200, f.send("/pulse-edge" + path, **once)[0])
            verify.assert_called_once()
            self.assertEqual((401, b""), f.send("/pulse-edge" + path, **once))
            read.assert_called_once()
            for change in (rebind, replace_key, revoke):
                with self.subTest(change=change.__name__):
                    read.reset_mock()
                    read.side_effect = change
                    self.assertEqual((401, b""), f.send("/pulse-edge" + path, **request()))
                    read.assert_called_once()
                    rebind()
                    read.side_effect = None
                    self.assertEqual(200, f.send("/pulse-edge" + path, **request())[0])

    def test_actual_gateway_read_only_binding_nonce_and_grant(self):
        f = self.fixture
        path = "/gateway/delivery"

        def request(**kw):
            return f.send("/pulse-edge" + path, **kw)[0]

        def phone():
            headers = signed(f.phone, path, None, audience="seoul").headers
            return {"HTTP_" + k.upper().replace("-", "_"): v for k, v in headers.items() if k.startswith("X-")}

        status, old = f.signed_link(test_permissions.field(action="issue"))
        self.assertEqual(200, status)
        status, legacy = f.pair({"code": json.loads(old)["code"]})
        self.assertEqual(200, status)
        base, _ = f.enroll(["monitor"])
        token, device = f.enroll(["monitor", "nas"])
        auth = dict(HTTP_AUTHORIZATION="Bearer " + token)
        with patch.object(f.app.delivery, "read", return_value=encode(service())) as read:
            self.assertEqual(401, request())
            self.assertEqual(405, request(method="POST", **phone()))
            self.assertEqual(400, request(QUERY_STRING="file=other", **phone()))
            self.assertEqual(400, request(**auth, **phone()))
            self.assertEqual(403, request(HTTP_AUTHORIZATION="Bearer " + base))
            self.assertEqual(403, request(HTTP_AUTHORIZATION="Bearer " + legacy["token"]))
            self.assertEqual(401, request(scheme="http", **auth))
            read.assert_not_called()
            once = phone()
            self.assertEqual(200, request(**once))
            self.assertEqual(401, request(**once))
            self.assertEqual(200, request(**auth))
            read.return_value = None
            self.assertEqual(204, request(**phone()))
            read.side_effect = delivery.Problem(503)
            self.assertEqual(503, request(**phone()))

            def revoke():
                self.assertEqual(200, f.link(v=2, action="revoke", device=device)[0])
                return encode(service())

            read.side_effect = revoke
            self.assertEqual(401, request(**auth))
            self.assertEqual(401, request(**auth))
            self.assertEqual(5, read.call_count)
