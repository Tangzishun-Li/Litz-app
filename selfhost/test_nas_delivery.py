"""Simulated provider, local extractor and NAS. No real music or account required."""
from email.message import Message
import hashlib
import io
import json
import os
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.parse import parse_qs, urlsplit
from wsgiref.util import setup_testing_defaults

from collection_service import Catalog
from fnos import receiver
import gateway
import nas_delivery as audio


class Reply(io.BytesIO):
    def __init__(self, payload, status=200, *, chunked=False):
        super().__init__(payload)
        self.status, self.chunked = status, chunked
        self.headers = Message()
        self.headers["Content-Type"] = "audio/mpeg"
        self.headers["Content-Disposition"] = 'attachment; filename="do-not-use.mp3"'
        self.headers["Set-Cookie"] = "must-not-forward"
        if chunked:
            self.headers["Transfer-Encoding"] = "chunked"
        else:
            self.headers["Content-Length"] = str(len(payload))


# Valid frame lengths and timing. Synthetic padding only, no recorded audio.
FRAME = bytes.fromhex("ff fb 94 00") + bytes(380)  # 128 kbps / 48 kHz, 0.024 s
TAG = b"ID3\x04\x00\x00\x00\x00\x00\x08" + b"cover123"
FILE = TAG + FRAME * 500
RIGHTS = dict(id=701, fee=0, st=0, pl=320000, dl=320000)
COVER = "https://p1.music.126.net/cover.jpg"
OPTION = "LITZ_NAS_ACCOUNT_AUDIO"


