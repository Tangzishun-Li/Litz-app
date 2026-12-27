"""Offline, synthetic two-device / two-original gateway acceptance tests."""
import base64
import hashlib
import hmac
import io
import json
import os
import secrets
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path
import unittest
import zipfile
from unittest.mock import patch

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives.asymmetric import ec

import desktop
import desktop_books as api
import library_store
import manage
import test_library_store
import test_permissions
from test_device_access import signed


def b64(data):
    return base64.b64encode(data).decode()


def public(private=None):
    key = (private or ec.generate_private_key(ec.SECP256R1())).public_key()
    return b64(key.public_bytes(serialization.Encoding.X962,
                                serialization.PublicFormat.UncompressedPoint))


class GatewayImage(unittest.TestCase):
    def test_allowlisted_gateway_starts_without_a_source_mount(self):
        source = Path(__file__).resolve().parent
        rules = (source / ".dockerignore").read_text(encoding="utf-8").splitlines()
        self.assertEqual("**", rules[0])
        with tempfile.TemporaryDirectory() as directory:
            image = Path(directory)
            for module in source.glob("*.py"):
                if "!" + module.name in rules:
                    shutil.copyfile(module, image / module.name)
            # Match the Dockerfile smoke check. No development search path,
            # real service configuration, network listener or sampling thread.
            script = """
import sys
from pathlib import Path
sys.path.insert(0, str(Path.cwd()))
import gateway, monitor_node, manage, desktop_books, desktop_catalog
from unittest.mock import patch
for module in (desktop_books, desktop_catalog):
    assert Path(module.__file__).resolve().parent == Path.cwd().resolve()
state = Path("synthetic")
state.mkdir()
with patch.object(gateway.ops.Ops, "start"):
    gateway.Gateway(state, monitor=False)
"""
            subprocess.run([sys.executable, "-E", "-B", "-c", script],
                           check=True, cwd=image, timeout=30)


