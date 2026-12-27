"""Read-only playlist snapshots. Credential changes use a separate signed path."""
import hashlib
import re
import secrets
import threading
import time
from collections import OrderedDict
from pathlib import Path

import playlist_follow
import music_quality
from music_shelf import check


def _invalidate_desktop_netease(owner, scope):
    db = getattr(owner, "db", None)
    if not isinstance(db, str) or not db:
        return
    try:
        import desktop_grants
        desktop_grants.invalidate_netease_generation(Path(db).parent, scope)
    except (OSError, ValueError):
        pass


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
        self._list_batch = {}

    def account_scope(self, owner, *, reject_changing=False):
        """Opaque local generation. Never derived from a credential or platform ID."""
        with self.session_lock:
            observed_missing = False
            with owner.connect() as conn:
                if conn.execute("SELECT 1 FROM options WHERE k='netease_changing'").fetchone():
                    check(not reject_changing, 503, "netease_review")
                    return ""
                record = conn.execute("SELECT value FROM options WHERE k='netease_scope'").fetchone()
                if record is not None:
                    return record[0]
                # Existing private installations can have an account before this upgrade.
                observed_missing = True
                conn.execute("INSERT OR IGNORE INTO options VALUES('netease_scope',?)",
                             (secrets.token_hex(16),))
                scope = conn.execute(
                    "SELECT value FROM options WHERE k='netease_scope'").fetchone()[0]
            if observed_missing:
                _invalidate_desktop_netease(owner, scope)
            return scope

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
        scope = secrets.token_hex(16) if linked else ""
        with self.session_lock:
            with owner.connect() as conn:
                conn.execute("BEGIN IMMEDIATE")
                conn.execute("INSERT OR REPLACE INTO options VALUES('netease_scope',?)", (scope,))
                conn.execute("INSERT OR REPLACE INTO options VALUES('netease_bound',?)",
                             ('1' if linked else '0',))
                conn.execute("DELETE FROM options WHERE k='netease_changing'")
                playlist_follow.invalidate(conn)
            with self.lock:
                self.recent.clear()
            _invalidate_desktop_netease(owner, scope)

    @staticmethod
    def safe(item):
        return {k: item[k] for k in ("key", "kind", "name", "source", "album", "artist",
                                     "cover", "duration") if k in item}

    def prune(self):
        for token, (expires, _, _) in list(self.recent.items()):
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
                rows = conn.execute("SELECT track,state,bytes,detail,quality,actual_quality FROM jobs WHERE track IN (" +
                                    ",".join("?" for _ in keys) + ")", keys)
                jobs = {k: (state, size, detail or "", quality or music_quality.AUTO, actual or "")
                        for k, state, size, detail, quality, actual in rows}
            for song in result:
                if song["key"] in jobs:
                    state, size, detail, quality, actual = jobs[song["key"]]
                    song["state"], song["size"], song["detail"] = state, size, detail
                    song["quality"] = quality
                    song["actualQuality"] = actual
                    song["qualityNote"] = music_quality.note_for(quality, actual)
        return {"items": result,
                "total": len(items), "offset": offset,
                "cursor": token if finish < len(items) else ""}

    @classmethod
    def cards(cls, owner):
        rows = owner.engine.query("user_playlists", {"sources": ["netease"]})
        return [i for i in rows if i["kind"] == "playlist" and i["source"] == "netease"
                and re.fullmatch(r"[0-9]{1,20}", i["id"])][:cls.LISTS]

    def request(self, owner, data):
        batch = None
        if data.get("op") == "lists":
            # Join before waiting for the session, releasing the short lock first.
            with self.lock:
                batch = self._list_batch
        with self.session_lock:
            scope = self.account_scope(owner, reject_changing=True)
            check(isinstance(scope, str) and (not scope or re.fullmatch("[a-f0-9]{32}", scope)),
                  503, "netease_review")
            reply = self._request(owner, data, scope, batch)
            if data["op"] in ("lists", "open", "more"):
                reply["scope"] = scope
            return reply

    def _request(self, owner, data, scope, batch):
        op = data.get("op")
        check(isinstance(op, str) and data.get("source") == "netease")
        fields = {"kind", "source", "op"}
        if op == "lists":
            check(set(data) == fields)
            generation = (scope, self.follow_epoch)
            items = batch.get(generation)
            if items is None:
                items = self.cards(owner)
                owner.remember_tracks(items)
                # Publish to current waiters only, even if we joined before a rebind.
                # A later refresh always joins an empty batch. Never cache errors.
                with self.lock:
                    self._list_batch[generation] = items
                    self._list_batch = {}
            # An empty upstream page does not prove the owner has no playlists.
            # No attempt to inspect administrative cookies or to infer an identity.
            return {"items": [self.safe(i) for i in items], "limit": self.LISTS,
                    "state": "ready" if items else "empty_or_signed_out"}
        if op == "song":
            # The paired phone can open the provider's own song page on a tap.
            # Do not accept an ID or URL from a client or expose the full stored item.
            check(set(data) == fields | {"key", "scope"} and scope and data["scope"] == scope,
                  409, "playlist_expired")
            key = data["key"]
            check(isinstance(key, str) and re.fullmatch("[0-9a-f]{24}", key))
            song = owner.track(key)
            sid = song.get("id")
            check(song.get("kind") == "song" and song.get("source") == "netease"
                  and isinstance(sid, str) and re.fullmatch("[1-9][0-9]{0,18}", sid)
                  and hashlib.sha256(("song|netease|" + sid).encode()).hexdigest()[:24] == key)
            return {"key": key, "songId": sid, "scope": scope}
        if op == "more":
            check(set(data) == fields | {"cursor", "offset"})
            token, offset = data["cursor"], data["offset"]
            check(isinstance(token, str) and re.fullmatch("[a-f0-9]{32}", token))
            check(type(offset) is int and offset > 0 and offset % self.PAGE == 0)
            with self.lock:
                self.prune()
                check(token in self.recent, 410, "playlist_expired")
                _, original_scope, items = self.recent[token]
                check(original_scope == scope, 410, "playlist_expired")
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
                self.recent[token] = (self.clock() + 300, scope, items)
                while len(self.recent) > 3:
                    self.recent.popitem(last=False)
        return self.page(owner, items, token, 0)