class AccountDelivery(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        self.app = gateway.Gateway(self.home, monitor=False)
        self.lib = self.app.db
        self.use(patch.dict(os.environ, {OPTION: "1"}))
        self.rights = self.use(patch.object(audio, "HTTPSConnection"))
        self.local = self.use(patch.object(audio, "HTTPConnection"))
        self.use(patch.object(self.lib.engine, "query", side_effect=AssertionError("real request")))
        self.cards = self.use(patch.object(self.lib.personal, "cards", return_value=[{}], create=True))
        self.use(patch.object(self.lib.personal, "session_lock", threading.RLock(), create=True))
        self.scope = self.use(patch.object(self.lib.personal, "account_scope", return_value="a"*32, create=True))
        self.permissions()
        self.reply = Reply(FILE)
        self.local.return_value.getresponse.return_value = self.reply
        src = Catalog()
        src.feed('<li class="song-card" data-id="701" data-source="netease" data-name="Signal" '
                 'data-artist="Wind" data-album="Night" data-duration="12" data-cover="' + COVER + '">')
        self.track, = src.items.values()
        self.lib.remember_tracks([self.track])
        self.nas, self.token = self.pair("nas")
        self.auth = "Bearer " + self.token
        self.option("netease_scope", "a"*32)
        self.option("netease_bound", "1")
        self.lib.control(dict(op="queue", keys=[self.track["key"]]))

    def use(self, mock):
        value = mock.start()
        self.addCleanup(mock.stop)
        return value

    def option(self, key, val):
        with self.lib.connect() as c:
            c.execute("INSERT OR REPLACE INTO options VALUES(?,?)", (key, val))

    def permissions(self, **updates):
        self.rights.return_value.getresponse.return_value = Reply(json.dumps({
            "code": 200, "data": [dict(RIGHTS, **updates)]}).encode())

    def pair(self, kind):
        row = self.lib.pair({"kind": kind, "name": "test"})
        body = json.dumps(dict(code=row["code"], kind=kind))
        return row["id"], self.lib.worker("/agent/join", "", body)["token"]

    def claim(self, audio="v1"):
        data = {} if not audio else dict(audio=audio)
        self.offer = self.lib.worker("/agent/claim", self.auth, json.dumps(data))
        self.request = {k: self.offer[k] for k in ("job", "lease")}
        return self.offer

    def send(self, auth=None, body=None, **changes):
        env = {}
        setup_testing_defaults(env)
        if body is None:
            body = json.dumps(self.request).encode()
        env.update(PATH_INFO="/pulse-edge/agent/audio", REQUEST_METHOD="POST",
                   HTTP_AUTHORIZATION=self.auth if auth is None else auth,
                   CONTENT_LENGTH=str(len(body)), **{"wsgi.input": io.BytesIO(body)})
        env.update(changes)
        response = []
        stream = self.app(env, lambda code, headers: response.extend([int(code[:3]), dict(headers)]))
        return response[0], response[1], stream

    def denied(self, status, **request):
        code, fields, stream = self.send(**request)
        self.assertEqual(status, code)
        self.assertEqual("no-store", fields["Cache-Control"])
        self.assertNotIn("Set-Cookie", fields)
        self.assertNotIn(self.token.encode(), b"".join(stream))

    def expire(self):
        with self.lib.connect() as c:
            c.execute("UPDATE jobs SET changed=0")

    def test_legacy_off_other_sources_and_changing_account(self):
        with patch.dict(os.environ, {OPTION: "0"}):
            self.assertNotIn("audio", self.claim())
            self.denied(409)
        self.expire()
        self.assertNotIn("audio", self.claim(None))
        self.denied(409)
        self.expire()
        self.option("netease_bound", "0")
        self.assertEqual("unavailable", self.claim()["audio"])
        self.denied(409)
        self.expire()
        with self.lib.connect() as c:
            c.execute("DELETE FROM jobs")
        self.lib.control(dict(op="queue", keys=[self.track["key"]]))
        self.assertNotIn("audio", self.claim())
        self.denied(409)
        with self.lib.connect() as c:
            other = dict(self.track, source="other")
            self.assertNotIn("audio", audio.offer(c, "", {"audio": "v1"}, {"track": other}))
            c.execute("INSERT INTO options VALUES('netease_changing','1')")
            self.assertEqual("unavailable", audio.offer(c, "", {"audio": "v1"}, {"track": self.track})["audio"])
        self.rights.assert_not_called()
        self.local.assert_not_called()

    def test_lease_owner_route_size_and_parameter_boundary(self):
        self.assertEqual("v1", self.claim()["audio"])
        self.denied(401, auth="")
        self.denied(401, auth="Bearer " + self.pair("node")[1])
        self.denied(401, auth="Bearer " + "f"*64)
        self.denied(401, REQUEST_METHOD="GET")
        self.denied(401, PATH_INFO="/pulse/agent/audio")
        self.denied(400, QUERY_STRING="url=bad")
        self.denied(413, body=b"x"*4097)
        self.denied(400, HTTP_TRANSFER_ENCODING="chunked")
        self.denied(400, body=b'{"job":"x","job":"y"}')
        self.denied(400, body=json.dumps(dict(self.request, id="702")).encode())
        self.denied(409, body=json.dumps(dict(self.request, lease="0"*32)).encode())
        self.denied(409, body=json.dumps(dict(self.request, job="0"*24)).encode())
        self.expire()
        self.denied(409)
        self.rights.assert_not_called()
        self.local.assert_not_called()

    def test_switch_pause_expiry_and_unpair_before_fetch(self):
        self.claim()
        self.option("netease_scope", "b"*32)
        self.denied(409)
        self.option("netease_scope", "a"*32)
        self.lib.control({"op":"pause"})
        self.denied(409)
        self.lib.control({"op":"resume"})
        self.lib.manage("remove", {"id":self.nas})
        self.denied(401)
        self.rights.assert_not_called()
        self.local.assert_not_called()

    def test_no_anonymous_fallback_when_not_authorized(self):
        self.claim()
        self.permissions(pl=320000, dl=0)
        self.denied(403)
        self.denied(409)  # offer is one use, even on failure
        self.expire()
        self.claim()
        self.permissions()
        self.cards.return_value = []
        self.denied(403)
        self.local.assert_not_called()

    def test_offer_rejects_different_token_track_or_session_before_dispatch(self):
        self.claim()
        with self.lib.connect() as c:
            c.execute("UPDATE clients SET token=? WHERE kind='nas'", (hashlib.sha256(b"f"*64).hexdigest(),))
        self.denied(409, auth="Bearer " + "f"*64)
        self.rights.assert_not_called()
        with self.lib.connect() as c:
            c.execute("UPDATE clients SET token=? WHERE kind='nas'", (hashlib.sha256(self.token.encode()).hexdigest(),))
        self.scope.return_value = ""
        self.denied(409)
        self.local.return_value.request.assert_not_called()
        with self.assertRaises(audio.Problem):
            audio._metadata(dict(self.track, id="702"))

    def test_manual_retry_preserves_origin_and_new_explicit_queue_rebinds(self):
        key = self.track["key"]
        self.lib.manage("remove", {"id": self.nas})
        self.nas, self.token = self.pair("nas")
        self.auth = "Bearer " + self.token
        self.lib.control(dict(op="retry", keys=[key]))
        self.option("netease_scope", "b"*32)
        self.assertEqual("unavailable", self.claim()["audio"])
        self.denied(409)
        self.lib.worker("/agent/finish", self.auth, json.dumps(dict(self.request, detail="unavailable")))
        self.lib.control(dict(op="cancel", keys=[key]))
        with self.lib.connect() as c:
            self.assertFalse(c.execute("SELECT 1 FROM nas_job_origin").fetchone())
        self.lib.control(dict(op="queue", keys=[key]))
        self.assertEqual("v1", self.claim()["audio"])
        with self.lib.connect() as c:
            c.execute("DELETE FROM nas_job_origin")
        self.denied(409)
        self.rights.assert_not_called()

    def test_upgrade_does_not_grant_current_account_to_old_jobs(self):
        with self.lib.connect() as c:
            c.execute("DELETE FROM nas_job_origin")
            audio.ensure(c)
        self.assertEqual("unavailable", self.claim()["audio"])
        self.denied(409)
        self.rights.assert_not_called()

    def trial_then_rollback(self):
        # Same durable scope and binding after rollback. Only the epoch records
        # that the backend briefly held another session during this request.
        with self.lib.personal.session_lock:
            self.lib.personal.follow_epoch = "c"*32
            self.option("netease_changing", "1")
            with self.lib.connect() as c:
                c.execute("DELETE FROM options WHERE k='netease_changing'")
                self.assertEqual("a"*32, audio._scope(c))

    def test_trial_rollback_during_account_lookup_stops_before_dispatch(self):
        self.lib.personal.follow_epoch = "b"*32
        self.claim()
        def cards(owner):
            self.trial_then_rollback()
            return [{}]
        self.cards.side_effect = cards
        self.denied(409)
        self.local.return_value.request.assert_not_called()

    def test_trial_rollback_before_response_disallows_body(self):
        self.lib.personal.follow_epoch = "b"*32
        self.claim()
        def response():
            self.trial_then_rollback()
            return self.reply
        self.local.return_value.getresponse.side_effect = response
        self.denied(409)
        self.local.return_value.request.assert_called_once()
        self.assertTrue(self.reply.closed)

    def test_trial_rollback_after_last_block_withholds_completion_digest(self):
        self.lib.personal.follow_epoch = "b"*32
        self.claim()
        code, _, body = self.send()
        self.assertEqual(200, code)
        stream = iter(body)
        data = b"".join(next(stream) for _ in range(0, len(FILE), 65536))
        self.assertEqual(FILE, data)
        self.trial_then_rollback()
        self.assertEqual(b"", b"".join(stream))

    def test_ambiguous_paid_preview_and_bad_provider_replies(self):
        def reject():
            with self.assertRaises(audio.Problem):
                audio._quality("701", 180)
        for changes in (dict(dl=False), dict(dl=0), dict(pl=0), dict(st=-1), dict(fee=1),
                        dict(id=702), dict(freeTrialInfo={"start":0}), dict(preview_only=True)):
            self.permissions(**changes)
            reject()
        for raw in (b"{}", b'{"code":200,"data":[]}', b'{"code":200,"data":[{"id":701}]}',
                    b"<html>", b"x"*32769):
            self.rights.return_value.getresponse.return_value = Reply(raw)
            reject()
        self.rights.return_value.getresponse.return_value = Reply(b"redirect", 302)
        reject()
        self.permissions(dl=128000)
        self.assertEqual("standard", audio._quality("701", 180))
        self.local.assert_not_called()

    def test_origin_and_extractor_cannot_be_redirected(self):
        for origin in ("https://server.invalid/music/", "http://127.0.0.1:8080/other/",
                       "http://music-dl:8080/music/?", "http://music-dl:8080@server.invalid/music/"):
            with self.assertRaises(audio.Problem):
                audio._origin(origin)
        self.assertNotIn("cover", audio._metadata(dict(self.track, cover="http://example.invalid/cover")))
        self.claim()
        self.reply.status = 302
        self.denied(502)
        self.expire()
        self.claim()
        self.permissions()
        expanded = Reply(FILE)
        expanded.headers.replace_header("Content-Length", str(audio.LIMIT + 1))
        self.local.return_value.getresponse.return_value = expanded
        self.denied(413)

    def test_body_is_bounded_one_shot_and_stops_after_revocation(self):
        self.claim()
        code, _, body = self.send()
        self.assertEqual(200, code)
        self.denied(429)
        stream = iter(body)
        self.assertEqual(FILE[:65536], next(stream))
        self.lib.manage("remove", {"id": self.nas})
        # A cut stream must never contain a valid completion digest.
        tail = b"".join(stream)
        self.assertFalse(tail.endswith(hashlib.sha256(FILE).digest()))
        self.assertTrue(self.reply.closed)
        self.denied(401)

    def test_streaming_with_and_without_fixed_length(self):
        for chunked in (False, True):
            self.permissions()
            self.local.return_value.getresponse.return_value = Reply(FILE, chunked=chunked)
            self.claim()
            code, fields, data = self.send()
            self.assertEqual(200, code)
            self.assertEqual("no-store", fields["Cache-Control"])
            self.assertEqual(receiver.ACCOUNT_MIME, fields["Content-Type"])
            self.assertNotIn("Set-Cookie", fields)
            self.assertNotIn("Content-Disposition", fields)
            self.assertEqual(None if chunked else str(len(FILE)+32), fields.get("Content-Length"))
            self.assertEqual(FILE + hashlib.sha256(FILE).digest(), b"".join(data))
            self.denied(409)
            self.expire()
        self.rights.assert_called_with("music.163.com", timeout=4)
        args, kwargs = self.rights.return_value.request.call_args
        self.assertEqual("GET", args[0])
        self.assertEqual({"ids":["[701]"]}, parse_qs(urlsplit(args[1]).query))
        self.assertNotIn("Cookie", kwargs["headers"])
        path = urlsplit(self.local.return_value.request.call_args.args[1])
        self.assertEqual("/music/download", path.path)
        self.assertEqual({"embed":["1"], "id":["701"], "source":["netease"], "artist":["Wind"],
                          "name":["Signal"], "album":["Night"], "cover":[COVER], "quality":["high"]},
                         parse_qs(path.query))

    def test_full_round_trip_and_no_second_download_on_replayed_finish(self):
        def worker(action, data, token):
            return self.lib.worker("/agent/" + action, "Bearer " + token, json.dumps(data))
        def download(req, timeout):
            self.assertEqual(receiver.EDGE + "audio", req.full_url)
            self.assertEqual("POST", req.get_method())
            self.assertEqual({"job", "lease"}, set(json.loads(req.data)))
            code, metadata, stream = self.send(req.get_header("Authorization"), req.data)
            self.assertEqual(200, code)
            payload = Reply(b"".join(stream))
            payload.headers = metadata
            return payload
        original = receiver.receive
        with patch.object(receiver, "call", worker), patch.object(receiver.client, "open", side_effect=download) as net, \
                patch.object(receiver, "receive", side_effect=lambda item, **kw: original(item, self.home, **kw)):
            self.assertEqual(1, receiver.cycle(self.token, self.home))
            self.assertEqual(FILE, next(self.home.glob("*.mp3")).read_bytes())
            receipt = json.loads((self.home/"receipt.json").read_bytes())
            self.assertEqual("saved", receipt["detail"])
            self.assertEqual(len(FILE), receipt["bytes"])
            self.assertTrue(worker("finish", receipt, self.token)["ok"])
            self.assertGreaterEqual(receiver.cycle(self.token, self.home), 10)
            self.assertEqual(1, net.call_count)
            self.assertFalse((self.home/"receipt.json").exists())

    def test_incomplete_corrupt_or_preview_never_saved(self):
        claim = self.claim()
        req = receiver._account_request(claim, self.token)
        for raw in (FILE, FILE + bytes(32), FRAME * 125, FILE[:-1], b"<html>" * 999):
            payload = raw if raw in (FILE, FILE + bytes(32)) else raw + hashlib.sha256(raw).digest()
            response = Reply(payload, chunked=True)
            response.headers.replace_header("Content-Type", receiver.ACCOUNT_MIME)
            with patch.object(receiver.client, "open", return_value=response) as net:
                self.assertEqual(("invalid", 0), receiver.receive(self.track, self.home, delivery=req))
                self.assertEqual(1, net.call_count)
            self.assertEqual([], list(self.home.glob("*.part")))
            self.assertEqual([], list(self.home.glob("*.mp3")))
        failure = HTTPError(receiver.EDGE + "audio", 403, "", {}, None)
        with patch.object(receiver.client, "open", side_effect=failure) as net:
            self.assertEqual(("unavailable", 0), receiver.receive(self.track, self.home, delivery=req))
            self.assertEqual(1, net.call_count)

    def test_only_complete_existing_mp3_is_reused_without_writing(self):
        req = receiver._account_request(self.claim(), self.token)
        path = self.home / ("Wind - Signal [" + self.track["key"][:12] + "].mp3")
        with patch.object(receiver.client, "open", side_effect=AssertionError("existing")):
            path.write_bytes(FRAME * 125)
            self.assertEqual(("invalid", 0), receiver.receive(self.track, self.home, delivery=req))
            self.assertEqual(FRAME * 125, path.read_bytes())
            path.write_bytes(FILE)
            self.assertEqual(("exists", len(FILE)), receiver.receive(self.track, self.home, delivery=req))

    def test_legacy_cover_is_limited_to_the_provider_and_format_is_preserved(self):
        for cover in (COVER, "https://server.invalid/redirect", "https://p1.music.126.net/a?secret=x"):
            source = Reply(b"fLaC" + bytes(9910))
            target = self.home / str(len(list(self.home.iterdir())))
            target.mkdir()
            with patch.object(receiver.client,"open",return_value=source) as net:
                self.assertEqual(("saved", 9914), receiver.receive(dict(self.track, cover=cover), target))
                params = parse_qs(urlsplit(net.call_args.args[0]).query)
                self.assertEqual([COVER] if cover == COVER else None, params.get("cover"))
                self.assertNotIn("quality", params)
            self.assertTrue(next(target.glob("*.flac")).is_file())
