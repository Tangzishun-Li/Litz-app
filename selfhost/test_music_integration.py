"""Verify the shared signed account → playlist → receiver lifecycle with synthetic tracks."""
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

import test_gateway
from fnos import inventory, receiver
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

    def _worker(self, op, **fields):
        return self.library.worker("/agent/" + op, self.receiver, json.dumps(fields))

    def _scan(self, folder):
        if not self.follow()["catalog"]["capable"]:
            self._worker("claim", catalog=True)
        self.assertEqual("pending", self.follow("scan")["catalog"]["state"])
        claim = self._worker("claim", catalog=True)
        self.assertIn("scan", claim)

        def submit(op, body, token):
            self.assertLessEqual(len(json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode()), 4096)
            self.assertNotIn(str(folder), json.dumps(body))
            return self._worker(op, **body)

        self.assertIsNotNone(inventory.publish(claim, "synthetic", submit, [folder]))

    def test_repair_uses_disk_not_watermark_job_or_receipt_and_roundtrips_files(self):
        # One old file. One missing baseline song. One failure. One previously
        # completed but deleted file. One still waiting. Reorder on the provider.
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        first = folder / ("Trio - Local title [" + self.songs[0]["key"][:12] + "].mp3")
        first.write_bytes(b"ID3" + bytes(2050))
        self.follow("start")
        self.assertEqual(0, self.follow("check")["added"])
        self.songs.extend([song(103), song(104), song(105)])
        self.assertEqual(3, self.follow("check")["added"])
        for reason in ("storage", "saved"):
            claim = self._worker("claim", catalog=True)
            self._worker("finish", job=claim["job"], lease=claim["lease"], detail=reason,
                         bytes=0 if reason == "storage" else 2048)
        with self.library.connect() as c:
            c.execute("UPDATE jobs SET changed=changed-60 WHERE state='done'")
        self.songs.reverse()
        self._scan(folder)
        info = self.follow("inspect")
        audit = info["audit"]
        self.assertEqual([5, 1, 1, 1, 1, 1], [audit[k] for k in
                         ("total", "found", "missing", "failed", "removed", "queued")])
        self.assertEqual(3, len(self.jobs()))
        self.assertTrue(audit["proof"])
        repaired = self.follow("repair", proof=audit["proof"])
        self.assertEqual((3, 4), (repaired["added"], repaired["audit"]["queued"]))
        self.follow("repair", proof=audit["proof"], revision=info["revision"], expected=409)
        self.assertNotIn(song(101)["key"], self.jobs())
        with patch.object(receiver.client, "open") as remote:
            for _ in range(4):
                claim = self._worker("claim", catalog=True)
                # No network or music. Only a synthetic container header and zeros.
                response = io.BytesIO(b"ID3" + bytes(2048))
                response.headers = {}
                remote.return_value = response
                reason, size = receiver.receive(claim["track"], library=folder)
                self.assertEqual("saved", reason)
                self._worker("finish", job=claim["job"], lease=claim["lease"], detail=reason, bytes=size)
            self.assertEqual(4, remote.call_count)
        self.assertEqual(4, self.follow("inspect")["audit"]["verify"])
        self._scan(folder)
        self.assertEqual(5, self.follow("inspect")["audit"]["found"])
        self.assertEqual(0, self.follow("check")["added"])
        self.assertEqual(5, len(list(folder.iterdir())))
        self.assertEqual(b"ID3" + bytes(2050), first.read_bytes())

    def test_backup_needs_complete_current_inventory_and_exact_confirmation(self):
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.assertFalse(self.follow("inspect")["audit"]["proof"])
        (folder / "empty.mp3").touch()
        self._scan(folder)
        self.assertFalse(self.follow("inspect")["audit"]["proof"])
        (folder / "empty.mp3").unlink()
        self._scan(folder)
        info = self.follow("inspect")
        args = dict(proof=info["audit"]["proof"], revision=info["revision"])
        self.songs.append(song(103))
        self.follow("repair", expected=409, **args)
        self.assertEqual("off", self.follow()["state"])
        self.songs.pop()
        self._scan(folder)
        self.follow("repair", expected=409, **args)
        new = self.follow("inspect")
        self.account("bind", "bob")
        self.follow("repair", expected=409, proof=new["audit"]["proof"], revision=new["revision"])
        self.assertEqual({}, self.jobs())

    def test_backup_can_start_on_empty_nas_and_continue_without_requeuing_cancelled_jobs(self):
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self._scan(folder)
        info = self.follow("inspect")
        self.assertEqual("off", info["state"])
        with patch("playlist_follow.QUEUE_LIMIT", 1):
            batch = self.follow("repair", proof=info["audit"]["proof"])
            self.assertEqual(("active", 1, 1), (batch["state"], batch["added"], batch["pending"]))
            self.assertEqual(1, batch["audit"]["deferred"])
            self.assertEqual(0, self.follow("check")["added"])
            cancelled = next(iter(self.jobs()))
            self.post("/music/control", op="cancel", keys=[cancelled])
            self.follow("pause")
            self.follow("check", expected=409)
            self.follow("resume")
            self.assertEqual(1, self.follow("check")["added"])
            self.assertNotIn(cancelled, self.jobs())
        self.account("unbind")
        self.assertEqual({}, self.jobs())

    def test_ambiguous_or_disallowed_items_are_never_automatically_retried(self):
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.follow("start")
        self.songs.extend([song(103), song(104)])
        self.follow("check")
        for reason in ("quality_rights", "storage"):
            claim = self._worker("claim", catalog=True)
            self._worker("finish", job=claim["job"], lease=claim["lease"], detail=reason, bytes=0)
        with self.library.connect() as db:
            db.execute("UPDATE jobs SET quality='high' WHERE detail='storage'")
        self._scan(folder)
        with self.library.connect() as db:
            db.executemany("INSERT INTO nas_songs VALUES((SELECT active FROM nas_progress),?,?,?,?,?,?)",
                           [(i, "Blue 101", "Trio", "Signal", "flac", 8192) for i in range(2)])
        result = self.follow("inspect")
        self.assertEqual((3, 1), (result["audit"]["manual"], result["audit"]["missing"]))
        self.assertEqual(1, self.follow("repair", proof=result["audit"]["proof"])["added"])
        self.assertNotIn(song(101)["key"], self.jobs())
        self.assertEqual(["failed", "failed", "waiting"], sorted(self.jobs().values()))
