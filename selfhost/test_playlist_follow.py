"""All upstream and receiver interactions here use isolated synthetic data."""
import json
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch

from collection_service import Catalog, Library, Problem
import playlist_follow


def song(i, name="Blue"):
    page = Catalog()
    page.feed(f'<li class="song-card" data-name="{name} {i}" data-id="{i}" data-source="netease" '
              'data-artist="Trio" data-album="Signal" data-extra=\'{"song_id":"7","cookie":"discard"}\'></li>')
    return next(iter(page.items.values()))


def card(i=27, count=2):
    page = Catalog()
    page.feed(f"""<div class="playlist-card" onclick="navigateTo('/music/playlist?id={i}&amp;source=netease&amp;name=Liked&amp;track_count={count}')"></div>""")
    return next(iter(page.items.values()))


class FollowTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name) / "library.db"
        self.scope = "session-v1"
        self.library = Library(self.path)
        self.source = {27: [song(1), song(2)]}
        self.key = card()["key"]
        self.install_support()
        self.pair()

    def install_support(self):
        self.library.personal.session_lock = threading.RLock()
        self.library.personal.account_scope = lambda owner: self.scope
        self.library.engine.query = Mock(side_effect=self.query)

    def pair(self):
        data = self.library.pair({"kind": "nas", "name": "Fixture"})
        self.receiver = data["id"]
        self.auth = "Bearer " + self.library.worker(
            "/agent/join", "", json.dumps({"kind": "nas", "code": data["code"]}))["token"]

    def query(self, path, params):
        if path == "user_playlists":
            self.assertEqual({"sources": ["netease"]}, params)
            return [card(i, len(songs)) for i, songs in self.source.items()]
        self.assertEqual("playlist", path)
        self.assertEqual("netease", params["source"])
        return self.source[int(params["id"])]

    def ask(self, op="state", key=None, revision=None):
        data = {"op": op, "key": key or self.key}
        if op != "state":
            data["revision"] = revision or self.ask(key=key)["revision"]
        return self.library.phone("/music/follow", json.dumps(data).encode())

    def claims(self):
        return self.library.worker("/agent/claim", self.auth, b"{}")

    def jobs(self):
        with self.library.connect() as db:
            return dict(db.execute("SELECT track,state FROM jobs"))

    def due(self):
        with self.library.connect() as c:
            c.execute("UPDATE playlist_follows SET due=0")
        self.library.follows.next_wake = 0

    def wait(self):
        self.assertTrue(self.library.follows.fetching.acquire(timeout=5))
        self.library.follows.fetching.release()

    def test_no_default_enrolment_and_short_bound_request(self):
        self.claims()
        self.assertEqual("off", self.ask()["state"])
        self.assertEqual(0, self.library.engine.query.call_count)
        for request in [
            {"key": self.key, "op": "start"},
            {"key": self.key, "op": "state", "playlist": "99"},
            {"key": self.key, "op": "state", "url": "https://example.invalid"},
            {"key": self.key, "op": "state", "source": "netease"},
            {"key": self.key, "op": "start", "revision": "0" * 32},
            {"key": self.key, "op": "start", "revision": 0},
            {"key": self.key, "op": "unsupported"},
            {"key": ["invalid"], "op": "state"},
            {"key": "123", "op": "state"},
        ]:
            with self.assertRaises(Problem):
                self.library.phone("/music/follow", json.dumps(request))
        with self.assertRaises(Problem):
            self.library.phone("/music/follow")
        self.assertEqual(0, self.library.engine.query.call_count)
        self.assertEqual("account", self.ask("start", "0" * 24)["issue"])
        with self.assertRaises(Problem):
            self.library.worker("/music/follow", self.auth, b"{}")
        self.library.manage("remove", {"id": self.receiver})
        self.assertEqual({"state": "pair"}, self.ask())
        del self.library.personal.session_lock
        self.assertEqual({"state": "authorize"}, self.ask())

    def test_pair_and_follow_use_the_original_enrolled_phone_and_body_limit(self):
        import test_gateway
        from cryptography.hazmat.primitives.asymmetric import ec
        fixture = test_gateway.ServerTest()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        fixture.activate()
        self.library = fixture.app.db
        self.install_support()
        state = {"op": "state", "key": self.key}
        other = ec.generate_private_key(ec.SECP256R1())
        self.assertEqual(401, fixture.api("/music/follow", state, key=other)[0])
        self.assertEqual(401, fixture.api("/music/follow", b" " * 4097)[0])
        self.assertEqual("pair", json.loads(fixture.api("/music/follow", state)[1])["state"])
        pair = json.dumps({"kind": "nas", "name": "飞牛 NAS"}, ensure_ascii=False).encode()
        self.assertLess(len(pair), 4096)
        self.assertEqual(401, fixture.api("/links/pair", pair, key=other)[0])
        response, raw = fixture.api("/links/pair", pair)
        self.assertEqual(200, response)
        self.library.worker("/agent/join", "", json.dumps({"kind": "nas", "code": json.loads(raw)["code"]}))
        status = json.loads(fixture.api("/music/follow", state)[1])
        request = json.dumps(dict(state, op="start", revision=status["revision"])).encode()
        self.assertLess(len(request), 4096)
        self.assertEqual(401, fixture.api("/music/follow", request, key=other)[0])
        self.assertEqual(0, self.library.engine.query.call_count)
        result = json.loads(fixture.api("/music/follow", request)[1])
        self.assertEqual(("active", 2), (result["state"], result["baseline"]))
        self.assertFalse(self.jobs())

    def test_baseline_does_not_queue_and_reordering_never_reimports(self):
        self.source[27].insert(0, song(1))
        old = self.ask()
        view = self.ask("start")
        self.assertEqual(("active", 2, 0), (view["state"], view["baseline"], view["added"]))
        self.assertNotIn(self.scope, json.dumps(view))
        self.assertNotIn(self.receiver, json.dumps(view))
        self.assertFalse(self.jobs())
        with self.assertRaises(Problem):
            self.ask("start", revision=old["revision"])
        self.source[27] = [song(2), song(3), song(1), song(3)]
        self.assertEqual(1, self.ask("check")["added"])
        self.source[27] = [song(1)]
        self.ask("check")
        self.source[27] = [song(2), song(1), song(3)]
        self.assertEqual(0, self.ask("check")["added"])
        # A restart does not reset the watermark or open a new subscription.
        self.library = Library(self.path)
        self.install_support()
        self.assertEqual("active", self.ask()["state"])
        self.assertEqual(0, self.ask("check")["added"])
        job = self.claims()
        self.assertEqual(song(3), job["track"])
        self.assertNotIn("cookie", json.dumps(job))
        ack = json.dumps(dict(job=job["job"], lease=job["lease"], detail="saved", bytes=4096))
        self.library.worker("/agent/finish", self.auth, ack)
        self.assertTrue(self.library.worker("/agent/finish", self.auth, ack)["repeated"])
        self.assertEqual({song(3)["key"]: "done"}, self.jobs())
        self.assertNotIn("job", self.claims())

    def test_incomplete_and_empty_snapshots_do_not_advance_or_create_a_baseline(self):
        self.library.engine.query.side_effect = [[card(count=40)], self.source[27]]
        result = self.ask("start")
        self.assertEqual(("off", "incomplete"), (result["state"], result["issue"]))
        self.library.engine.query.side_effect = [[card(count=0)]]
        self.assertEqual("incomplete", self.ask("start")["issue"])
        self.library.engine.query.side_effect = [[card(count=3001)]]
        self.assertEqual("playlist_size", self.ask("start")["issue"])
        self.library.engine.query.side_effect = self.query
        baseline = self.ask("start")
        self.ask("pause")
        self.source[27].append(song(3))
        self.ask("resume")
        for result, expected in [
            ([[card(count=3)], self.source[27][:1]], "incomplete"),
            ([[card(count=1)], [dict(song(4), source="qq")]], "incomplete"),
            ([[card(count=1)], [dict(song(4), kind="album")]], "incomplete"),
            ([[card(count=9999)]], "playlist_size"),
            ([TimeoutError("do not forward upstream data")], "unavailable"),
            ([[]], "account"),
        ]:
            self.library.engine.query.side_effect = result
            state = self.ask("check")
            self.assertEqual(expected, state["issue"])
            self.assertEqual(baseline["success"], state["success"])
            self.assertFalse(self.jobs())
        self.library.engine.query.side_effect = self.query
        self.assertEqual(1, self.ask("check")["added"])
        self.assertEqual({song(3)["key"]: "waiting"}, self.jobs())

    def test_shared_tracks_manual_history_and_full_queue_recovery(self):
        self.source[28] = [song(5)]
        self.ask("start")
        self.ask("start", card(28)["key"])
        self.library.remember_tracks([song(2)])
        self.library.control({"op": "queue", "keys": [song(2)["key"]]})
        self.source[27] += [song(3), song(4)]
        self.source[28] += [song(3)]
        with patch.object(playlist_follow, "QUEUE_LIMIT", 2):
            result = self.ask("check")
            self.assertEqual((1, 1), (result["added"], result["pending"]))
            result = self.ask("check", card(28)["key"])
            self.assertEqual((0, 1), (result["added"], result["skipped"]))
            self.assertEqual(1, self.ask("check")["pending"])
        result = self.ask("check")
        self.assertEqual((1, 0), (result["added"], result["pending"]))
        self.assertEqual({song(n)["key"] for n in (2, 3, 4)}, set(self.jobs()))
        self.library.control({"op": "cancel", "keys": [song(3)["key"]]})
        self.assertEqual(0, self.ask("check")["added"])
        self.assertEqual(0, self.ask("check", card(28)["key"])["added"])
        self.assertNotIn(song(3)["key"], self.jobs())

    def test_nas_inventory_requires_full_label_and_committed_scan(self):
        self.ask("start")
        with self.library.connect() as c:
            c.execute("UPDATE nas_progress SET active='good',ticket='provisional'")
            c.executemany("INSERT INTO nas_songs VALUES(?,?,?,?,?,?,?)", [
                ("good", 0, "Blue 3", "Trio", "Signal", "flac", 42),
                ("good", 1, "Blue 4", "Trio", "Elsewhere", "flac", 42),
                ("provisional", 0, "Blue 5", "Trio", "Signal", "flac", 42),
                ("good", 2, "Blue 6", "Trio", "", "flac", 42),
            ])
        self.source[27] += [song(3), song(4), song(5), dict(song(6), album="")]
        result = self.ask("check")
        self.assertEqual((3, 1), (result["added"], result["skipped"]))
        self.assertEqual({song(n)["key"] for n in (4, 5, 6)}, set(self.jobs()))

    def test_receiver_heartbeat_is_nonblocking_and_serial_pause_wins(self):
        self.ask("start")
        self.source[27].append(song(3))
        self.claims()
        self.assertEqual(2, self.library.engine.query.call_count)  # only the initial snapshot
        entered, finish = threading.Event(), threading.Event()

        def slow(path, params):
            if path == "playlist":
                entered.set()
                if not finish.wait(6):
                    raise TimeoutError()
            return self.query(path, params)

        self.due()
        self.library.engine.query.side_effect = slow
        try:
            self.assertNotIn("job", self.claims())
            self.assertTrue(entered.wait(3))
            self.due()
            self.claims()
            with self.assertRaises(Problem) as duplicate:
                self.ask("check")
            self.assertEqual("follow_busy", duplicate.exception.code)
            self.assertEqual(4, self.library.engine.query.call_count)
            self.assertEqual("paused", self.ask("pause")["state"])
        finally:
            finish.set()
            self.wait()
        self.assertFalse(self.jobs())
        self.due()
        self.claims()
        self.assertEqual(4, self.library.engine.query.call_count)
        self.library.control({"op": "pause"})
        self.ask("resume")
        self.due()
        self.claims()
        self.assertEqual(4, self.library.engine.query.call_count)
        self.assertTrue(self.ask()["queuePaused"])
        self.library.control({"op": "resume"})
        self.claims()
        self.wait()
        self.assertEqual(1, self.ask()["added"])
        self.assertEqual(song(3)["key"], self.claims()["track"]["key"])
        self.assertEqual(6, self.library.engine.query.call_count)

    def test_scope_rotation_and_unpair_cannot_consume_a_late_result(self):
        self.ask("start")
        self.source[27].append(song(3))
        old = self.ask()["revision"]

        def rotate(path, params):
            if path == "playlist":
                self.scope = "session-v2"
            return self.query(path, params)

        self.library.engine.query.side_effect = rotate
        with self.assertRaises(Problem):
            self.ask("check")
        self.assertFalse(self.jobs())
        self.assertEqual("off", self.ask()["state"])
        with self.assertRaises(Problem):
            self.ask("check", revision=old)
        self.library.engine.query.side_effect = self.query
        self.assertEqual(3, self.ask("start")["baseline"])
        self.assertFalse(self.jobs())
        self.library.manage("remove", {"id": self.receiver})
        self.assertEqual({"state": "pair"}, self.ask())
        self.pair()
        self.assertEqual("off", self.ask()["state"])
        self.claims()
        self.assertFalse(self.jobs())

    def test_deauthorization_preserves_manual_tasks_and_completed_files(self):
        self.ask("start")
        self.source[27] += [song(3), song(4)]
        self.ask("check")
        task = self.claims()
        ack = json.dumps(dict(job=task["job"], lease=task["lease"], detail="saved", bytes=2048))
        self.library.worker("/agent/finish", self.auth, ack)
        self.library.remember_tracks([song(1)])
        self.library.control({"op": "queue", "keys": [song(1)["key"]]})
        with self.library.personal.session_lock, self.library.connect() as c:
            c.execute("BEGIN IMMEDIATE")
            playlist_follow.invalidate(c)
            self.scope = ""
        self.assertEqual({song(1)["key"]: "waiting", song(3)["key"]: "done"}, self.jobs())
        self.assertEqual("authorize", self.ask()["state"])
        self.scope = "session-v2"
        self.assertEqual("off", self.ask()["state"])

    def test_interrupted_credential_trial_does_not_commit_staged_results(self):
        self.ask("start")

        def reverted(path, params):
            if path == "playlist":
                self.library.personal.follow_epoch = "attempted-change"
                return [song(20), song(21)]
            return self.query(path, params)

        self.library.engine.query.side_effect = reverted
        with self.assertRaises(Problem) as stale:
            self.ask("check")
        self.assertEqual("follow_changed", stale.exception.code)
        self.assertFalse(self.jobs())
        self.library.engine.query.side_effect = self.query
        self.source[27] += [song(3)]
        self.assertEqual(1, self.ask("check")["added"])

    def test_account_fence_withholds_auto_tasks_and_expired_leases_never_restart_after_revocation(self):
        self.ask("start")
        self.source[27].append(song(3))
        self.ask("check")
        self.library.remember_tracks([song(1)])
        self.library.control({"op": "queue", "keys": [song(1)["key"]]})
        with self.library.connect() as c:
            c.execute("INSERT INTO options VALUES('netease_changing','1')")
        task = self.claims()
        self.assertEqual(song(1)["key"], task["track"]["key"])
        ack = json.dumps(dict(job=task["job"], lease=task["lease"], detail="saved", bytes=2048))
        self.library.worker("/agent/finish", self.auth, ack)
        self.assertNotIn("job", self.claims())
        with self.library.connect() as c:
            c.execute("DELETE FROM options WHERE k='netease_changing'")
        self.assertEqual(song(3)["key"], self.claims()["track"]["key"])
        with self.library.personal.session_lock, self.library.connect() as c:
            c.execute("BEGIN IMMEDIATE")
            playlist_follow.invalidate(c)
            self.scope = ""
            c.execute("UPDATE jobs SET changed=0 WHERE state='working'")
        self.assertNotIn("job", self.claims())
        self.assertEqual("failed", self.jobs()[song(3)["key"]])
        self.library.control({"op": "retry", "keys": [song(3)["key"]]})
        self.assertEqual(song(3)["key"], self.claims()["track"]["key"])

    def test_manual_retry_after_replacing_receiver_outlives_account_revocation(self):
        self.ask("start")
        self.source[27].append(song(3))
        self.ask("check")
        self.library.manage("remove", {"id": self.receiver})
        self.pair()
        self.assertEqual("off", self.ask()["state"])
        self.assertNotIn("job", self.claims())
        self.assertEqual({song(3)["key"]: "failed"}, self.jobs())
        self.library.control({"op": "retry", "keys": [song(3)["key"]]})
        with self.library.personal.session_lock, self.library.connect() as c:
            c.execute("BEGIN IMMEDIATE")
            playlist_follow.invalidate(c)
            self.scope = ""
        self.assertEqual({song(3)["key"]: "waiting"}, self.jobs())
        self.assertEqual(song(3)["key"], self.claims()["track"]["key"])

    def test_stop_restart_and_stale_action(self):
        self.ask("start")
        prior = self.ask()
        self.assertEqual("off", self.ask("stop")["state"])
        self.source[27] += [song(3)]
        self.ask("start")
        with self.assertRaises(Problem):
            self.ask("pause", revision=prior["revision"])
        self.assertEqual(0, self.ask("check")["added"])
        self.assertFalse(self.jobs())
        self.source[27].append(song(4))
        self.assertEqual(1, self.ask("check")["added"])
        self.assertEqual({song(4)["key"]: "waiting"}, self.jobs())
