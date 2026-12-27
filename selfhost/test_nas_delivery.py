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
import music_quality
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
FRAME320 = bytes.fromhex("ff fb e0 00") + bytes(1040)  # 320 kbps / 44.1 kHz, 0.026 s
FILE320 = TAG + FRAME320 * 460


def synthetic_cover_tag(size):
    image = b"\xff\xd8\xff" + bytes(size - 5) + b"\xff\xd9"
    picture = b"\0image/jpeg\0\x03\0" + image
    frame = b"APIC" + len(picture).to_bytes(4, "big") + b"\0\0" + picture
    length = bytes((len(frame) >> shift) & 127 for shift in (21, 14, 7, 0))
    return b"ID3\x03\0\0" + length + frame


def synthetic_flac(seconds=12, rate=44100, channels=2, bits=16):
    total = rate * seconds
    stream = bytearray(34)
    packed = (rate << 44) | ((channels - 1) << 41) | ((bits - 1) << 36) | total
    stream[10:18] = packed.to_bytes(8, "big")
    metadata = bytes([0x80, 0, 0, 34]) + bytes(stream)
    return b"fLaC" + metadata + bytes([0xFF, 0xF8]) + bytes(2048)


FLAC = synthetic_flac()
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

    def claim(self, audio="v1", **caps):
        data = {} if not audio else dict(audio=audio)
        data.update(caps)
        self.offer = self.lib.worker("/agent/claim", self.auth, json.dumps(data))
        self.request = {k: self.offer[k] for k in ("job", "lease")}
        return self.offer

    def route_http(self, settings=None, audio_reply=None, settings_status=200):
        audio_reply = audio_reply or self.reply
        current = {"path": ""}
        def request(method, path, **kwargs):
            current["path"] = path
        def respond():
            if current["path"].startswith("/music/settings"):
                if isinstance(settings, bytes):
                    body = settings
                elif settings is None:
                    body = json.dumps({"audioQualityOptions": {"netease": []}}).encode()
                else:
                    body = json.dumps(settings).encode()
                reply = Reply(body, settings_status)
                reply.headers.replace_header("Content-Type", "application/json")
                return reply
            return audio_reply
        self.local.return_value.request.side_effect = request
        self.local.return_value.getresponse.side_effect = respond
        return current

    def settings(self, values, warning=None):
        payload = {"audioQualityOptions": {"netease": [{"value": value} for value in values]}}
        if warning is not None:
            payload["audioQualityWarnings"] = {"netease": warning}
        return payload

    def set_duration(self, seconds):
        self.track = dict(self.track, duration=seconds)
        self.lib.remember_tracks([self.track])

    def job(self):
        with self.lib.connect() as c:
            return dict(c.execute("SELECT * FROM jobs").fetchone())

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

    def mark_mirror(self):
        with self.lib.connect() as c:
            c.execute("INSERT INTO playlist_auto_jobs(job) SELECT id FROM jobs")
            c.execute("INSERT INTO playlist_mirror_jobs(job) SELECT id FROM jobs")

    def test_mirror_rejects_an_ungranted_frame_before_sending_any_audio(self):
        self.mark_mirror()
        high = bytes.fromhex("ff fb e4 00") + bytes(956)  # 320 kbps / 48 kHz
        for pos, chunked in ((1, False), (499, True)):
            with self.subTest(pos=pos):
                payload = TAG + FRAME * pos + high + FRAME * (499 - pos)
                self.route_http(self.settings(["standard", "high"]), Reply(payload, chunked=chunked))
                self.permissions(dl=128000)
                self.claim(formats=["mp3"], max_bytes=audio.LIMIT)
                code, _, body = self.send()
                self.assertEqual(409, code)
                self.assertEqual("quality_rights", json.loads(b"".join(body))["code"])
                self.assertEqual("", self.job()["actual_quality"])
                self.expire()

    def test_mirror_accepts_permitted_frames_after_a_large_id3_and_checks_duration(self):
        self.mark_mirror()
        higher = bytes.fromhex("ff fb b4 00") + bytes(572)  # 192 kbps / 48 kHz
        payload = synthetic_cover_tag(4 << 20) + FRAME * 250 + higher * 250 + b"TAG" + bytes(125)
        route = self.route_http(self.settings(["standard", "higher"]), Reply(payload, chunked=True))
        self.claim(formats=["mp3"], max_bytes=audio.LIMIT)
        code, _, body = self.send()
        self.assertEqual(200, code)
        self.assertEqual(payload + hashlib.sha256(payload).digest(), b"".join(body))
        self.assertEqual(["higher"], parse_qs(urlsplit(route["path"]).query)["quality"])
        self.assertEqual("standard", self.job()["actual_quality"])
        for invalid in (FILE[:-1], TAG + FRAME * 100, TAG + FRAME * 2 + b"x" + FRAME * 498):
            self.assertEqual(("", "quality_format"), music_quality.mirror_quality(invalid, 12, ("standard",)))

    def test_mirror_rechecks_the_bound_and_account_while_buffering(self):
        self.mark_mirror()
        payload = synthetic_cover_tag(1 << 20) + FRAME * 500
        self.route_http(self.settings(["standard"]), Reply(payload, chunked=True))
        self.claim(formats=["mp3"], max_bytes=(1 << 20) + len(FRAME) * 500)
        self.denied(413)
        self.expire()
        self.permissions()
        self.lib.personal.follow_epoch = "b" * 32
        reply = Reply(payload)
        read = reply.read

        def rollback_after_block(size):
            block = read(size)
            if reply.tell() >= 1 << 20:
                self.trial_then_rollback()
            return block

        self.route_http(self.settings(["standard"]), reply)
        self.claim(formats=["mp3"], max_bytes=audio.LIMIT)
        with patch.object(reply, "read", side_effect=rollback_after_block):
            self.denied(409)
        self.assertEqual("", self.job()["actual_quality"])

    def test_legacy_large_cover_peek_is_bounded_without_changing_stream_delivery(self):
        tag = synthetic_cover_tag(600 << 10)
        payload = tag + FRAME * 500
        self.assertGreater(music_quality.prefix_size(tag[:10]), len(tag))
        self.assertEqual(0, music_quality.prefix_size(b"ID3\x03\0\0\x7f\x7f\x7f\x7f"))
        self.local.return_value.getresponse.return_value = Reply(payload)
        self.claim()
        code, _, body = self.send()
        self.assertEqual(200, code)
        self.assertEqual(payload + hashlib.sha256(payload).digest(), b"".join(body))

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

    def test_quality_capability_declares_account_and_receiver_limits(self):
        self.route_http(self.settings(["standard", "higher", "high", "lossless"]))
        # Existing receiver declares only the v1 MP3 delivery contract.
        self.claim()
        caps = self.lib.qualities()
        self.assertTrue(caps["manual"])
        self.assertEqual("account", caps["scope"])
        by = {option["value"]: option for option in caps["options"]}
        self.assertEqual(["auto", "standard", "higher", "high"],
                         [option["value"] for option in caps["options"]])
        self.assertNotIn("lossless", by)
        self.assertNotIn("lossless", json.dumps(caps))
        self.assertTrue(by["auto"]["available"])
        for value in ("standard", "higher", "high"):
            self.assertTrue(by[value]["available"])
            self.assertEqual("", by[value]["reason"])
        self.assertEqual(["mp3"], caps["receiver"]["formats"])
        with self.assertRaises(audio.Problem) as bad:
            self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "lossless"})
        self.assertEqual((409, "quality_lossless_disabled"),
                         (bad.exception.status, bad.exception.code))
        with self.assertRaises(audio.Problem) as invalid:
            self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "8k"})
        self.assertEqual((400, "quality_invalid"), (invalid.exception.status, invalid.exception.code))
        with self.lib.connect() as c:
            other = dict(self.track, source="qq")
            c.execute("UPDATE tracks SET item=? WHERE id=?",
                      (json.dumps(other, ensure_ascii=False), self.track["key"]))
        with self.assertRaises(audio.Problem) as foreign:
            self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "high"})
        self.assertEqual((409, "quality_unavailable"),
                         (foreign.exception.status, foreign.exception.code))

    def test_receiver_max_bytes_bounds_quality_options_and_queue(self):
        self.route_http(self.settings(["standard", "higher", "high", "lossless"]))
        self.claim(formats=["mp3", "flac"], max_bytes=1_100_000)
        caps = self.lib.qualities()
        by = {option["value"]: option for option in caps["options"]}
        self.assertNotIn("lossless", by)
        self.assertTrue(by["high"]["available"])
        self.assertEqual(1, by["high"]["maxDuration"])
        with self.assertRaises(audio.Problem) as limited:
            self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "high"})
        self.assertEqual((409, "quality_limit"),
                         (limited.exception.status, limited.exception.code))

    def test_capability_never_echoes_upstream_free_text(self):
        self.route_http(self.settings(["standard", "high"],
                                     warning="https://private.invalid/?token=secret-value"))
        caps = self.lib.qualities()
        raw = json.dumps(caps, ensure_ascii=False)
        self.assertNotIn("private.invalid", raw)
        self.assertNotIn("secret-value", raw)
        self.assertNotIn("token", raw)
        self.assertNotIn("lossless", raw)
        self.assertEqual("上游音质探测返回了限制提示，已按可验证档位处理",
                         caps["account"]["warning"])
        self.assertTrue(caps["manual"])

    def test_receiver_maps_gateway_quality_failure_code(self):
        self.route_http(self.settings(["standard", "higher", "high"]))
        with self.lib.connect() as c:
            c.execute("DELETE FROM jobs")
        self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "high"})
        claim = self.claim()
        req = receiver._account_request(claim, self.token)
        failure = HTTPError(receiver.EDGE + "audio", 409, "", {},
                            io.BytesIO(b'{"code":"quality_preview"}'))
        with patch.object(receiver.client, "open", side_effect=failure):
            self.assertEqual(("quality_preview", 0), receiver.receive(self.track, self.home, delivery=req))
        self.assertTrue(self.lib.worker("/agent/finish", self.auth, json.dumps(
            dict(job=claim["job"], lease=claim["lease"], detail="quality_preview", bytes=0)))["ok"])
        self.assertEqual("quality_preview", self.job()["detail"])

    def test_old_upstream_without_capability_offers_only_safe_auto(self):
        self.route_http(b"{}", settings_status=200)
        caps = self.lib.qualities()
        self.assertFalse(caps["manual"])
        by = {option["value"]: option for option in caps["options"]}
        self.assertNotIn("lossless", by)
        self.assertTrue(by["auto"]["available"])
        for value in ("standard", "higher", "high"):
            self.assertFalse(by[value]["available"])
            self.assertEqual("upstream_unavailable", by[value]["reason"])
        with self.assertRaises(audio.Problem) as unavailable:
            self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "high"})
        self.assertEqual((409, "quality_unsupported"),
                         (unavailable.exception.status, unavailable.exception.code))
        # Explicit and legacy auto queues remain on the old safe standard/high path.
        with self.lib.connect() as c:
            c.execute("DELETE FROM jobs")
        self.assertEqual(1, self.lib.control({"op": "queue", "keys": [self.track["key"]]})["count"])
        self.assertEqual("auto", self.job()["quality"])
        self.assertEqual(0, self.lib.control({"op": "queue", "keys": [self.track["key"]],
                                              "quality": "auto"})["count"])
        self.assertEqual("auto", self.job()["quality"])

    def test_capability_per_song_checks_rights_preview_and_source(self):
        self.route_http(self.settings(["standard", "higher", "high"]))
        self.permissions()
        caps = self.lib.qualities({"keys": [self.track["key"]]})
        self.assertEqual("tracks", caps["scope"])
        by = {option["value"]: option for option in caps["options"]}
        self.assertNotIn("lossless", by)
        for value in ("standard", "higher", "high"):
            self.assertTrue(by[value]["available"], value)
        self.permissions(pl=128000, dl=128000)
        caps = self.lib.qualities({"keys": [self.track["key"]]})
        by = {option["value"]: option for option in caps["options"]}
        self.assertTrue(by["standard"]["available"])
        self.assertFalse(by["higher"]["available"])
        self.assertEqual("track_rights", by["high"]["reason"])
        self.permissions(freeTrialInfo={"start": 0})
        caps = self.lib.qualities({"keys": [self.track["key"]]})
        by = {option["value"]: option for option in caps["options"]}
        self.assertFalse(by["high"]["available"])
        self.assertEqual("track_preview", by["high"]["reason"])
        self.assertIn("试听", by["high"]["reasonText"])
        with self.lib.connect() as c:
            c.execute("UPDATE tracks SET item=? WHERE id=?",
                      (json.dumps(dict(self.track, source="qq"), ensure_ascii=False), self.track["key"]))
        caps = self.lib.qualities({"keys": [self.track["key"]]})
        by = {option["value"]: option for option in caps["options"]}
        self.assertFalse(by["high"]["available"])
        self.assertEqual("track_unavailable", by["high"]["reason"])

    def test_manual_choice_reports_downgrade_and_preserves_retry_selection(self):
        self.route_http(self.settings(["standard", "higher", "high"]))
        with self.lib.connect() as c:
            c.execute("DELETE FROM jobs")
        self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "high"})
        self.assertEqual("high", self.job()["quality"])
        claim = self.claim()
        self.assertEqual("high", claim["quality"])
        self.permissions()
        code, _, stream = self.send()
        self.assertEqual(200, code)
        body = b"".join(stream)
        self.assertEqual(FILE, body[:-32])
        job = self.job()
        self.assertEqual(("high", "standard"), (job["quality"], job["actual_quality"]))
        path = urlsplit(self.local.return_value.request.call_args.args[1])
        self.assertEqual(["/music/download"], [path.path])
        self.assertEqual(["high"], parse_qs(path.query)["quality"])
        receipt = dict(job=self.request["job"], lease=self.request["lease"],
                       detail="saved", bytes=len(FILE))
        self.assertTrue(self.lib.worker("/agent/finish", self.auth, json.dumps(receipt))["ok"])
        row = self.lib.status({"group": "done"})["items"][0]
        self.assertEqual(("high", "standard"), (row["quality"], row["actualQuality"]))
        self.assertIn("已降档", row["qualityNote"])
        self.assertIn("标准音质 128k", row["qualityNote"])

        # A failed manual task keeps its selected tier when retried without an override.
        with self.lib.connect() as c:
            c.execute("DELETE FROM jobs")
        self.permissions()
        self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "high"})
        claim = self.claim()
        self.permissions(dl=128000)
        code, _, stream = self.send()
        self.assertEqual(409, code)
        denied = json.loads(b"".join(stream))
        self.assertEqual("quality_rights", denied["code"])
        self.assertTrue(self.lib.worker("/agent/finish", self.auth, json.dumps(
            dict(job=claim["job"], lease=claim["lease"], detail="quality_rights", bytes=0)))["ok"])
        failed = self.job()
        self.assertEqual(("failed", "high", "quality_rights"),
                         (failed["state"], failed["quality"], failed["detail"]))
        self.assertEqual(1, self.lib.control({"op": "retry", "keys": [self.track["key"]]})["count"])
        retried = self.job()
        self.assertEqual(("waiting", "high", ""),
                         (retried["state"], retried["quality"], retried["detail"]))

    def test_manual_choice_rejects_preview_rights_and_resource_limit(self):
        self.route_http(self.settings(["standard", "higher", "high"]))
        with self.lib.connect() as c:
            c.execute("DELETE FROM jobs")
        # Account settings are candidates only: the selected song is checked before queuing.
        self.permissions(pl=320000, dl=128000)
        with self.assertRaises(audio.Problem) as queue_rights:
            self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "high"})
        self.assertEqual((409, "quality_rights"),
                         (queue_rights.exception.status, queue_rights.exception.code))
        self.assertFalse(self.job_exists())
        self.permissions(freeTrialInfo={"start": 0})
        with self.assertRaises(audio.Problem) as queue_preview:
            self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "high"})
        self.assertEqual((409, "quality_preview"),
                         (queue_preview.exception.status, queue_preview.exception.code))
        self.assertFalse(self.job_exists())
        self.permissions(fee=1)
        with self.assertRaises(audio.Problem) as queue_paid:
            self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "high"})
        self.assertEqual((409, "quality_paid"),
                         (queue_paid.exception.status, queue_paid.exception.code))
        self.assertFalse(self.job_exists())

        # Delivery rechecks per-song rights even if rights change after queuing.
        self.permissions()
        self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "high"})
        claim = self.claim()
        self.permissions(dl=128000)
        code, _, stream = self.send()
        self.assertEqual(409, code)
        self.assertEqual("quality_rights", json.loads(b"".join(stream))["code"])
        self.lib.worker("/agent/finish", self.auth, json.dumps(
            dict(job=claim["job"], lease=claim["lease"], detail="quality_rights", bytes=0)))

        # 400 seconds exceeds the bounded high-tier work limit even though rights exist.
        self.permissions()
        self.set_duration(400)
        with self.lib.connect() as c:
            c.execute("DELETE FROM jobs")
        with self.assertRaises(audio.Problem) as limit:
            self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "high"})
        self.assertEqual((409, "quality_limit"), (limit.exception.status, limit.exception.code))
        self.assertFalse(self.job_exists())
        # Standard is still available for the same long track under the existing safe ceiling.
        self.assertEqual(1, self.lib.control({"op": "queue", "keys": [self.track["key"]],
                                              "quality": "standard"})["count"])
        self.assertEqual("standard", self.job()["quality"])

    def test_lossless_is_disabled_and_truncated_flac_is_rejected(self):
        self.route_http(self.settings(["standard", "higher", "high", "lossless"]))
        claim = self.claim(formats=["mp3", "flac"], max_bytes=audio.LIMIT)
        req = receiver._account_request(claim, self.token)
        caps = self.lib.qualities()
        by = {option["value"]: option for option in caps["options"]}
        self.assertTrue(caps["perSong"])
        self.assertEqual(["mp3"], caps["receiver"]["formats"])
        self.assertNotIn("lossless", by)
        self.assertNotIn("lossless", json.dumps(caps))
        with self.lib.connect() as c:
            c.execute("DELETE FROM jobs")
        with self.assertRaises(audio.Problem) as disabled:
            self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "lossless"})
        self.assertEqual((409, "quality_lossless_disabled"),
                         (disabled.exception.status, disabled.exception.code))
        self.assertFalse(self.job_exists())

        # Even a checksum-complete FLAC sample with a truncated tail cannot be saved by the MP3-only receiver.
        raw = FLAC[:-1]
        payload = Reply(raw + hashlib.sha256(raw).digest(), chunked=True)
        payload.headers.replace_header("Content-Type", receiver.ACCOUNT_MIME)
        with patch.object(receiver.client, "open", return_value=payload):
            self.assertEqual(("invalid", 0), receiver.receive(self.track, self.home, delivery=req))
        self.assertEqual([], list(self.home.glob("*.flac")))

    def test_mp3_actual_tier_requires_valid_frames(self):
        self.assertEqual("high", music_quality.inspect_audio(TAG + FRAME320 * 4)["quality"])
        self.assertEqual("standard", music_quality.inspect_audio(FILE)["quality"])
        two = FRAME320 * 2
        self.assertEqual("high", music_quality.inspect_audio(two)["quality"])
        self.assertIsNone(music_quality.inspect_audio(two[:-1]))
        self.assertIsNone(music_quality.inspect_audio(FRAME320 + FRAME320[:4]))
        self.assertIsNone(music_quality.inspect_audio(FRAME))
        self.assertIsNone(music_quality.inspect_audio(TAG + FRAME320 + b"x" * 2000))
        flac = music_quality.inspect_audio(FLAC)
        self.assertEqual(("flac", ""), (flac["format"], flac["quality"]))
        self.assertIn("已降档", music_quality.note_for("high", "standard"))
        self.assertIn("已升档", music_quality.note_for("standard", "high"))
        self.assertNotIn("已降档", music_quality.note_for("standard", "high"))

    def test_manual_high_reports_actual_high_from_valid_320k_frames(self):
        self.route_http(self.settings(["standard", "higher", "high"]),
                        audio_reply=Reply(FILE320))
        with self.lib.connect() as c:
            c.execute("DELETE FROM jobs")
        self.permissions()
        self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "high"})
        self.permissions()
        claim = self.claim()
        code, _, stream = self.send()
        self.assertEqual(200, code)
        body = b"".join(stream)
        self.assertEqual(FILE320, body[:-32])
        self.assertEqual(("high", "high"),
                         (self.job()["quality"], self.job()["actual_quality"]))
        self.assertTrue(self.lib.worker("/agent/finish", self.auth, json.dumps(
            dict(job=claim["job"], lease=claim["lease"], detail="saved",
                 bytes=len(FILE320))))["ok"])
        row = self.lib.status({"group": "done"})["items"][0]
        self.assertEqual(("high", "high"), (row["quality"], row["actualQuality"]))
        self.assertNotIn("已降档", row["qualityNote"])

    def test_manual_standard_actual_high_is_reported_as_upgrade(self):
        self.route_http(self.settings(["standard", "higher", "high"]),
                        audio_reply=Reply(FILE320))
        with self.lib.connect() as c:
            c.execute("DELETE FROM jobs")
        self.permissions()
        self.lib.control({"op": "queue", "keys": [self.track["key"]], "quality": "standard"})
        self.permissions()
        claim = self.claim()
        code, _, stream = self.send()
        self.assertEqual(200, code)
        body = b"".join(stream)
        self.assertEqual(FILE320, body[:-32])
        self.assertEqual(("standard", "high"),
                         (self.job()["quality"], self.job()["actual_quality"]))
        self.assertTrue(self.lib.worker("/agent/finish", self.auth, json.dumps(
            dict(job=claim["job"], lease=claim["lease"], detail="saved",
                 bytes=len(FILE320))))["ok"])
        row = self.lib.status({"group": "done"})["items"][0]
        self.assertEqual(("standard", "high"), (row["quality"], row["actualQuality"]))
        self.assertIn("已升档", row["qualityNote"])
        self.assertNotIn("已降档", row["qualityNote"])

    def test_runtime_dockerignore_includes_music_quality(self):
        lines = Path(__file__).with_name(".dockerignore").read_text(encoding="utf8").splitlines()
        self.assertIn("!music_quality.py", lines)

    def job_exists(self):
        with self.lib.connect() as c:
            return bool(c.execute("SELECT 1 FROM jobs").fetchone())
