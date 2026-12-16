"""Verify the shared signed account → playlist → receiver lifecycle with synthetic tracks."""
import json
import os
import unittest
from unittest.mock import Mock, patch

import test_gateway
from test_playlist_follow import card, song


class SignedMusicFlow(unittest.TestCase):
    """Keep the production account fence, follow engine and SQLite queue together."""

    def setUp(self):
        self.phone = test_gateway.ServerTest()
        self.phone.setUp()
        self.addCleanup(self.phone.doCleanups)
        self.phone.activate()
        self.library = self.phone.app.db
        self.songs = [song(101), song(102)]
        self.key = card()["key"]
        self.platform = ""
        self.enterContext(patch.dict(os.environ, {"LITZ_NETEASE_ADMIN_FILE": "mock-only"}))
        self.enterContext(patch("netease_session.credentials", return_value={"username": "example", "password": "fixture"}))
        upstream = self.enterContext(patch("netease_session.MusicBackend")).return_value
        upstream.read.side_effect = lambda: self.platform
        upstream.write.side_effect = lambda value: setattr(self, "platform", value)
        self.library.engine.start = Mock()
        self.library.engine.query = Mock(side_effect=self.catalog)
        self.account("bind", "alice")
        pair = self.post("/links/pair", kind="nas", name="test receiver")
        enrollment = self.library.worker("/agent/join", "", json.dumps({"kind": "nas", "code": pair["code"]}))
        self.receiver = "Bearer " + enrollment["token"]

    def catalog(self, path, params):
        if path == "user_playlists":
            return [] if self.platform.endswith("rejected") else [card(count=len(self.songs))]
        self.assertEqual(("playlist", "27"), (path, params["id"]))
        return self.songs[:]

    def post(self, path, expected=200, **params):
        status, raw = self.phone.api(path, params)
        self.assertEqual(expected, status, path)
        self.assertNotIn(b"MUSIC_U", raw)
        return json.loads(raw)

    def account(self, op, label=None, expected=200):
        proof = self.post("/music/netease", op="status")
        args = dict(op=op, ticket=proof["ticket"], stamp=proof["stamp"], confirm=True)
        if label:
            args["cookie"] = "MUSIC_U=fixture-" + label
        return self.post("/music/netease", expected, **args)

    def follow(self, op="state", **params):
        if op != "state" and "revision" not in params:
            params["revision"] = self.follow()["revision"]
        return self.post("/music/follow", op=op, key=self.key, **params)

    def jobs(self):
        with self.library.connect() as db:
            return dict(db.execute("SELECT track,state FROM jobs"))

    def test_opt_in_then_new_song_only_and_one_idempotent_receipt(self):
        self.assertEqual(2, self.follow("start")["baseline"])
        self.assertEqual({}, self.jobs())
        self.songs.insert(0, song(103))
        self.assertEqual(1, self.follow("check")["added"])
        self.songs.reverse()
        self.assertEqual(0, self.follow("check")["added"])
        claim = self.library.worker("/agent/claim", self.receiver, b"{}")
        self.assertEqual(song(103)["key"], claim["track"]["key"])
        self.assertNotIn("MUSIC_U", json.dumps(claim))
        receipt = json.dumps(dict(job=claim["job"], lease=claim["lease"], detail="saved", bytes=2048))
        self.assertTrue(self.library.worker("/agent/finish", self.receiver, receipt)["ok"])
        self.assertTrue(self.library.worker("/agent/finish", self.receiver, receipt)["repeated"])
        self.account("unbind")
        self.assertEqual({song(103)["key"]: "done"}, self.jobs())
        self.assertEqual("authorize", self.follow()["state"])

    def test_rejected_replacement_preserves_follow_and_success_drops_only_automatic_waiters(self):
        self.follow("start")
        self.post("/music/search", kind="account_playlists", source="netease", op="lists")
        self.post("/music/search", kind="account_playlists", source="netease", op="open", key=self.key)
        self.post("/music/control", op="queue", keys=[song(101)["key"]])
        self.songs.append(song(103))
        self.follow("check")
        self.assertEqual(2, len(self.jobs()))
        old = self.follow()["revision"]
        self.account("bind", "rejected", 422)
        self.assertEqual("active", self.follow()["state"])
        self.assertEqual(2, len(self.jobs()))
        self.follow("check", revision=old, expected=409)
        self.account("bind", "bob")
        self.assertEqual("off", self.follow()["state"])
        self.assertEqual({song(101)["key"]: "waiting"}, self.jobs())
        self.assertEqual(3, self.follow("start")["baseline"])
        self.assertEqual(0, self.follow("check")["added"])
        self.assertEqual(1, len(self.jobs()))

    def test_receiver_retry_never_inherits_a_replacement_account(self):
        self.enterContext(patch.dict(os.environ, {"LITZ_NAS_ACCOUNT_AUDIO": "1"}))
        self.follow("start")
        self.songs.append(song(404))
        self.assertEqual(1, self.follow("check")["added"])
        claim = self.library.worker("/agent/claim", self.receiver, b'{"audio":"v1"}')
        self.assertEqual("v1", claim["audio"])
        self.assertNotIn("scope", claim)
        self.assertNotIn("fixture-alice", json.dumps(claim))
        failed = dict(job=claim["job"], lease=claim["lease"], detail="unavailable", bytes=0)
        self.assertTrue(self.library.worker("/agent/finish", self.receiver, json.dumps(failed))["ok"])
        self.post("/music/control", op="retry", keys=[song(404)["key"]])
        self.account("bind", "bob")
        retried = self.library.worker("/agent/claim", self.receiver, b'{"audio":"v1"}')
        self.assertEqual("unavailable", retried["audio"])
        self.assertEqual(claim["job"], retried["job"])
        self.assertNotEqual(claim["lease"], retried["lease"])
        self.assertNotIn("fixture-bob", json.dumps(retried))
