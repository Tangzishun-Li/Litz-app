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

    def link(self, scope):
        self.enterContext(patch.dict("os.environ", {"LITZ_NAS_ACCOUNT_AUDIO": "1"}))
        self.scope = scope
        with self.library.connect() as c:
            c.execute("INSERT OR REPLACE INTO options VALUES('netease_scope',?)", (scope,))
            c.execute("INSERT OR REPLACE INTO options VALUES('netease_bound','1')")

    def mirror(self, key=None, **changes):
        data = dict(op="mirror", key=key or self.key, scope=self.scope, revision=self.ask(key=key)["revision"])
        return self.library.phone("/music/follow", json.dumps({**data, **changes}))

    def catalog_claim(self, *, audio=True):
        caps = dict(catalog=True)
        if audio:
            caps.update(audio="v1", formats=["mp3"], max_bytes=24 << 20)
        return self.library.worker("/agent/claim", self.auth, json.dumps(caps))

    def upload(self, rows, **fields):
        ticket = self.catalog_claim()["scan"]
        if rows:
            batch = dict(scan=ticket, offset=0, items=rows)
            self.library.worker("/agent/catalog", self.auth, json.dumps(batch))
        end = dict(scan=ticket, offset=len(rows), end=True, **fields)
        self.library.worker("/agent/catalog", self.auth, json.dumps(end))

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

    def test_mirror_requires_an_explicit_phone_request_and_a_live_account_binding(self):
        self.scope = "a" * 32
        old = self.ask()
        self.assertTrue(old["mirrorSupported"])
        self.assertFalse(old["mirrorBound"])
        with self.assertRaises(Problem) as unbound:
            self.mirror()
        self.assertEqual((409, "account"), (unbound.exception.status, unbound.exception.code))
        self.link(self.scope)
        self.assertTrue(self.ask()["mirrorBound"])
        with self.assertRaises(Problem) as desktop:
            self.library.follows.phone(dict(op="mirror", key=self.key, scope=self.scope,
                                            revision=self.ask()["revision"]), authorize=Mock())
        self.assertEqual(403, desktop.exception.status)
        self.library.engine.query.assert_not_called()

        def rotate(path, params):
            if path == "playlist":
                self.link("b" * 32)
            return self.query(path, params)

        self.library.engine.query.side_effect = rotate
        with self.assertRaises(Problem) as changed:
            self.mirror()
        self.assertEqual("follow_changed", changed.exception.code)
        self.assertEqual("off", self.ask()["state"])
        self.assertFalse(self.jobs())

    def test_mirror_waits_for_receiver_then_compares_before_each_new_batch(self):
        self.link("a" * 32)
        old = self.ask()
        self.assertTrue(old["mirrorSupported"])
        result = self.mirror()
        self.assertTrue(result["mirroring"] and result["preparing"])
        self.assertEqual({}, self.jobs())
        # No phone requests until the receiver has woken the persisted subscription.
        self.library = Library(self.path)
        self.install_support()
        self.catalog_claim()
        self.wait()
        self.source[27].append(song(3))
        rows = [["Blue 1", "Trio", "Signal", "mp3", 42], ["Blue 3", "Trio", "Other", "flac", 42]]
        self.upload(rows)
        self.library.follows.next_wake = 0
        self.catalog_claim()
        self.wait()
        result = self.ask()
        self.assertFalse(result["preparing"])
        self.assertEqual((1, 1), (result["added"], result["review"]))
        self.assertEqual({song(2)["key"]: "waiting"}, self.jobs())
        self.library.control({"op": "cancel", "keys": [song(2)["key"]]})
        with self.library.connect() as c:
            c.execute("UPDATE nas_progress SET updated=0")
        self.assertEqual("idle", self.ask("check")["catalog"]["state"])
        self.source[27].append(song(4))
        self.assertEqual("pending", self.ask("check")["catalog"]["state"])
        self.upload(rows, skipped=1)
        self.assertEqual(0, self.ask("check")["added"])
        self.assertFalse(self.jobs())
        self.upload(rows)
        self.assertEqual(1, self.ask("check")["added"])
        self.assertEqual({song(4)["key"]: "waiting"}, self.jobs())
        self.ask("stop")
        with self.assertRaises(Problem):
            self.mirror(revision=old["revision"])

    def test_mirror_is_a_separate_scoped_upgrade_and_overflow_keeps_its_origin(self):
        self.link("b" * 32)
        self.catalog_claim()
        self.ask("start")
        self.ask("pause")
        self.ask("scan")
        self.upload([])
        self.assertFalse(self.ask()["mirroring"])
        for changes in ({"scope": ""}, {"scope": "a" * 32}, {"revision": "0" * 32}, {"proof": "a" * 32}):
            with self.assertRaises(Problem):
                self.mirror(**changes)
        self.assertEqual("paused", self.ask()["state"])
        with patch.object(playlist_follow, "QUEUE_LIMIT", 1):
            result = self.mirror()
            self.assertEqual(("active", 1, 1), (result["state"], result["added"], result["pending"]))
            with self.assertRaises(Problem):
                self.mirror()
            cancelled = next(iter(self.jobs()))
            self.library.control({"op": "cancel", "keys": [cancelled]})
            self.assertEqual(1, self.ask("check")["added"])
            self.assertNotIn(cancelled, self.jobs())
        with self.library.connect() as c:
            self.assertEqual(1, c.execute("SELECT COUNT(*) FROM playlist_mirror_jobs").fetchone()[0])
        self.source[27].append(song(3))
        with self.library.connect() as c:
            c.execute("UPDATE nas_progress SET updated=0")
        self.assertEqual("pending", self.ask("check")["catalog"]["state"])
        self.assertEqual("idle", self.ask("pause")["catalog"]["state"])
        self.assertTrue(self.ask("resume")["mirroring"])
        self.ask("scan")
        self.assertEqual("pending", self.ask("stop")["catalog"]["state"])  # independent manual scan

    def test_mirror_never_retries_uncertain_rights_or_manual_quality(self):
        self.link("c" * 32)
        self.catalog_claim()
        self.ask("scan")
        self.upload([])
        self.source[27].extend([song(3), song(4)])
        keys = [item["key"] for item in self.source[27]]
        self.library.remember_tracks(self.source[27])
        self.library.control({"op": "queue", "keys": keys})
        with self.library.connect() as c:
            c.executemany("UPDATE jobs SET state='failed',detail=?,quality=? WHERE track=?", [
                ("quality_rights", "auto", keys[0]), ("unavailable", "auto", keys[1]),
                ("timeout", "high", keys[2]), ("timeout", "auto", keys[3])])
        result = self.mirror()
        self.assertEqual((1, 3), (result["added"], result["review"]))
        self.assertEqual(dict(zip(keys, ["failed", "failed", "failed", "waiting"])), self.jobs())
        # Simulate an accepted lease without depending on delivery settings.
        with self.library.connect() as c:
            job = c.execute("SELECT id FROM jobs WHERE track=?", (keys[3],)).fetchone()[0]
            c.execute("UPDATE jobs SET state='working',lease=? WHERE id=?", ("a" * 32, job))
        receipt = dict(job=job, lease="a" * 32, detail="timeout", bytes=0)
        self.library.worker("/agent/finish", self.auth, json.dumps(receipt))
        self.assertEqual(0, self.ask("check")["added"])
        self.assertEqual("failed", self.jobs()[keys[3]])
        with self.library.connect() as c:
            self.assertFalse(c.execute("SELECT 1 FROM playlist_mirror_jobs").fetchone())

    def test_mirror_failure_empty_and_partial_scans_never_prove_missing_files(self):
        self.link("d" * 32)
        self.catalog_claim()
        rows = [["Blue 1", "Trio", "Signal", "flac", 1024]]
        self.ask("scan")
        self.upload(rows)
        self.ask("scan")
        self.upload([])
        self.assertEqual("empty", self.ask()["catalog"]["detail"])
        self.assertTrue(self.mirror()["preparing"])
        self.assertFalse(self.ask("pause")["catalog"]["usable"])
        self.ask("resume")
        self.assertEqual("pending", self.ask("check")["catalog"]["state"])
        ticket = self.catalog_claim()["scan"]
        self.library.worker("/agent/catalog", self.auth, json.dumps(dict(scan=ticket, failed=True)))
        self.assertEqual("source", self.ask()["catalog"]["detail"])
        self.assertTrue(self.ask("check")["preparing"])
        self.upload(rows, truncated=True)
        self.assertFalse(self.ask()["catalog"]["usable"])
        self.assertTrue(self.ask("check")["preparing"])
        self.assertEqual({}, self.jobs())
        self.upload(rows)
        self.assertEqual(1, self.ask("check")["added"])
        self.assertEqual({song(2)["key"]: "waiting"}, self.jobs())

    def test_mirror_shares_scans_and_only_remembers_relevant_cancellations(self):
        self.link("e" * 32)
        self.catalog_claim()
        self.source[28] = [song(3)]
        other = card(28)["key"]
        off = self.ask(key=other)["revision"]
        self.assertEqual("pending", self.mirror()["catalog"]["state"])
        self.assertEqual("pending", self.mirror(other)["catalog"]["state"])
        self.library.control({"op": "pause"})
        self.assertNotIn("scan", self.catalog_claim())
        self.library.control({"op": "resume"})
        self.assertEqual("pending", self.ask("pause", other)["catalog"]["state"])
        self.library.remember_tracks([song(1), song(4)])
        keys = [song(1)["key"], song(4)["key"]]
        self.library.control({"op": "queue", "keys": keys})
        self.library.control({"op": "cancel", "keys": keys})
        self.upload([])
        self.source[27].append(song(4))
        self.assertEqual(2, self.ask("check")["added"])
        self.assertEqual({song(2)["key"], song(4)["key"]}, set(self.jobs()))
        self.assertTrue(self.ask(key=other)["preparing"])
        self.ask("stop", other)
        self.assertEqual("off", self.ask(key=other)["state"])
        with self.assertRaises(Problem) as replay:
            self.mirror(other, revision=off)
        self.assertEqual("follow_changed", replay.exception.code)

    def test_mirror_upgrade_keeps_prior_one_time_repairs_and_drops_withdrawn_overflow(self):
        self.link("f" * 32)
        self.catalog_claim()
        self.ask("scan")
        self.upload([])
        preview = self.ask("inspect")
        with patch.object(playlist_follow, "QUEUE_LIMIT", 0):
            body = dict(op="repair", key=self.key, revision=preview["revision"], proof=preview["audit"]["proof"])
            self.assertEqual(2, self.library.phone("/music/follow", json.dumps(body))["pending"])
            self.source[27].append(song(3))
            result = self.mirror()
            self.assertEqual((0, 3), (result["added"], result["pending"]))
            self.source[27].remove(song(1))
            self.assertEqual(2, self.ask("check")["pending"])
        self.catalog_claim(audio=False)
        legacy = self.ask("check")
        self.assertEqual((1, 1), (legacy["added"], legacy["pending"]))
        self.assertEqual({song(2)["key"]: "waiting"}, self.jobs())
        self.catalog_claim()
        self.wait()
        self.assertEqual({song(2)["key"], song(3)["key"]}, set(self.jobs()))
        with self.library.connect() as c:
            mirrors = c.execute("SELECT track FROM jobs JOIN playlist_mirror_jobs ON id=job")
            self.assertEqual([song(3)["key"]], [r[0] for r in mirrors])

    def test_unavailable_mirror_does_not_reserve_manual_slots_and_recovers_on_heartbeat(self):
        self.link("1" * 32)
        self.source[27] = [song(i) for i in range(1, 501)]
        self.source[28] = [song(1), song(501)]
        other = card(28)["key"]
        with patch.dict("os.environ", {"LITZ_NAS_ACCOUNT_AUDIO": "0"}):
            self.catalog_claim()
            self.ask("scan")
            self.upload([])
            result = self.mirror()
            self.assertFalse(result["mirrorAudio"])
            self.assertFalse(result["preparing"])
            self.assertEqual((0, 500), (result["added"], result["pending"]))
            self.assertEqual({}, self.jobs())
        # An inventory-only heartbeat still cannot accept protected tasks.
        self.catalog_claim(audio=False)
        self.assertEqual(500, self.ask("check")["pending"])
        self.assertEqual(2, self.mirror(other)["pending"])
        self.ask("pause", other)
        self.assertFalse(self.jobs())
        manual = song(600)
        self.library.remember_tracks([manual])
        self.assertEqual(1, self.library.control(dict(op="queue", keys=[manual["key"]]))["count"])
        removed = self.source[27].pop()["key"]
        self.assertEqual(manual["key"], self.catalog_claim()["track"]["key"])
        self.wait()
        result = self.ask()
        self.assertTrue(result["mirrorAudio"])
        self.assertEqual((499, 0), (result["added"], result["pending"]))
        self.assertEqual(500, len(self.jobs()))
        self.assertNotIn(removed, self.jobs())
        self.assertEqual("paused", self.ask(key=other)["state"])
        self.ask("resume", other)
        # The overlapping song is already queued. Only the new one is pending.
        self.assertEqual(1, self.ask("check", other)["pending"])
        self.assertNotIn(song(501)["key"], self.jobs())

    def test_waiting_for_delivery_never_rescans_or_carries_consent_to_another_account(self):
        self.link("2" * 32)
        self.catalog_claim()
        self.ask("scan")
        self.upload([])
        self.catalog_claim(audio=False)
        self.assertEqual(2, self.mirror()["pending"])
        with self.library.connect() as c:
            c.execute("UPDATE nas_progress SET updated=0")
        self.assertEqual("idle", self.ask("check")["catalog"]["state"])
        with self.library.personal.session_lock, self.library.connect() as c:
            c.execute("BEGIN IMMEDIATE")
            playlist_follow.invalidate(c)
        self.link("3" * 32)
        self.assertNotIn("job", self.catalog_claim())
        self.wait()
        self.assertEqual("off", self.ask()["state"])
        self.assertFalse(self.jobs())
        with self.library.connect() as c:
            self.assertFalse(c.execute("SELECT 1 FROM playlist_repairs").fetchone())

    def test_cancel_after_scan_deadline_keeps_previous_inventory_unusable(self):
        self.catalog_claim()
        self.ask("scan")
        self.upload([["Blue 1", "Trio", "Signal", "mp3", 1024]])
        self.assertTrue(self.ask()["catalog"]["usable"])
        self.ask("scan")
        self.assertIn("scan", self.catalog_claim())
        with self.library.connect() as c:
            c.execute("UPDATE nas_progress SET deadline=1")
        for _ in range(2):
            result = self.library.phone("/music/catalog", b'{"op":"cancel"}')
            self.assertEqual(("failed", "timeout", 1), (result["state"], result["detail"], result["count"]))
            self.assertFalse(self.ask()["catalog"]["usable"])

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
