"""Fixture-only tests for the authenticated playlists route."""
import json
import os
import time
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from threading import Event
from urllib.parse import parse_qs
from pathlib import Path
from unittest.mock import Mock, patch
from io import BytesIO

from collection_service import Catalog, Library, MusicEngine, Problem
from music_account import AccountPlaylists
from netease_session import MusicBackend, credentials, session_value
from setup_netease import provision


class AccountTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.db = Library(Path(directory.name) / "test.db")
        self.start = 1
        self.db.personal = AccountPlaylists(clock=lambda: self.start)
        rows = Catalog(3100)
        for i in range(314):
            rows.feed(f'<li class="song-card test" data-id="{i}" data-name="Signal {i}" '
                      'data-source="netease" data-duration="191" data-extra=\'{"song_id":"3","url":"hidden"}\'></li>')
        self.songs = list(rows.items.values())
        lists = Catalog()
        lists.feed("""<div class="playlist-card" onclick="navigateTo('/music/playlist?id=1234\\u0026source=netease\\u0026name=Likes\\u0026track_count=315')"></div>
        <div class="playlist-card" onclick="navigateTo('/music/playlist?id=5678&amp;source=qq&amp;name=Other')"></div>
        <div class="playlist-card" onclick="untrusted()"></div>""")
        self.cards = list(lists.items.values())
        self.db.engine.query = Mock(side_effect=self.stub)

    def stub(self, path, params):
        if path == "user_playlists":
            self.assertEqual(params, {"sources": ["netease"]})
            return self.cards
        self.assertEqual((path, params), ("playlist", {"source": "netease", "id": "1234"}))
        return self.songs + [self.songs[2]]

    def call(self, op, **params):
        return self.db.phone("/music/search", json.dumps(dict(kind="account_playlists",
            source="netease", op=op, **params)).encode())

    def test_lists_detail_order_and_repeatable_snapshot(self):
        lists = self.call("lists")
        self.assertEqual({"scope", "items", "limit", "state"}, set(lists))
        self.assertRegex(lists["scope"], r"^[0-9a-f]{32}$")
        self.assertEqual(AccountPlaylists().account_scope(self.db), lists["scope"])
        self.assertNotEqual(self.db.personal.follow_epoch, lists["scope"])
        self.assertEqual(lists["state"], "ready")
        self.assertEqual(1, len(lists["items"]))
        card = lists["items"][0]
        self.assertEqual(("Likes", 315), (card["name"], card["duration"]))
        self.assertNotIn("id", card)
        self.assertNotIn("extra", card)
        first = self.call("open", key=card["key"])
        self.assertEqual((315, 120), (first["total"], len(first["items"])))
        self.assertNotIn("hidden", json.dumps(first))
        self.assertEqual(first["items"][0]["kind"], "song")
        token = first["cursor"]
        second = self.call("more", cursor=token, offset=120)
        self.assertEqual(second, self.call("more", cursor=token, offset=120))
        third = self.call("more", cursor=token, offset=240)
        self.assertFalse(third["cursor"])
        for page in (first, second, third):
            self.assertEqual({"scope", "items", "total", "offset", "cursor"}, set(page))
            self.assertEqual(lists["scope"], page["scope"])
        keys = [row["key"] for page in (first, second, third) for row in page["items"]]
        self.assertEqual(keys, [song["key"] for song in self.songs] + [self.songs[2]["key"]])
        self.assertEqual(2, self.db.engine.query.call_count)
        self.assertEqual(1, self.db.control(dict(op="save", keys=[keys[-1]]))["count"])
        self.assertEqual(1, self.db.control(dict(op="queue", keys=[keys[0]]))["count"])
        self.start += 300
        with self.assertRaises(Problem) as expired:
            self.call("more", cursor=token, offset=120)
        self.assertEqual(410, expired.exception.status)

    def test_empty_missing_login_shared_and_rejected_payloads(self):
        self.cards.clear()
        self.assertEqual("empty_or_signed_out", self.call("lists")["state"])
        shared = self.call("shared", playlist="1234")
        self.assertEqual(315, shared["total"])
        self.assertNotIn("scope", shared)
        for op, data in [
            ("lists", {"scope": "a"*32}), ("like", {}), ("unlike", {}),
            ("more", {"scope": "a"*32, "cursor": shared["cursor"], "offset": 120}),
            ("lists", {"cookie": "fake"}), ("shared", {"playlist": "https://example.org"}),
            ("shared", {"playlist": 4}), ("open", {"key": "other"}), ("more", {"cursor": "0"*32, "offset": 1}),
            ("more", {"cursor": "0"*32, "offset": 120}), ("login", {}), ("qr_login", {})
        ]:
            with self.assertRaises(Problem):
                self.call(op, **data)
        self.assertEqual(2, self.db.engine.query.call_count)
        self.songs *= 10
        with self.assertRaises(Problem) as too_many:
            self.call("shared", playlist="1234")
        self.assertEqual("playlist_size", too_many.exception.code)

    def test_no_identity_or_heart_hint_from_metadata_or_malformed_scope(self):
        self.cards[0].update(name="我喜欢的音乐", user_id="fixture-private", token="fixture-private",
                             session="fixture-private", extra={"subscribed": "false", "user_id": "fixture-private"})
        result = self.call("lists")
        self.assertNotIn("heartKey", result)
        self.assertNotIn("fixture-private", json.dumps(result))
        with self.db.connect() as conn:
            conn.execute("UPDATE options SET value='fixture-private' WHERE k='netease_scope'")
        with self.assertRaises(Problem) as failed:
            self.call("lists")
        self.assertEqual((503, "netease_review"), (failed.exception.status, failed.exception.code))
        self.assertEqual(1, self.db.engine.query.call_count)

    def test_stale_snapshot_cannot_be_relabeled_even_if_still_in_memory(self):
        card = self.call("lists")["items"][0]
        first = self.call("open", key=card["key"])
        # Change the persisted generation without relying on this instance clearing its cursors.
        AccountPlaylists().finish_change(self.db, True)
        with patch.object(self.db, "remember_tracks") as remember:
            with self.assertRaises(Problem) as stale:
                self.call("more", cursor=first["cursor"], offset=120)
            self.assertEqual((410, "playlist_expired"), (stale.exception.status, stale.exception.code))
            remember.assert_not_called()
        fresh = self.call("open", key=card["key"])
        self.assertNotEqual(first["scope"], fresh["scope"])
        self.assertEqual(fresh["scope"], self.call("more", cursor=fresh["cursor"], offset=120)["scope"])

    def test_review_blocks_all_reads_and_verified_rollback_preserves_snapshot(self):
        card = self.call("lists")["items"][0]
        first = self.call("open", key=card["key"])
        self.db.personal.begin_change(self.db)
        for op, params in (("lists", {}), ("open", {"key": card["key"]}),
                           ("more", {"cursor": first["cursor"], "offset": 120})):
            with self.subTest(op=op):
                with self.assertRaises(Problem) as pending:
                    self.call(op, **params)
                self.assertEqual((503, "netease_review"), (pending.exception.status, pending.exception.code))
        self.db.personal.cancel_change(self.db)
        second = self.call("more", cursor=first["cursor"], offset=120)
        self.assertEqual(first["scope"], second["scope"])
        self.assertEqual(2, self.db.engine.query.call_count)

    def overlapping_lists(self, between):
        # Queue one reader at the real session lock, then let a second read finish first.
        account = self.db.personal
        lock = account.session_lock
        queued = Event()

        def enter():
            queued.set()
            return lock.__enter__()

        with ThreadPoolExecutor(max_workers=1) as pool:
            with lock:
                with patch.object(account, "session_lock") as gate:
                    gate.__enter__.side_effect = enter
                    gate.__exit__.side_effect = lock.__exit__
                    waiting = pool.submit(self.call, "lists")
                    self.assertTrue(queued.wait(5))
                first = self.call("lists")
                between()
            return first, waiting.result(timeout=5)

    def test_only_overlapping_lists_share_a_successful_read(self):
        first, waiting = self.overlapping_lists(self.cards.clear)
        self.assertEqual(1, self.db.engine.query.call_count)
        self.assertEqual("ready", first["state"])
        self.assertEqual(first, waiting)
        self.assertIsNot(first["items"][0], waiting["items"][0])
        self.assertEqual("empty_or_signed_out", self.call("lists")["state"])
        self.db.engine.query.side_effect = Problem(503, "engine")
        with self.assertRaises(Problem) as outage:
            self.call("lists")
        self.assertEqual("engine", outage.exception.code)
        self.db.engine.query.side_effect = self.stub
        self.assertEqual("empty_or_signed_out", self.call("lists")["state"])
        self.assertEqual(4, self.db.engine.query.call_count)

    def test_waiting_reader_rechecks_scope_and_authorization_attempt(self):
        account = self.db.personal
        for change in ("bind", "rollback", "unbind"):
            with self.subTest(change=change):
                self.cards[0]["name"] = "Before"

                def replace():
                    account.begin_change(self.db)
                    if change == "rollback":
                        account.cancel_change(self.db)
                    else:
                        account.finish_change(self.db, change == "bind")
                    self.cards[0] = dict(self.cards[0], name="After")

                first, waiting = self.overlapping_lists(replace)
                self.assertEqual("Before", first["items"][0]["name"])
                self.assertEqual("After", waiting["items"][0]["name"])
                self.assertEqual(change == "rollback", first["scope"] == waiting["scope"])
                self.assertEqual(account.account_scope(self.db), waiting["scope"])
        self.assertEqual(6, self.db.engine.query.call_count)

    def test_html_parser_uses_only_ordered_song_cards_and_keeps_search_bounded(self):
        page = b'<li class="song-card" data-id="2" data-source="netease" data-name="Test"></li>' * 325
        engine = MusicEngine(None)
        engine.start = Mock()
        with patch("collection_service.http.open", side_effect=lambda *a, **kw: BytesIO(page)):
            self.assertEqual(325, len(engine.query("playlist", {"id": "1234", "source": "netease"})))
            self.assertEqual(1, len(engine.query("search", {"q": "Test"})))

    def local_backend(self):
        """Model only the form login, session cookie and single-key patch of the pinned server."""
        fake = {"netease": "MUSIC_U=first", "other": "other-test"}
        auth = {"username": "fixture", "password": "test-only"}
        self.db.engine.start = Mock()
        self.lost = False
        self.redirect = False
        self.writes = []
        self.enterContext(patch.dict(os.environ, {"LITZ_NETEASE_ADMIN_FILE": "fixture"}))
        self.enterContext(patch("netease_session.credentials", return_value=auth))
        def connection(host, port, timeout):
            self.assertEqual((host, port), ("music-dl", 8080))
            client = Mock()
            def request(method, path, body, headers):
                self.assertEqual(headers["X-Requested-With"], "XMLHttpRequest")
                result = Mock(status=200)
                if path == "/music/login":
                    self.assertEqual("POST", method)
                    self.assertEqual(auth, {k: v[0] for k, v in parse_qs(body.decode()).items()})
                    self.assertNotIn("Cookie", headers)
                    result.status = 302
                    fields = {"Location": "https://fixture.invalid" if self.redirect else "/music",
                              "Set-Cookie": "music_dl_session=abc.def; Path=/music; HttpOnly; SameSite=Lax"}
                    result.getheader.side_effect = fields.get
                else:
                    self.assertEqual("/music/cookies", path)
                    self.assertEqual("music_dl_session=abc.def", headers["Cookie"])
                    if method == "GET":
                        self.assertIsNone(body)
                        result.read.return_value = json.dumps(fake).encode()
                    else:
                        self.assertEqual("POST", method)
                        update = json.loads(body)
                        self.assertEqual({"netease"}, set(update))
                        self.writes.append(update["netease"])
                        if update["netease"]:
                            fake.update(update)
                        else:
                            fake.pop("netease", None)
                        if self.lost:
                            self.lost = False
                            raise TimeoutError()
                        result.read.return_value = b'{"status":"ok"}'
                client.getresponse.return_value = result
            client.request.side_effect = request
            return client
        self.enterContext(patch("netease_session.HTTPConnection", side_effect=connection))
        return fake

    def session(self, op="status", ticket=None, **extra):
        data = dict(op=op, **extra)
        if ticket:
            data.update(confirm=True, stamp=ticket["stamp"], ticket=ticket["ticket"])
        return self.db.phone("/music/netease", json.dumps(data).encode())

    def bound_flag(self):
        with self.db.connect() as conn:
            return dict(conn.execute("SELECT k,value FROM options")).get("netease_bound")

    def test_session_scope_and_cursors_change_only_after_verified_bind_and_unbind(self):
        backend = self.local_backend()
        previous = self.db.personal.account_scope(self.db)
        self.assertTrue(previous)
        self.assertIsNone(self.bound_flag())
        original = self.call("shared", playlist="1234")
        ticket = self.session()
        self.assertEqual({"version", "enabled", "linked", "stamp", "ticket"}, set(ticket))
        self.assertTrue(ticket["linked"])
        update = "MUSIC_U=second=; __csrf=a%2Fb; NMTID=online"
        reply = self.session("bind", ticket, cookie=update)
        self.assertEqual({"version": 1, "linked": True}, reply)
        self.assertEqual([update], self.writes)
        self.assertEqual(update, backend["netease"])
        self.assertEqual("1", self.bound_flag())
        self.assertNotEqual(previous, self.db.personal.account_scope(self.db))
        self.assertEqual(self.db.personal.account_scope(self.db), AccountPlaylists().account_scope(self.db))
        bound = self.call("lists")
        self.assertEqual(self.db.personal.account_scope(self.db), bound["scope"])
        key = bound["items"][0]["key"]
        page = self.call("open", key=key)
        self.assertEqual(bound["scope"], page["scope"])
        with self.assertRaises(Problem):
            self.call("more", cursor=original["cursor"], offset=120)
        with self.assertRaises(Problem):
            self.session("unbind", ticket)
        self.assertEqual({"version": 1, "linked": False}, self.session("unbind", self.session()))
        self.assertEqual({"other": "other-test"}, backend)
        self.assertEqual("0", self.bound_flag())
        self.assertEqual("", AccountPlaylists().account_scope(self.db))
        with self.assertRaises(Problem) as expired:
            self.call("more", cursor=page["cursor"], offset=120)
        self.assertEqual(410, expired.exception.status)
        self.cards.clear()
        self.assertEqual("", self.call("lists")["scope"])
        public = self.call("open", key=key)
        self.assertEqual("", public["scope"])
        self.assertEqual("", self.call("more", cursor=public["cursor"], offset=120)["scope"])
        self.assertFalse(self.session()["linked"])
        self.assertNotIn(b"MUSIC_U", Path(self.db.db).read_bytes())
        self.assertNotIn(b"other-test", Path(self.db.db).read_bytes())

    def test_unverified_or_interrupted_bind_restores_only_previous_account(self):
        backend = self.local_backend()
        self.session("bind", self.session(), cookie="MUSIC_U=verified")
        self.writes.clear()
        previous = self.db.personal.account_scope(self.db)
        original = backend.copy()
        self.cards.clear()
        for lost, code in ((False, "netease_unverified"), (True, "netease_restored")):
            epoch = self.db.personal.follow_epoch
            self.lost = lost
            with self.assertRaises(Problem) as err:
                self.session("bind", self.session(), cookie="MUSIC_U=second")
            self.assertEqual(code, err.exception.code)
            self.assertEqual(original, backend)
            self.assertEqual("1", self.bound_flag())
            self.assertNotEqual(epoch, self.db.personal.follow_epoch)
            self.assertEqual(previous, self.db.personal.account_scope(self.db))
        self.assertEqual(4, len(self.writes))
        self.assertEqual(2, self.db.engine.query.call_count)

    def test_session_fences_stale_dialog_and_external_change_without_overwriting_it(self):
        backend = self.local_backend()
        token = self.session()
        backend["netease"] = "MUSIC_U=replaced"
        with self.assertRaises(Problem) as err:
            self.session("unbind", token)
        self.assertEqual("netease_changed", err.exception.code)
        self.assertFalse(self.writes)
        def change_while_verifying(*_):
            self.assertFalse(self.db.personal.account_scope(self.db))
            backend["netease"] = "MUSIC_U=outside"
            return self.cards
        self.db.engine.query.side_effect = change_while_verifying
        with self.assertRaises(Problem) as err:
            self.session("bind", self.session(), cookie="MUSIC_U=candidate")
        self.assertEqual("netease_review", err.exception.code)
        self.assertEqual("MUSIC_U=outside", backend["netease"])
        self.assertFalse(AccountPlaylists().account_scope(self.db))
        with self.assertRaises(Problem):
            self.call("lists")
        self.session("unbind", self.session())
        self.assertNotIn("netease", backend)

    def test_interrupted_unlink_can_be_confirmed_after_restart_without_an_upstream_cookie(self):
        backend = self.local_backend()
        self.session("bind", self.session(), cookie="MUSIC_U=fixture")
        self.db.personal.begin_change(self.db)
        del backend["netease"]
        self.db.personal = AccountPlaylists()
        self.assertFalse(self.db.personal.account_scope(self.db))
        pending = self.session()
        self.assertTrue(pending["review"])
        self.assertFalse(pending["linked"])
        self.assertEqual("1", self.bound_flag())
        self.session("unbind", pending)
        self.assertNotIn("review", self.session())
        self.assertEqual("0", self.bound_flag())
        self.assertFalse(self.db.personal.account_scope(self.db))
        self.assertEqual({"other": "other-test"}, backend)

    def test_strict_cookie_shape_confirmation_target_and_redirect_handling(self):
        for value in (None, "", "MUSIC_A=guest", "MUSIC_U=", "MUSIC_U=yes\nHost: other",
                      "MUSIC_U=x; provider=y", "MUSIC_U=x; MUSIC_U=y", "MUSIC_U=x" + "x" * 3500,
                      "MUSIC_U=x;__csrf=y", "MUSIC_U=支", "MUSIC_U=a b", "MUSIC_U=a,b"):
            with self.assertRaises(Problem):
                session_value(value)
        for dest in ("https://remote.invalid/music/", "http://music-dl:8080/other/",
                     "http://127.0.0.1:22@remote.invalid/music/", "http://127.0.0.1:0/music/",
                     "http://127.0.0.1:9000/music/?next=other", "http://localhost:99999/music/"):
            with self.assertRaises(Problem):
                MusicBackend(dest)
        self.assertEqual(9090, MusicBackend("http://127.0.0.1:9090/music/").port)
        self.local_backend()
        with self.assertRaises(Problem):
            self.session("bind", cookie="MUSIC_U=sample", confirm=False)
        with self.assertRaises(Problem):
            self.session("bind", self.session(), cookie="MUSIC_U=sample", source="other")
        with self.assertRaises(Problem):
            self.session("unbind", dict(stamp=int(time.time())-660, ticket="0"*64))
        self.redirect = True
        with self.assertRaises(Problem):
            self.session()
        self.assertFalse(self.writes)

    def test_owner_side_setup_requires_token_and_existing_admin_is_never_reset(self):
        backend = MusicBackend("http://127.0.0.1:9090/music/")
        path = Path(self.db.db).parent / "owner.json"
        backend.read = Mock(side_effect=[Problem(503, "netease_admin"), Problem(503, "netease_setup"), ""])
        backend._send = Mock()
        backend.login = Mock()
        with self.assertRaises(Problem):
            provision(backend, path, True, lambda _: self.fail("no prompt"))
        self.assertFalse(path.exists())
        with patch("stat.S_IMODE", return_value=0o700) if os.name == "nt" else self.subTest("owner"):
            provision(backend, path, True, lambda _: "x"*32)
        backend._send.assert_called_once()
        action, payload = backend._send.call_args.args
        self.assertEqual("setup", action)
        self.assertEqual("x"*32, payload["setup_token"])
        self.assertEqual(payload["password"], payload["password_confirm"])
        self.assertNotIn("setup_token", path.read_text())
        if os.name == "posix":
            self.assertEqual(credentials(str(path)), backend.login.call_args.args[0])
            path.chmod(0o644)
            with self.assertRaises(Problem):
                credentials(str(path))

    def test_playlist_job_flags_and_duplicates_never_add_downloads_implicitly(self):
        page = self.call("shared", playlist="1234")
        key = page["items"][2]["key"]
        self.assertNotIn("state", page["items"][2])
        self.assertEqual(1, self.db.control(dict(op="queue", keys=[key, key]))["count"])
        self.assertEqual(0, self.db.control(dict(op="queue", keys=[key]))["count"])
        with self.db.connect() as conn:
            conn.execute("UPDATE jobs SET state='done',bytes=521 WHERE track=?", (key,))
        page = self.call("shared", playlist="1234")
        second = self.call("more", cursor=page["cursor"], offset=240)
        self.assertEqual(page["items"][2], second["items"][-1])
        self.assertEqual(("done", 521), (page["items"][2]["state"], page["items"][2]["size"]))
        self.assertEqual({"done": 1, "saved": 0}, self.db.status()["counts"])
