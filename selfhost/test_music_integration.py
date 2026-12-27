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
from music_shelf import Problem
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

    def _scope(self):
        return self.post("/music/search", kind="account_playlists", source="netease", op="lists")["scope"]

    def _inspect_items(self):
        self.assertTrue(self.follow()["selective"])
        return self.follow("inspect", selective=True, scope=self._scope())

    def _selected(self, info, keys, expected=200, **changes):
        args = dict(scope=self._scope(), revision=info["revision"], keys=keys, proof=info["audit"]["proof"])
        args.update(changes)
        return self.follow("repair_selected", expected=expected, **args)

    def test_selection_is_a_separate_one_time_repair_not_a_subscription(self):
        self.songs.append(self.songs[0])
        first, second = [row["key"] for row in self.songs[:2]]
        preview = self._inspect_items()["audit"]
        self.assertEqual("", preview["proof"])
        self.assertEqual([(first, "verify", "scan_required"), (second, "verify", "scan_required")],
                         [(row["key"], row["reason"], row["detail"]) for row in preview["items"]])
        self._scan(Path(self.enterContext(tempfile.TemporaryDirectory())))
        legacy = self.follow("inspect")["audit"]
        self.assertNotIn("items", legacy)
        info = self._inspect_items()
        self.assertEqual(2, info["audit"]["missing"])
        self.assertNotEqual(legacy["proof"], info["audit"]["proof"])
        self.follow("repair", proof=info["audit"]["proof"], expected=409)
        self._selected(info, [first], 409, proof=legacy["proof"])
        self.assertEqual({}, self.jobs())
        self.assertEqual("off", self.follow()["state"])
        self.songs.reverse()
        result = self._selected(info, [second])
        self.assertEqual(("off", 1), (result["state"], result["added"]))
        self.assertEqual({second: "waiting"}, self.jobs())
        self.assertEqual({first: ("missing", ""), second: ("queued", "waiting")},
                         {i["key"]: (i["reason"], i["detail"]) for i in result["audit"]["items"]})
        self._selected(info, [second], 409)
        self.post("/music/control", op="cancel", keys=[second])
        self._selected(info, [second], 409)  # cancellation must not resurrect old consent
        self.assertEqual({}, self.jobs())
        self.assertEqual("off", self.follow()["state"])

    def test_selection_validates_every_key_and_rolls_back_the_entire_batch(self):
        self.songs = [song(i) for i in range(1, 102)]
        keys = [s["key"] for s in self.songs]
        self._scan(Path(self.enterContext(tempfile.TemporaryDirectory())))
        info = self._inspect_items()
        for invalid in (None, keys[0], [], keys, [keys[0], keys[0]], [None], [5], ["A" * 24], ["../file"]):
            self._selected(info, invalid, 400)
        self._selected(info, [keys[0]], 400, quality="high")
        self._selected(info, [keys[0], song(999)["key"]], 409)
        self._selected(info, [keys[0]], 409, scope="0" * 32)
        with patch("playlist_follow.QUEUE_LIMIT", 1):
            failure = self._selected(info, keys[:2], 409)
            self.assertEqual("queue_full", failure["code"])
        self.assertEqual({}, self.jobs())
        self.assertEqual(100, self._selected(info, keys[:100])["added"])
        latest = self._inspect_items()
        self._selected(latest, [keys[0], keys[-1]], 409)
        self.assertEqual({key: "waiting" for key in keys[:100]}, self.jobs())
        self.account("unbind")
        self.assertEqual({}, self.jobs())

    def test_selection_revalidates_account_scan_song_and_queue_before_committing(self):
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self._scan(folder)
        info = self._inspect_items()
        key = self.songs[0]["key"]
        self.post("/music/control", op="pause")
        self.assertFalse(self._inspect_items()["audit"]["proof"])
        self._selected(info, [key], 409)
        self.post("/music/control", op="resume")
        self.songs[0]["name"] = "Different recording"
        self._selected(info, [key], 409)
        self.songs[0] = song(101)
        self._scan(folder)
        self._selected(info, [key], 409)
        info = self._inspect_items()
        scope = self._scope()
        self.library.engine.query.side_effect = [[card(count=2)], self.songs[:1]]
        failed = self.follow("repair_selected", scope=scope, revision=info["revision"],
                             keys=[key], proof=info["audit"]["proof"])
        self.assertEqual(("incomplete", 0), (failed["issue"], failed["added"]))
        self.assertNotIn("audit", failed)
        self.library.engine.query.side_effect = self.catalog
        self.account("bind", "bob")
        self._selected(info, [key], 409)
        self.follow("inspect", selective=True, scope=scope, expected=409)
        self.assertEqual({}, self.jobs())

    def test_failed_jobs_and_unselected_new_songs_keep_their_separate_rules(self):
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self._scan(folder)
        self.follow("start")
        first, second = [row["key"] for row in self.songs]
        self._selected(self._inspect_items(), [first, second])
        for why in ("quality_rights", "storage"):
            task = self._worker("claim", catalog=True)
            receipt = dict(job=task["job"], lease=task["lease"], detail=why, bytes=0)
            self._worker("finish", **receipt)
        self.songs.extend([song(103), song(104)])
        info = self._inspect_items()
        rows = {i["key"]: i for i in info["audit"]["items"]}
        self.assertEqual(("manual", "quality_rights"), (rows[first]["reason"], rows[first]["detail"]))
        self.assertEqual(("failed", "storage"), (rows[second]["reason"], rows[second]["detail"]))
        self._selected(info, [first, second], 409)
        third, fourth = [s["key"] for s in self.songs[-2:]]
        result = self._selected(info, [third, second])
        self.assertEqual(("active", 2), (result["state"], result["added"]))
        self.assertEqual({first: "failed", second: "waiting", third: "waiting"}, self.jobs())
        with self.assertRaises(Problem) as stale:
            self._worker("finish", **receipt)
        self.assertEqual(409, stale.exception.status)
        self.post("/music/control", op="cancel", keys=[third])
        self.assertEqual(1, self.follow("check")["added"])
        self.assertEqual({first: "failed", second: "waiting", fourth: "waiting"}, self.jobs())
        self.account("bind", "bob")
        other = self._inspect_items()["audit"]["items"][0]
        self.assertEqual(("manual", "account"), (other["reason"], other["detail"]))

    def test_selected_missing_receipt_target_requires_a_new_scan_and_fresh_lease(self):
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self._scan(folder)
        key = self.songs[0]["key"]
        self._selected(self._inspect_items(), [key])
        claim = self._worker("claim", catalog=True)
        self._worker("finish", job=claim["job"], lease=claim["lease"], detail="saved", bytes=2048)
        check = self._inspect_items()
        row = check["audit"]["items"][0]
        self.assertEqual(("verify", "written_after_scan"), (row["reason"], row["detail"]))
        self._selected(check, [key], 409)
        with self.library.connect() as db:
            db.execute("UPDATE jobs SET changed=changed-60 WHERE state='done'")
        self._scan(folder)
        self.songs[0]["name"] = "Corrected title"
        check = self._inspect_items()
        self.assertEqual("removed", check["audit"]["items"][0]["reason"])
        self._selected(check, [key])
        again = self._worker("claim", catalog=True)
        self.assertEqual(claim["job"], again["job"])
        self.assertNotEqual(claim["lease"], again["lease"])
        self.assertEqual("Corrected title", again["track"]["name"])

    def test_receiver_or_queue_changes_during_provider_read_invalidate_selection(self):
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self._scan(folder)
        info = self._inspect_items()
        scope = self._scope()
        body = dict(scope=scope, keys=[self.songs[0]["key"]], proof=info["audit"]["proof"],
                    revision=info["revision"])

        def during_read(path, params):
            if path == "playlist":
                self.post("/music/control", op="pause")
            return self.catalog(path, params)

        self.library.engine.query.side_effect = during_read
        self.assertEqual("follow_paused", self.follow("repair_selected", expected=409, **body)["code"])
        self.post("/music/control", op="resume")

        def unpair(path, params):
            if path == "playlist":
                with self.library.connect() as c:
                    receiver = c.execute("SELECT id FROM clients WHERE kind='nas'").fetchone()[0]
                self.library.manage("remove", {"id": receiver})
            return self.catalog(path, params)

        self.library.engine.query.side_effect = unpair
        self.assertEqual("follow_changed", self.follow("repair_selected", expected=409, **body)["code"])
        self.assertEqual({}, self.jobs())

    def test_selective_audit_is_private_bounded_and_never_queues_ambiguous_files(self):
        self.songs = [song(i) for i in range(1, 8)]
        keys = [s["key"] for s in self.songs]
        self._scan(Path(self.enterContext(tempfile.TemporaryDirectory())))
        with self.library.connect() as c:
            c.executemany("INSERT INTO nas_songs VALUES((SELECT active FROM nas_progress),?,?,?,?,?,?)",
                          [(i, f"Blue {n}", "Trio", album, "flac", 1024)
                           for i, (n, album) in enumerate([(1, "Signal"), (2, "Signal"), (2, "Signal"),
                                                            (3, ""), (4, "Signal"), (4, "Signal"),
                                                            (5, "Signal"), (6, "Signal")])])
            c.executemany("INSERT INTO nas_song_markers VALUES((SELECT active FROM nas_progress),?,?)",
                          [(4, keys[3][:12]), (5, keys[3][:12]), (6, keys[4][:12]), (7, "0" * 12)])
        info = self._inspect_items()
        items = info["audit"]["items"]
        self.assertEqual([("found", "tags"), ("manual", "ambiguous"), ("manual", "album_mismatch"),
                          ("manual", "ambiguous"), ("found", "marker"), ("manual", "ambiguous"),
                          ("missing", "")], [(r["reason"], r["detail"]) for r in items])
        for item in items:
            self.assertEqual({"key", "name", "artist", "reason", "detail"}, set(item))
        self._selected(info, [keys[1], keys[-1]], 409)
        self._selected(info, [keys[0], keys[-1]], 409)
        self.assertEqual({}, self.jobs())
        self.assertEqual(1, self._selected(info, [keys[-1]])["added"])

    def test_album_variants_do_not_trigger_selective_whole_or_deferred_repairs(self):
        self.songs = [song(i) for i in range(1, 7)]
        self.songs[1]["album"] = ""
        keys = [s["key"] for s in self.songs]
        self._scan(Path(self.enterContext(tempfile.TemporaryDirectory())))
        old = self.follow("inspect")
        with self.library.connect() as c:
            c.executemany("INSERT INTO nas_songs VALUES((SELECT active FROM nas_progress),?,?,?,?,?,?)", [
                (0, "blue  1", "TRIO", "Other", "flac", 1024),
                (1, "Blue 2", "Trio", "Other", "flac", 1024),
                (2, "Blue 3", "Trio", "Other", "flac", 1024),
                (3, "Blue 3", "Trio", "Signal", "flac", 1024),  # one complete exact match wins
                (4, "Blue 4", "Trio", "Other", "flac", 1024),
                (5, "Blue 5", "", "Signal", "flac", 1024),
                (6, "Blue 6", "Other", "Other", "flac", 1024),  # title alone proves nothing
            ])
            c.execute("INSERT INTO nas_song_markers VALUES((SELECT active FROM nas_progress),4,?)",
                      (keys[3][:12],))
        info = self._inspect_items()
        self.assertEqual([("manual", "album_mismatch"), ("manual", "album_mismatch"),
                          ("found", "tags"), ("found", "marker"), ("manual", "ambiguous"),
                          ("missing", "")], [(i["reason"], i["detail"]) for i in info["audit"]["items"]])
        self._selected(info, [keys[0], keys[5]], 409)
        self.follow("repair", proof=old["audit"]["proof"], expected=409)
        legacy = self.follow("inspect")["audit"]
        self.assertEqual((3, 2, 1), (legacy["manual"], legacy["found"], legacy["missing"]))
        with patch("playlist_follow.QUEUE_LIMIT", 0):
            result = self.follow("repair", proof=legacy["proof"])
        self.assertEqual((0, 1), (result["added"], result["audit"]["deferred"]))
        with self.library.connect() as c:
            c.execute("INSERT INTO nas_songs VALUES((SELECT active FROM nas_progress),7,?,?,?,?,?)",
                      ("Blue 6", "Trio", "Alternate", "flac", 1024))
        self.assertEqual("album_mismatch", self._inspect_items()["audit"]["items"][-1]["detail"])
        self.assertEqual(0, self.follow("check")["added"])
        self.assertEqual({}, self.jobs())
        self.assertEqual(4, self.follow("inspect")["audit"]["manual"])

    def test_selective_maximum_playlist_fits_only_the_expanded_response_budget(self):
        self.songs = [dict(song(i), name="🌊" * 96, artist="🌊" * 80) for i in range(1, 3001)]
        old = self.follow("inspect")
        new = self._inspect_items()
        self.assertNotIn("items", old["audit"])
        self.assertLess(len(json.dumps(old, ensure_ascii=False).encode()), 512 * 1024)
        self.assertEqual(3000, len(new["audit"]["items"]))
        row = new["audit"]["items"][0]
        self.assertEqual((80, 64), (len(row["name"]), len(row["artist"])))
        self.assertLess(len(json.dumps(new, ensure_ascii=False).encode()), 4 * 1024 * 1024)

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
