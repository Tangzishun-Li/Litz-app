"""Read-only account collections from the owner's local go-music-dl service.

Only the authenticated phone can enter through Library.find. No remote URLs, login
material, caller-controlled method names, write access, or provider HTML on the wire.
"""
import re
import secrets
import threading
import time
from collections import OrderedDict

from music_shelf import check


class AccountPlaylists:
    PAGE = 120
    MAX = 3000
    # The pinned upstream UI requests page 1 with limit 50.
    LISTS = 50

    def __init__(self, clock=time.monotonic):
        self.clock = clock
        self.lock = threading.Lock()
        self.recent = OrderedDict()

    @staticmethod
    def safe(item):
        return {k: item[k] for k in ("key", "kind", "name", "source", "album", "artist",
                                     "cover", "duration") if k in item}

    def prune(self):
        for token, (expires, _) in list(self.recent.items()):
            if expires <= self.clock():
                del self.recent[token]

    def page(self, owner, items, token, offset):
        batch = items[offset:offset + self.PAGE]
        owner.remember_tracks(batch)
        finish = offset + len(batch)
        return {"items": [self.safe(i) for i in batch],
                "total": len(items), "offset": offset,
                "cursor": token if finish < len(items) else ""}

    def request(self, owner, data):
        op = data.get("op")
        check(isinstance(op, str) and data.get("source") == "netease")
        fields = {"kind", "source", "op"}
        if op == "lists":
            check(set(data) == fields)
            rows = owner.engine.query("user_playlists", {"sources": ["netease"]})
            items = [i for i in rows if i["kind"] == "playlist" and i["source"] == "netease"
                     and re.fullmatch(r"[0-9]{1,20}", i["id"])][:self.LISTS]
            owner.remember_tracks(items)
            # An empty upstream page does not prove the owner has no playlists.
            # No attempt to inspect administrative cookies or to infer an identity.
            return {"items": [self.safe(i) for i in items], "limit": self.LISTS,
                    "state": "ready" if items else "empty_or_signed_out"}
        if op == "more":
            check(set(data) == fields | {"cursor", "offset"})
            token, offset = data["cursor"], data["offset"]
            check(isinstance(token, str) and re.fullmatch("[a-f0-9]{32}", token))
            check(type(offset) is int and offset > 0 and offset % self.PAGE == 0)
            with self.lock:
                self.prune()
                check(token in self.recent, 410, "playlist_expired")
                items = self.recent[token][1]
            check(offset < len(items))
            return self.page(owner, items, token, offset)
        if op == "open":
            check(set(data) == fields | {"key"} and isinstance(data["key"], str) and
                  re.fullmatch("[a-f0-9]{24}", data["key"]))
            card = owner.track(data["key"])
            check(card["kind"] == "playlist" and card["source"] == "netease")
            playlist = card["id"]
        else:
            check(op == "shared" and set(data) == fields | {"playlist"})
            playlist = data["playlist"]
        check(isinstance(playlist, str) and re.fullmatch("[0-9]{1,20}", playlist))
        rows = owner.engine.query("playlist", {"source": "netease", "id": playlist})
        items = [i for i in rows if i["source"] == "netease" and i["kind"] == "song"]
        check(len(items) <= self.MAX, 413, "playlist_size")
        token = ""
        if len(items) > self.PAGE:
            token = secrets.token_hex(16)
            with self.lock:
                self.prune()
                self.recent[token] = (self.clock() + 300, items)
                while len(self.recent) > 3:
                    self.recent.popitem(last=False)
        return self.page(owner, items, token, 0)
