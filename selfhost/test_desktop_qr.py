"""Offline QR handshakes with synthetic devices, an isolated ledger and no network."""

from collections import deque
from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor
import io
import json
import multiprocessing
from pathlib import Path
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from cryptography.hazmat.primitives.asymmetric import ec

import desktop
import desktop_grants as grants
import desktop_qr as qr
import gateway
import manage
from test_device_access import signed


PATH = "/pulse-edge/desktop/qr"
CONFIRM = "/desktop/qr/confirm"


def _bytes(**fields):
    return json.dumps(dict(v=1, **fields)).encode()


def _concurrent_poll(root, raw):
    access = SimpleNamespace(audience="seoul", db=str(root / "phone-access.sqlite3"),
                             policy=root / "phone-policy.json")
    return qr.handle_desktop(root, raw, access=access)[0]


def _start_workers(barrier):
    barrier.wait(timeout=20)


class DesktopQR(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        with patch.object(gateway.ops.Ops, "start"):
            self.app = gateway.Gateway(self.root, monitor=False)
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.bind()

    def bind(self):
        activation = manage.pair(self.root, replace=True).encode()
        request = signed(self.key, "/device/activate", activation)
        self.assertTrue(self.app.phone["hub"].verify(request))

    def post(self, raw, path=PATH, **env):
        response = []
        request = {"wsgi.url_scheme": "https", "PATH_INFO": path, "REQUEST_METHOD": "POST",
                   "wsgi.input": io.BytesIO(raw), "CONTENT_LENGTH": str(len(raw)),
                   "CONTENT_TYPE": "application/json; charset=utf-8", **env}
        data = b"".join(self.app(request, lambda status, headers: response.extend([status, dict(headers)])))
        self.assertEqual("no-store", response[1]["Cache-Control"])
        return int(response[0][:3]), json.loads(data) if data else None

    def sign(self, raw, audience="seoul"):
        headers = signed(self.key, CONFIRM, raw, audience=audience).headers
        return {"HTTP_" + k.upper().replace("-", "_"): v for k, v in headers.items()
                if k.startswith("X-")}

    def phone(self, session, action, **params):
        raw = _bytes(id=session["id"], action=action, **params)
        return self.post(raw, "/pulse-edge" + CONFIRM, CONTENT_TYPE="", **self.sign(raw))

    def create(self, platform="windows"):
        code, session = self.post(_bytes(action="create", platform=platform))
        self.assertEqual(200, code)
        self.assertEqual({"v", "id", "secret", "status", "check", "ttl"}, set(session))
        self.assertEqual((1, "pending", 120), (session["v"], session["status"], session["ttl"]))
        self.assertRegex(session["id"], r"^[0-9a-f]{32}$")
        self.assertRegex(session["secret"], r"^[A-Za-z0-9_-]{43}$")
        self.assertRegex(session["check"], r"^[0-9]{6}$")
        return session

    def desktop(self, session, action="poll"):
        return self.post(_bytes(action=action, id=session["id"], secret=session["secret"]))

    def approved(self, selected=("monitor",)):
        session = self.create()
        self.assertEqual(200, self.phone(session, "scan")[0])
        self.assertEqual(200, self.phone(session, "approve", grants=list(selected))[0])
        return session

    def test_signed_scan_then_one_time_grants_no_cleartext(self):
        session = self.create()
        self.assertEqual("pending", self.desktop(session)[1]["status"])
        self.assertEqual(409, self.phone(session, "approve", grants=["monitor"])[0])
        code, scan = self.phone(session, "scan")
        self.assertEqual(200, code)
        self.assertTrue(0 < scan.pop("ttl") <= 120)
        self.assertEqual(dict(v=1, status="scanned", id=session["id"], check=session["check"],
                              platform="windows"), scan)
        self.assertEqual("scanned", self.desktop(session)[1]["status"])
        selected = ["flow", "monitor"]
        self.assertEqual((200, dict(v=1, status="approved", id=session["id"], grants=selected)),
                         self.phone(session, "approve", grants=selected))
        self.assertEqual(409, self.phone(session, "approve", grants=["ops"])[0])
        self.assertEqual(410, self.desktop({**session, "secret": "_" * 43})[0])
        self.assertEqual(410, self.desktop({**session, "secret": "_" * 43}, "cancel")[0])
        for name in (qr.FILE, grants.FILE):
            text = (self.root / name).read_text("ascii")
            self.assertNotIn(session["id"], text)
            self.assertNotIn(session["secret"], text)
        self.assertFalse(grants._read_state(self.root)["devices"])
        status, reply = self.desktop(session)
        self.assertEqual(200, status)
        self.assertEqual("approved", reply["status"])
        receipt = reply["receipt"]
        self.assertEqual({"token", "device", "grants", "v"}, set(receipt))
        self.assertEqual((2, selected), (receipt["v"], receipt["grants"]))
        self.assertNotIn(receipt["token"], (self.root / grants.FILE).read_text("ascii"))
        principal = grants.authenticate(self.root, "Bearer " + receipt["token"])
        self.assertEqual((receipt["device"], tuple(selected)), (principal.device, principal.grants))
        self.assertEqual((410, None), self.desktop(session))
        self.assertEqual(410, self.phone(session, "scan")[0])

    def test_transport_strict_fields_nonce_and_audience(self):
        raw = _bytes(action="create", platform="linux")
        for env in ({"QUERY_STRING": "a=1"}, {"HTTP_TRANSFER_ENCODING": "chunked"},
                    {"REQUEST_METHOD": "GET"}, {"wsgi.url_scheme": "http"},
                    {"HTTP_AUTHORIZATION": "Bearer fixture"}, {"HTTP_X_PULSE_KEY": "test"},
                    {"CONTENT_LENGTH": "1025"}, {"CONTENT_TYPE": "text/plain"}):
            self.assertIn(self.post(raw, **env)[0], (400, 401))
        for bad in (b'{"v":1,"v":1,"action":"create","platform":"linux"}',
                    b'{"v":true,"action":"create","platform":"linux"}',
                    _bytes(action="create", platform="linux", grants=[]),
                    _bytes(action="create", platform="unknown"), b"{" * 1024):
            self.assertEqual(400, self.post(bad)[0])
        session = self.create("linux")
        raw = _bytes(action="scan", id=session["id"])
        path = "/pulse-edge" + CONFIRM
        self.assertEqual(401, self.post(raw, path)[0])
        self.assertEqual(401, self.post(raw, path, **self.sign(raw, "hub"))[0])
        headers = self.sign(raw)
        self.assertEqual(400, self.post(raw, path, CONTENT_LENGTH="1025", **headers)[0])
        self.assertEqual(200, self.post(raw, path, **headers)[0])
        self.assertEqual(401, self.post(raw, path, **headers)[0])
        self.assertEqual(400, self.post(_bytes(action="poll", id=session["id"],
                                                secret=session["secret"], grants=["ops"]))[0])

    def test_books_only_requires_positive_opt_in_and_no_extra_capability(self):
        session = self.create("macos")
        self.assertEqual(200, self.phone(session, "scan")[0])
        for params in (dict(grants=[]), dict(grants=[], booksOnly=False),
                       dict(grants=["monitor"], booksOnly=True), dict(grants=["flow"]),
                       dict(grants=["monitor", "monitor"]), dict(grants=["nodes"]),
                       dict(grants=["monitor"], pairMusic=True)):
            self.assertEqual(400, self.phone(session, "approve", **params)[0])
        ack = self.phone(session, "approve", grants=[], booksOnly=True)[1]
        self.assertTrue(ack["booksOnly"])
        receipt = self.desktop(session)[1]["receipt"]
        self.assertTrue(receipt["booksOnly"])
        self.assertEqual([], receipt["grants"])
        self.assertEqual((), grants.authenticate(self.root, "Bearer " + receipt["token"]).grants)

    def test_expiry_denial_and_cancel_never_mint_a_device(self):
        now = int(time.time())
        with patch.object(qr.time, "time", return_value=now):
            denied = self.create()
            self.assertEqual(200, self.phone(denied, "scan")[0])
            self.assertEqual(200, self.phone(denied, "deny")[0])
            for _ in range(2):
                self.assertEqual((200, dict(v=1, status="denied")), self.desktop(denied))
            self.assertEqual(409, self.phone(denied, "approve", grants=["usage"])[0])
            cancelled = self.approved()
            self.assertEqual((200, dict(v=1, status="cancelled")), self.desktop(cancelled, "cancel"))
            self.assertEqual(410, self.desktop(cancelled)[0])
            stale = self.approved()
            scanned = self.create()
            self.assertEqual(200, self.phone(scanned, "scan")[0])
        with patch.object(qr.time, "time", return_value=now + qr.TTL):
            self.assertEqual(410, self.phone(scanned, "approve", grants=["monitor"])[0])
            self.assertEqual((200, dict(v=1, status="expired")), self.desktop(stale))
        self.assertFalse(grants._read_state(self.root)["devices"])

    def test_rebound_phone_even_with_same_key_and_global_revoke(self):
        first = self.approved()
        second = self.create()
        self.assertEqual(200, self.phone(second, "scan")[0])
        self.bind()
        self.assertEqual(403, self.desktop(first)[0])
        self.assertEqual(403, self.phone(second, "approve", grants=["monitor"])[0])
        third = self.approved()
        desktop.revoke(self.root)
        self.assertEqual(410, self.desktop(third)[0])
        self.assertFalse(grants._read_state(self.root)["devices"])

    def test_binding_checked_again_after_verification_and_disabled_creation_refused(self):
        session = self.create()
        body = _bytes(id=session["id"], action="scan")
        access = self.app.phone["seoul"]
        request = signed(self.key, CONFIRM, body, audience="seoul")
        self.assertTrue(access.verify(request))
        phone = (access, request.verified_binding)
        self.bind()
        self.assertEqual((401, None), qr.handle_phone(self.root, body, phone=phone))
        self.assertEqual((401, None), qr.handle_phone(self.root, body, phone=None))
        manage.revoke(self.root)
        self.assertEqual(404, self.post(_bytes(action="create", platform="linux"))[0])

    def test_manual_codes_are_independent_and_cancel_all_includes_approved_qr(self):
        session = self.approved()
        issue = json.dumps(dict(v=2, action="issue", grants=["unread"])).encode()
        status, offer = grants.handle_link(self.root, issue)
        self.assertEqual(200, status)
        pair = json.dumps(dict(v=2, code=offer["code"], grants=["unread"])).encode()
        self.assertEqual(200, grants.handle_pair(self.root, pair)[0])
        self.assertEqual(1, len(grants._read_state(self.root)["pending"]))
        self.assertEqual(200, grants.handle_link(self.root, b'{"v":2,"action":"cancel"}')[0])
        self.assertEqual(410, self.desktop(session)[0])
        self.assertEqual(1, len(grants._read_state(self.root)["devices"]))

    def test_account_change_and_admin_disable_cannot_restore_pending_music(self):
        db = self.app.db
        db.personal.finish_change(db, True)
        stale = self.approved(["monitor", "netease"])
        db.personal.finish_change(db, True)
        self.assertEqual(403, self.desktop(stale)[0])
        disabled = self.approved(["netease"])
        unaffected = self.approved(["monitor"])
        with grants._locked(self.root):
            grants.disable_netease_locked(self.root)
        blocked = self.create()
        self.assertEqual(200, self.phone(blocked, "scan")[0])
        self.assertEqual(403, self.phone(blocked, "approve", grants=["netease"])[0])
        with grants._locked(self.root):
            grants.enable_netease_locked(self.root)
        self.assertEqual(410, self.desktop(disabled)[0])
        self.assertEqual(["monitor"], self.desktop(unaffected)[1]["receipt"]["grants"])

    def test_v2_capacity_checked_at_approval_and_redemption(self):
        first = self.approved()
        second = self.create()
        self.assertEqual(200, self.phone(second, "scan")[0])
        state = grants._read_state(self.root)
        for i in range(grants.MAX_DEVICES):
            state["devices"][f"{i:016x}"] = {"grants": [], "token": grants._digest(str(i))}
        grants._write_state(self.root, state)
        self.assertEqual(409, self.phone(second, "approve", grants=["monitor"])[0])
        self.assertEqual(409, self.desktop(first)[0])
        self.assertEqual(state, grants._read_state(self.root))

    def test_worker_shared_expiry_and_rate_bounds(self):
        now = int(time.time())
        with patch.object(qr.time, "time", return_value=now):
            session = self.create()
            self.assertEqual(200, self.desktop(session)[0])
            self.assertEqual(429, self.desktop(session)[0])
            for _ in range(qr.MAX_CREATES - 1):
                self.create()
            self.assertEqual(429, self.post(_bytes(action="create", platform="windows"))[0])
        with patch.object(qr.time, "time", return_value=now + qr.TTL):
            self.create()
            self.assertEqual(1, len(qr._read(self.root)["sessions"]))
            self.assertEqual(410, self.desktop(session)[0])

    def test_anonymous_overload_does_not_lock_the_owner_ledger(self):
        unknown = {"id": "a" * 32, "secret": "a" * 43}
        with patch.object(qr, "_REQUESTS", deque(maxlen=1)), patch.object(qr.time, "monotonic", return_value=1):
            self.assertEqual(410, self.desktop(unknown)[0])
            with patch.object(grants, "_locked") as lock:
                self.assertEqual(429, self.desktop(unknown)[0])
                lock.assert_not_called()

    def test_cross_worker_single_claim_and_interrupted_approval(self):
        session = self.create()
        self.assertEqual(200, self.phone(session, "scan")[0])
        with patch.object(grants, "_write_state", side_effect=OSError("interrupted")):
            self.assertEqual(503, self.phone(session, "approve", grants=["monitor"])[0])
        self.assertEqual(410, self.desktop(session)[0])
        ctx = multiprocessing.get_context("spawn")
        with ThreadPoolExecutor(max_workers=2) as threads, ProcessPoolExecutor(
                max_workers=2, mp_context=ctx, initializer=_start_workers,
                initargs=(ctx.Barrier(2),)) as processes:
            for pool in (threads, processes):
                session = self.approved()
                raw = _bytes(action="poll", id=session["id"], secret=session["secret"])
                attempts = [pool.submit(_concurrent_poll, self.root, raw) for _ in range(2)]
                self.assertEqual([200, 410], sorted(f.result(timeout=30) for f in attempts))
        self.assertEqual(2, len(grants._read_state(self.root)["devices"]))