class Originals(unittest.TestCase):
    send = test_permissions.DesktopGrantTests.send
    signed_link = test_permissions.DesktopGrantTests.signed_link
    link = test_permissions.DesktopGrantTests.link
    pair = test_permissions.DesktopGrantTests.pair
    enroll = test_permissions.DesktopGrantTests.enroll
    issue = test_permissions.DesktopGrantTests.issue
    put = test_library_store.LibraryTest.put
    publish = test_library_store.LibraryTest.publish

    def setUp(self):
        no_ops = patch.object(test_permissions.gateway.ops.Ops, "start")
        no_ops.start()
        self.addCleanup(no_ops.stop)
        test_permissions.DesktopGrantTests.setUp(self)
        self.owner = self.root
        self.win, self.wid = self.enroll(["usage"])
        self.mac, self.mid = self.enroll(["monitor"])
        self.data = b"A" * library_store.CHUNK + "甲".encode()
        self.a = self.put(self.data)
        self.b = self.put("乙".encode())
        self.head = self.put(b"encrypted library index")
        self.second = int(api.time.time())
        with patch.object(api.time, "time", return_value=self.second):
            self.publish("", self.head, [self.a, self.b])
            self.windows = self.request(self.win)
            self.macos = self.request(self.mac)
        self.grant = {**self.windows, "action": "allow", "publication": self.listing()["publication"],
                      "head": self.head, "blob": self.a,
                      "size": len(self.data), "peer": public(), "nonce": b64(secrets.token_bytes(12)),
                      "box": b64(secrets.token_bytes(256))}
        self.session = dict(session=self.windows["session"])
        self.target = dict(**self.session, blob=self.a)

    def mobile(self, data, *, key=None, scheme="https", audience="seoul", ts=None):
        body = data if isinstance(data, bytes) else library_store.encode({"v": 1, **data})
        headers = signed(key or self.phone, api.PHONE, body, audience=audience, ts=ts).headers
        env = {"HTTP_" + k.upper().replace("-", "_"): val
               for k, val in headers.items() if k.startswith("X-")}
        return self.send("/pulse-edge" + api.PHONE, "POST", body, scheme=scheme, **env)

    def computer(self, action, payload, token=None, **extra):
        body = payload if isinstance(payload, bytes) else library_store.encode({"v": 1, **payload})
        return self.send(api.PREFIX + action, "POST", body,
                         HTTP_AUTHORIZATION="Bearer " + (token or self.win), **extra)

    def request(self, token):
        code, raw = self.computer("request", {"public": public()}, token)
        self.assertEqual(200, code, raw)
        result = json.loads(raw)
        now = result.pop("serverTimeMs")
        self.assertIs(type(now), int)
        self.assertTrue(0 < result["expires"] * 1000 - now <= api.TTL * 1000)
        return result

    def listing(self):
        status, raw = self.mobile(dict(action="list"))
        self.assertEqual(200, status)
        return json.loads(raw)

    def approve(self):
        with patch.object(api, "_now_ms", return_value=self.second * 1000):
            self.assertEqual(200, self.mobile(self.grant)[0])

    def revoke(self):
        self.assertEqual(200, self.mobile(dict(action="revoke", device=self.wid, **self.session))[0])

    def books(self, token, row):
        status, raw = self.computer("list", {"session": row["session"]}, token)
        self.assertEqual(200, status)
        return json.loads(raw)["books"]

    def test_explicit_book_only_pair_has_no_other_data_and_preserves_other_desktops(self):
        status, info = self.link(v=2, action="status")
        self.assertEqual(200, status)
        self.assertIs(True, info["bookRequests"])
        self.assertNotIn("booksOnly", info["supported"] + info["extraSupported"])
        for bad in (False, 1, "true", None):
            self.assertEqual(400, self.link(v=2, action="issue", grants=[], booksOnly=bad)[0])
        for grants in (["monitor"], ["netease"], ["booksOnly"], ["nodes"], ["flow"]):
            self.assertEqual(400, self.link(v=2, action="issue", grants=grants, booksOnly=True)[0])
        status, invite = self.link(v=2, action="issue", grants=[], booksOnly=True)
        self.assertEqual(200, status)
        self.assertEqual([], invite["grants"])
        self.assertIs(True, invite["booksOnly"])
        for grants, flag in ((["monitor"], True), (["netease"], True), ([], 1)):
            self.assertEqual(400, self.pair(v=2, code=invite["code"], grants=grants, booksOnly=flag)[0])
        self.assertEqual(403, self.pair(v=2, code=invite["code"], grants=["monitor"])[0])
        status, issued = self.pair(v=2, code=invite["code"], grants=[], booksOnly=True)
        self.assertEqual(200, status)
        self.assertIs(True, issued["booksOnly"])
        self.assertEqual([], issued["grants"])
        status, snapshot = self.link(v=2, action="status")
        self.assertEqual(200, status)
        device = next(row for row in snapshot["devices"] if row["device"] == issued["device"])
        self.assertFalse(device["legacy"])
        self.assertEqual([], device["grants"])
        self.assertEqual([], device["extraGrants"])
        for key, value in device.items():
            if key.endswith("Grants"):
                self.assertEqual([], value, key)
        token = issued["token"]
        headers = dict(HTTP_AUTHORIZATION="Bearer " + token)
        with patch.object(test_permissions.gateway, "codex") as usage, \
                patch.object(self.app.db, "nodes") as monitor:
            status, raw = self.send(**headers)
            usage.assert_not_called()
            monitor.assert_not_called()
            self.assertEqual([], self.calls)
        self.assertEqual(200, status)
        self.assertEqual({"device", "grants", "version", "generatedAt"}, set(json.loads(raw)))
        self.assertEqual([], json.loads(raw)["grants"])
        for path in ("summary", "processes/seoul", "nas"):
            self.assertEqual(403, self.send("/pulse-edge/desktop/insights/" + path, **headers)[0])
        self.assertEqual(403, self.send(test_permissions.NETEASE, "POST", b'{"op":"lists"}', **headers)[0])
        for path in ("status", "get/" + self.head + "/0", "get/" + self.b + "/0"):
            status, body = self.send("/pulse-edge/library/" + path, **headers)
            self.assertIn(status, (400, 401, 403))
            self.assertNotIn(self.b.encode(), body)
        row = self.request(token)
        self.assertEqual([], self.books(token, row))
        target = dict(session=row["session"], blob=self.a, index=0)
        self.assertEqual((403, b""), self.computer("chunk", target, token))
        self.assertEqual(200, self.mobile({**self.grant, **row})[0])
        self.assertEqual(1, len(self.books(token, row)))
        self.assertEqual(200, self.computer("chunk", target, token)[0])
        self.assertEqual((403, b""), self.computer("chunk", dict(target, blob=self.b), token))
        self.assertEqual(200, self.mobile(dict(action="revoke", device=row["device"],
                                               session=row["session"]))[0])
        self.assertEqual((403, b""), self.computer("chunk", target, token))
        self.assertEqual([], self.books(self.mac, self.macos))
        self.assertEqual(["monitor"], test_permissions.DesktopGrantTests.get(self, self.mac)[1]["grants"])
        self.assertEqual(["usage"], test_permissions.DesktopGrantTests.get(self, self.win)[1]["grants"])
        self.assertEqual(200, self.link(v=2, action="revoke", device=issued["device"])[0])
        self.assertEqual(403, self.computer("request", {"public": public()}, token)[0])

    def test_only_windows_may_receive_a_then_finish_exactly_once(self):
        self.assertEqual([], self.books(self.win, self.windows))
        self.assertEqual((403, b""), self.computer("chunk", dict(index=0, **self.target)))
        self.approve()
        self.assertEqual([], self.books(self.mac, self.macos))
        books = self.books(self.win, self.windows)
        self.assertEqual([{k: self.grant[k] for k in ("peer", "nonce", "box", "blob", "size")}], books)
        for token, sid, blob in [(self.mac, self.macos["session"], self.a),
                                 (self.mac, self.windows["session"], self.a),
                                 (self.win, self.windows["session"], self.b),
                                 (self.win, self.windows["session"], self.head),
                                 (self.win, self.windows["session"], "0" * 64)]:
            self.assertEqual((403, b""), self.computer("chunk", dict(index=0, session=sid, blob=blob), token))
        blocks = []
        for index in (0, 0, 1):
            code, raw = self.computer("chunk", dict(**self.target, index=index))
            self.assertEqual(200, code)
            self.assertEqual(hashlib.sha256(raw[32:]).digest(), raw[:32])
            blocks.append(raw[32:])
        self.assertEqual(blocks[0], blocks[1])
        self.assertEqual(self.data, b"".join(blocks[1:]))
        self.assertEqual(200, self.computer("finish", self.target)[0])
        self.assertEqual((403, b""), self.computer("finish", self.target))
        self.assertEqual((403, b""), self.computer("list", self.session))
        self.assertEqual([], self.books(self.mac, self.macos))

    def test_android_format_envelope_and_nested_original_round_trip(self):
        def archive(name, data):
            stream = io.BytesIO()
            with zipfile.ZipFile(stream, "w", zipfile.ZIP_DEFLATED) as bundle:
                bundle.writestr(name, data)
            return stream.getvalue()

        def entry(data, name):
            with zipfile.ZipFile(io.BytesIO(data)) as bundle:
                self.assertEqual([name], bundle.namelist())
                return bundle.read(name)

        # LibraryBooks.saveOriginal and ArchiveCipher.seal use one key per header.
        original = "甲的合成阅读内容。\n".encode()
        index_key = secrets.token_bytes(32)
        header = b"LITZBAK1" + secrets.token_bytes(24)
        obj_key = hmac.digest(index_key, b"litz-book-v1" + header, "sha256")
        segments = bytearray(header)
        for seq, part in enumerate((archive("original", original), b"")):
            counter = seq.to_bytes(4, "big")
            length = len(part).to_bytes(4, "big")
            segments.extend(length)
            segments.extend(AESGCM(obj_key).encrypt(header[-8:] + counter, part, header + counter + length))
        outer = archive("litz-v1.enc", bytes(segments))
        blob = self.put(outer)
        head = self.put(b"synthetic current index")
        self.publish(self.head, head, [blob, self.b])
        win, mac, phone = [ec.generate_private_key(ec.SECP256R1()) for _ in range(3)]
        code, raw = self.computer("request", {"public": public(win)})
        self.assertEqual(200, code)
        reg = json.loads(raw)
        reg.pop("serverTimeMs")
        peer = public(phone)
        nonce = secrets.token_bytes(12)
        aad = "\n".join(("litz-desktop-book-v1", self.wid, reg["session"], str(reg["expires"]),
                         reg["public"], peer, blob, str(len(outer)))).encode("ascii")

        def cipher(local, remote):
            material = ec.EllipticCurvePublicKey.from_encoded_point(
                ec.SECP256R1(), base64.b64decode(remote))
            secret = local.exchange(ec.ECDH(), material)
            return AESGCM(HKDF(hashes.SHA256(), 32, nonce, aad).derive(secret))

        fields = library_store.encode(dict(key=b64(obj_key), title="甲", ext="txt",
                                           length=len(original), hash=hashlib.sha256(original).hexdigest()))
        box = cipher(phone, reg["public"]).encrypt(nonce, fields, aad)
        grant = dict(reg, action="allow", publication=self.listing()["publication"],
                     head=head, blob=blob, size=len(outer),
                     peer=peer, nonce=b64(nonce), box=b64(box))
        self.assertEqual(200, self.mobile(grant)[0])
        self.assertEqual([], self.books(self.mac, self.macos))
        ticket, = self.books(self.win, reg)
        for forbidden in (head, self.b, b64(obj_key), b64(index_key), "甲"):
            self.assertNotIn(forbidden, json.dumps(ticket, ensure_ascii=False))
        encrypted = base64.b64decode(ticket["box"])
        with self.assertRaises(InvalidTag):
            cipher(mac, peer).decrypt(nonce, encrypted, aad)
        with self.assertRaises(InvalidTag):
            cipher(win, peer).decrypt(nonce, encrypted, aad + b"x")
        ref = json.loads(cipher(win, peer).decrypt(nonce, encrypted, aad))
        target = dict(session=reg["session"], blob=blob)
        code, raw = self.computer("chunk", dict(target, index=0))
        self.assertEqual(200, code)
        self.assertEqual(hashlib.sha256(raw[32:]).digest(), raw[:32])
        self.assertEqual(blob, hashlib.sha256(raw[32:]).hexdigest())
        decoded = entry(raw[32:], "litz-v1.enc")
        key = AESGCM(base64.b64decode(ref["key"]))
        offset = 32
        chunks = []
        for seq in range(2):
            counter = seq.to_bytes(4, "big")
            count = decoded[offset:offset+4]
            end = offset + 20 + int.from_bytes(count, "big")
            chunks.append(key.decrypt(decoded[24:32] + counter, decoded[offset+4:end],
                                      decoded[:32] + counter + count))
            offset = end
        self.assertEqual((len(decoded), b""), (offset, chunks[-1]))
        content = entry(chunks[0], "original")
        self.assertEqual((original, ref["length"], ref["hash"]),
                         (content, len(content), hashlib.sha256(content).hexdigest()))
        self.assertEqual(200, self.computer("finish", target)[0])

    def test_signed_owner_and_transport_only(self):
        self.assertEqual(401, self.mobile(self.grant, key=ec.generate_private_key(ec.SECP256R1()))[0])
        self.assertEqual(401, self.mobile(self.grant, audience="hub")[0])
        self.assertEqual(401, self.mobile(self.grant, scheme="http")[0])
        self.assertEqual(401, self.send("/pulse-edge" + api.PHONE, "POST", b"{}")[0])
        legacy = desktop.issue(self.root)
        self.assertEqual((403, b""), self.computer("request", {"public": public()}, legacy))
        for extra in (dict(QUERY_STRING="x"), dict(HTTP_TRANSFER_ENCODING="chunked"), dict(scheme="http")):
            self.assertIn(self.computer("list", self.session, **extra)[0], (400, 401))
        self.assertEqual(401, self.send("/pulse-edge/library/get/" + self.a + "/0",
                                        HTTP_AUTHORIZATION="Bearer " + self.win)[0])

    def test_reject_ambiguous_paths_wrong_types_and_stale_versions(self):
        for change in ({"device": self.mid}, {"public": public()}, {"expires": 0},
                       {"size": True}, {"size": len(self.data) + 1}, {"size": api.MAX_BYTES + 1},
                       {"blob": self.head}, {"blob": "../x"}, {"head": "1" * 64},
                       {"nonce": "?"}, {"peer": b64(bytes(65))}, {"box": "x"},
                       {"publication": None}, {"publication": "0" * 32}, {"serverTimeMs": 1},
                       {"path": "secret"}, {"v": True}, {"master": "never"}):
            self.assertIn(self.mobile({**self.grant, **change})[0], (400, 403, 409), change.keys())
        legacy = self.grant.copy()
        legacy.pop("publication")
        self.assertEqual(400, self.mobile(legacy)[0])
        self.assertEqual(400, self.mobile(b'{"v":1,"action":"list","action":"allow"}')[0])
        self.assertEqual(400, self.computer("request", b'{"v":1,"public":false}')[0])
        self.approve()
        self.assertEqual(409, self.mobile(self.grant)[0])
        for index in (False, -1, 2, 260, "0", 0.0):
            self.assertEqual(400, self.computer("chunk", dict(index=index, **self.target))[0])
        self.assertEqual(400, self.computer("chunk", dict(index=0, path="a", **self.target))[0])
        self.publish(self.head, self.put(b"new index"), [self.a, self.b])
        self.assertEqual((403, b""), self.computer("finish", self.target))
        self.assertEqual((403, b""), self.computer("chunk", dict(index=0, **self.target)))

    def republish_before_delivery(self):
        other = self.put(b"synthetic second index")
        # No book endpoint or client poll between H1 -> H2 -> H1.
        with patch.object(library_store.time, "time", return_value=self.windows["expires"] - api.TTL):
            self.publish(self.head, other, [self.a, self.b])
            self.publish(other, self.head, [self.a, self.b])

    def test_same_second_rollback_forbids_chunk_without_intervening_poll(self):
        self.approve()
        self.republish_before_delivery()
        self.assertEqual((403, b""), self.computer("chunk", dict(index=0, **self.target)))

    def test_same_second_rollback_forbids_finish_without_intervening_poll(self):
        self.approve()
        for index in (0, 1):
            self.assertEqual(200, self.computer("chunk", dict(index=index, **self.target))[0])
        self.republish_before_delivery()
        self.assertEqual((403, b""), self.computer("finish", self.target))

    def test_rollback_during_read_or_before_phone_confirmation_needs_new_approval(self):
        self.republish_before_delivery()
        self.assertEqual(409, self.mobile(self.grant)[0])
        current = self.listing()["publication"]
        self.assertNotEqual(self.grant["publication"], current)
        self.assertEqual(200, self.mobile(dict(self.grant, publication=current))[0])
        read = api._chunk

        def late(*args):
            data = read(*args)
            other = hashlib.sha256(b"synthetic second index").hexdigest()
            self.publish(self.head, other, [self.a, self.b])
            self.publish(other, self.head, [self.a, self.b])
            return data

        with patch.object(api, "_chunk", late):
            self.assertEqual((403, b""), self.computer("chunk", dict(index=0, **self.target)))
        self.assertEqual((403, b""), self.computer("finish", self.target))
        self.assertEqual([], self.books(self.mac, self.macos))

    def test_old_library_gets_one_marker_but_old_approval_never_inherits_it(self):
        self.approve()
        directory = self.root / "library-v1"
        editions = library_store.state(directory)
        old = editions.pop("publication")
        library_store.atomic(directory / "editions.json", library_store.encode(editions))
        state = api._load(self.root)
        del state[self.wid]["ticket"]["publication"]
        library_store.atomic(self.root / api.STATE, library_store.encode({"v": 1, "sessions": state}))
        self.assertEqual((403, b""), self.computer("finish", self.target))
        self.assertNotIn("publication", library_store.state(directory))
        listing = self.listing()
        self.assertEqual([self.mid], [r["device"] for r in listing["devices"]])
        self.assertRegex(listing["publication"], "^[a-f0-9]{32}$")
        self.assertNotEqual(old, listing["publication"])
        self.assertEqual(listing["publication"], self.listing()["publication"])
        self.assertEqual(dict(editions, publication=listing["publication"]), library_store.state(directory))
        fresh = self.request(self.win)
        self.assertEqual(200, self.mobile({**self.grant, **fresh, "publication": listing["publication"]})[0])
        self.assertEqual(1, len(self.books(self.win, fresh)))

    def test_signed_phone_clock_skew_does_not_change_expiry_or_relax_credentials(self):
        self.approve()
        end = self.windows["expires"]
        with patch.object(api.time, "time", return_value=end - 45):
            for skew in (-5, 60):
                status, raw = self.mobile(dict(action="list"), ts=end - 45 + skew)
                self.assertEqual(200, status)
                result = json.loads(raw)
                self.assertEqual((end - 45) * 1000, result["serverTimeMs"])
                self.assertEqual({self.wid, self.mid}, {r["device"] for r in result["devices"]})
                self.assertTrue(all(r["expires"] == end for r in result["devices"]))
            revoke = dict(action="revoke", device=self.wid, **self.session)
            self.assertEqual(401, self.mobile(revoke, ts=end - 45 + 121)[0])
            self.assertEqual(200, self.mobile(revoke, ts=end - 45 + 60)[0])
            self.assertEqual((403, b""), self.computer("finish", self.target))

    def test_server_clock_retry_requery_near_expiry_and_final_checks(self):
        now = self.second * 1000 + 125
        with patch.object(api, "_now_ms", return_value=now):
            status, raw = self.computer("request", {"public": self.windows["public"]})
            self.assertEqual(200, status)
            self.assertEqual(dict(self.windows, serverTimeMs=now), json.loads(raw))
            self.assertEqual(now, self.listing()["serverTimeMs"])
        self.approve()
        end = self.windows["expires"] * 1000
        with patch.object(api, "_now_ms", return_value=end - 45000):
            listing = self.listing()
            self.assertEqual(end - 45000, listing["serverTimeMs"])
            self.assertEqual(2, len(listing["devices"]))
            code, raw = self.computer("list", self.session)
            self.assertEqual(200, code)
            self.assertEqual(end - 45000, json.loads(raw)["serverTimeMs"])
            self.assertNotIn(b"publication", raw)
            self.assertNotIn(self.grant["publication"].encode(), raw)
        with patch.object(api, "_now_ms", return_value=end - 1):
            self.assertEqual(200, self.computer("chunk", dict(index=0, **self.target))[0])
        with patch.object(api, "_now_ms", return_value=end):
            self.assertEqual((403, b""), self.computer("finish", self.target))
            self.assertEqual([], self.listing()["devices"])

    def test_impossible_duration_is_pruned_independently(self):
        self.approve()
        for skew in (-5, 60):
            status, raw = self.mobile(dict(action="list"), ts=self.second + skew)
            self.assertEqual(200, status)
            self.assertEqual(2, len(json.loads(raw)["devices"]))
        state = api._load(self.root)
        state[self.mid]["expires"] = self.second + api.TTL + 1
        library_store.atomic(self.root / api.STATE, library_store.encode({"v": 1, "sessions": state}))
        with patch.object(api, "_now_ms", return_value=self.second * 1000):
            self.assertEqual([self.wid], [r["device"] for r in self.listing()["devices"]])
            self.revoke()

    def test_expiry_during_chunk_discards_bytes(self):
        self.approve()
        read = api._chunk
        with patch.object(api, "_now_ms", return_value=self.windows["expires"] * 1000 - 1) as now:
            def late(*args):
                data = read(*args)
                now.return_value += 1
                return data

            with patch.object(api, "_chunk", late):
                self.assertEqual((403, b""), self.computer("chunk", dict(index=0, **self.target)))

    def test_reject_pending_request_and_revoke_near_expiry_are_session_scoped(self):
        self.approve()
        with patch.object(api, "_now_ms", return_value=self.windows["expires"] * 1000 - 45000):
            pending = {"action": "revoke", "device": self.mid, "session": self.macos["session"]}
            self.assertEqual(403, self.mobile(dict(pending, device=self.wid))[0])
            self.assertEqual(200, self.mobile(pending)[0])
            self.assertEqual(403, self.computer("list", {"session": pending["session"]}, self.mac)[0])
            replacement = self.request(self.mac)
            self.assertEqual(403, self.mobile(pending)[0])
            self.assertEqual(1, len(self.books(self.win, self.windows)))
            self.revoke()
            self.assertEqual((403, b""), self.computer("chunk", dict(index=0, **self.target)))
            self.assertEqual([], self.books(self.mac, replacement))

    def test_revoke_while_reading_discards_bytes_and_cannot_resurrect(self):
        self.approve()
        read = api._chunk

        def late(*args):
            data = read(*args)
            self.revoke()
            return data

        with patch.object(api, "_chunk", late):
            self.assertEqual((403, b""), self.computer("chunk", dict(index=0, **self.target)))
        self.assertEqual((403, b""), self.computer("finish", self.target))
        self.assertEqual((403, b""), self.mobile(self.grant))
        self.assertEqual([], self.books(self.mac, self.macos))
        self.assertEqual([], self.books(self.win, self.request(self.win)))

    def test_disconnect_replaced_session_and_device_withdrawal_are_scoped(self):
        self.approve()
        current = self.request(self.win)
        self.assertEqual((403, b""), self.computer("close", self.session))
        self.assertEqual([], self.books(self.win, current))
        self.assertEqual(200, self.computer("close", dict(session=current["session"]))[0])
        self.assertEqual(200, self.link(v=2, action="revoke", device=self.wid)[0])
        self.assertEqual((403, b""), self.computer("request", dict(public=public())))
        self.assertEqual([], self.books(self.mac, self.macos))

    def test_revoke_parent_device_or_rotate_owner(self):
        self.approve()
        self.assertEqual(200, self.link(v=2, action="revoke", device=self.wid)[0])
        self.assertEqual((403, b""), self.computer("chunk", dict(index=0, **self.target)))
        self.assertEqual([self.mid], [r["device"] for r in json.loads(
            self.mobile(dict(action="list"))[1])["devices"]])
        self.assertEqual([], self.books(self.mac, self.macos))

    def test_changed_owner_and_disabled_policy_fail_closed(self):
        self.approve()
        other = ec.generate_private_key(ec.SECP256R1())
        body = manage.pair(self.root, replace=True).encode()
        self.assertEqual((403, b""), self.computer("list", self.session))
        self.assertTrue(self.app.phone["hub"].verify(signed(other, "/device/activate", body)))
        self.assertEqual(401, self.mobile(dict(action="list"))[0])
        self.assertEqual([], json.loads(self.mobile(dict(action="list"), key=other)[1])["devices"])
        self.assertEqual((403, b""), self.computer("finish", self.target))
        manage.revoke(self.root)
        self.assertEqual((403, b""), self.computer("request", dict(public=public())))

    def test_expiry_and_private_state(self):
        self.approve()
        path = self.root / api.STATE
        raw = path.read_bytes()
        self.assertNotIn(self.win.encode(), raw)
        self.assertNotIn(self.b.encode(), raw)
        if os.name == "posix":
            self.assertEqual(0, path.stat().st_mode & 0o077)
        with patch.object(api.time, "time", return_value=self.windows["expires"]):
            self.assertEqual((403, b""), self.computer("list", self.session))
        self.assertEqual((403, b""), self.computer("finish", self.target))
        path.write_bytes(b"{")
        self.assertNotEqual(200, self.computer("request", dict(public=public()))[0])

    def test_altered_length_never_served(self):
        self.approve()
        (self.root / "library-v1" / (self.a + ".blob")).write_bytes(b"truncated")
        self.assertEqual((403, b""), self.computer("chunk", dict(index=0, **self.target)))
