"""Read-only playlist snapshots. Credential changes use a separate signed path."""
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
        self.session_lock = threading.RLock()
        self.follow_epoch = secrets.token_hex(16)
        self.recent = OrderedDict()

    def account_scope(self, owner):
        """Opaque local generation. Never derived from a credential or platform ID."""
        with self.session_lock, owner.connect() as conn:
            if conn.execute("SELECT 1 FROM options WHERE k='netease_changing'").fetchone():
                return ""
            record = conn.execute("SELECT value FROM options WHERE k='netease_scope'").fetchone()
            if record is not None:
                return record[0]
            # Existing private installations can have an account before this upgrade.
            conn.execute("INSERT OR IGNORE INTO options VALUES('netease_scope',?)", (secrets.token_hex(16),))
            return conn.execute("SELECT value FROM options WHERE k='netease_scope'").fetchone()[0]

    def begin_change(self, owner):
        # Fence the old generation before touching the external service. A crash
        # leaves sync suspended. No database write lock is held across network I/O.
        with self.session_lock:
            self.follow_epoch = secrets.token_hex(16)
            with owner.connect() as conn:
                return conn.execute("INSERT OR IGNORE INTO options VALUES('netease_changing','1')").rowcount

    def cancel_change(self, owner):
        with owner.connect() as conn:
            conn.execute("DELETE FROM options WHERE k='netease_changing'")

    def finish_change(self, owner, linked):
        with self.session_lock, owner.connect() as conn:
            conn.execute("BEGIN IMMEDIATE")
            conn.execute("INSERT OR REPLACE INTO options VALUES('netease_scope',?)",
                         (secrets.token_hex(16) if linked else "",))
            conn.execute("INSERT OR REPLACE INTO options VALUES('netease_bound',?)", ('1' if linked else '0',))
            conn.execute("DELETE FROM options WHERE k='netease_changing'")
            # Litz follow invalidate slot
            # conn holds BEGIN IMMEDIATE under session_lock.
            with self.lock:
                self.recent.clear()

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
        result = [self.safe(i) for i in batch]
        if result:
            # Attach only job state and file size, never a path or receiver identity.
            with owner.connect() as conn:
                keys = [i["key"] for i in result]
                rows = conn.execute("SELECT track,state,bytes FROM jobs WHERE track IN (" +
                                    ",".join("?" for _ in keys) + ")", keys)
                jobs = {k: (state, size) for k, state, size in rows}
            for song in result:
                if song["key"] in jobs:
                    song["state"], song["size"] = jobs[song["key"]]
        return {"items": result,
                "total": len(items), "offset": offset,
                "cursor": token if finish < len(items) else ""}

    @classmethod
    def cards(cls, owner):
        rows = owner.engine.query("user_playlists", {"sources": ["netease"]})
        return [i for i in rows if i["kind"] == "playlist" and i["source"] == "netease"
                and re.fullmatch(r"[0-9]{1,20}", i["id"])][:cls.LISTS]

    def request(self, owner, data):
        with self.session_lock:
            with owner.connect() as conn:
                check(not conn.execute("SELECT 1 FROM options WHERE k='netease_changing'").fetchone(),
                      503, "netease_review")
            return self._request(owner, data)

    def _request(self, owner, data):
        op = data.get("op")
        check(isinstance(op, str) and data.get("source") == "netease")
        fields = {"kind", "source", "op"}
        if op == "lists":
            check(set(data) == fields)
            items = self.cards(owner)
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
