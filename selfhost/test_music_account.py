"""Fixture-only tests for the authenticated playlists route."""
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch
from io import BytesIO

from collection_service import Catalog, Library, MusicEngine, Problem
from music_account import AccountPlaylists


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
        self.assertEqual(315, self.call("shared", playlist="1234")["total"])
        for op, data in [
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

    def test_html_parser_uses_only_ordered_song_cards_and_keeps_search_bounded(self):
        page = b'<li class="song-card" data-id="2" data-source="netease" data-name="Test"></li>' * 325
        engine = MusicEngine(None)
        engine.start = Mock()
        with patch("collection_service.http.open", side_effect=lambda *a, **kw: BytesIO(page)):
            self.assertEqual(325, len(engine.query("playlist", {"id": "1234", "source": "netease"})))
            self.assertEqual(1, len(engine.query("search", {"q": "Test"})))
