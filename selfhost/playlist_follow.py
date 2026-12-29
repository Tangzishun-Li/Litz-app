"""Opt-in NetEase playlist checks for the existing, authenticated NAS queue."""
from contextlib import contextmanager, nullcontext
from http.client import HTTPException
import hashlib
import json
import re
import secrets
import sqlite3
import threading
import time

import music_shelf
import nas_delivery
import playlist_backup as backup
from music_shelf import check, Problem

PERIOD = 30 * 60
RETRY = 5 * 60
KEY = re.compile(r"[0-9a-f]{24}")
STAMP = re.compile(r"[0-9a-f]{32}")
NUMBER = re.compile(r"[1-9][0-9]{0,19}")
QUEUE_LIMIT = 500
FOLLOW_LIMIT = 50


def install(conn):
    conn.executescript("""
        CREATE TABLE IF NOT EXISTS playlist_follows(
            playlist TEXT PRIMARY KEY,
            receiver TEXT NOT NULL REFERENCES clients(id) ON DELETE CASCADE,
            scope TEXT NOT NULL, revision TEXT NOT NULL, paused INTEGER NOT NULL DEFAULT 0,
            baseline INTEGER NOT NULL, checked INTEGER NOT NULL, success INTEGER NOT NULL,
            due INTEGER NOT NULL, added INTEGER NOT NULL DEFAULT 0, skipped INTEGER NOT NULL DEFAULT 0,
            pending INTEGER NOT NULL DEFAULT 0, issue TEXT NOT NULL DEFAULT '');
        CREATE TABLE IF NOT EXISTS playlist_known(
            playlist TEXT NOT NULL REFERENCES playlist_follows(playlist) ON DELETE CASCADE,
            track TEXT NOT NULL, disposition TEXT NOT NULL DEFAULT 'seen',
            PRIMARY KEY(playlist,track)) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS playlist_mirrors(
            playlist TEXT PRIMARY KEY REFERENCES playlist_follows(playlist) ON DELETE CASCADE,
            preparing INTEGER NOT NULL DEFAULT 1, awaiting INTEGER NOT NULL DEFAULT 0,
            review INTEGER NOT NULL DEFAULT 0);
        CREATE TABLE IF NOT EXISTS playlist_auto_jobs(
            job TEXT PRIMARY KEY REFERENCES jobs(id) ON DELETE CASCADE,
            revoked INTEGER NOT NULL DEFAULT 0);
        CREATE TABLE IF NOT EXISTS playlist_mirror_jobs(
            job TEXT PRIMARY KEY REFERENCES playlist_auto_jobs(job) ON DELETE CASCADE);
        -- A completed inventory unblocks every interested playlist. The next
        -- authenticated claim still checks the account, pause and receiver.
        CREATE TRIGGER IF NOT EXISTS playlist_scan_ready AFTER UPDATE OF active ON nas_progress
        WHEN NEW.state='idle' AND NEW.active<>'' AND NOT NEW.skipped AND NOT NEW.truncated
        BEGIN
            UPDATE playlist_follows SET due=0 WHERE playlist IN
                (SELECT playlist FROM playlist_mirrors WHERE awaiting=1);
        END;
        -- A receiver may already be writing a file when authorization changes.
        -- Accept its receipt, but never automatically re-lease an expired task
        -- from the old account. Retrying a failed task is a new manual choice.
        CREATE TRIGGER IF NOT EXISTS playlist_end_lease AFTER UPDATE OF state ON jobs
        WHEN OLD.state='working' AND NEW.state<>'working'
              AND EXISTS(SELECT 1 FROM playlist_auto_jobs WHERE job=NEW.id)
        BEGIN
            UPDATE jobs SET state='failed',detail='revoked' WHERE id=NEW.id AND NEW.state='waiting'
                AND EXISTS(SELECT 1 FROM playlist_auto_jobs WHERE job=NEW.id AND revoked=1);
            DELETE FROM playlist_auto_jobs WHERE job=NEW.id AND (NEW.state<>'waiting' OR revoked=1);
        END;
        -- Unpairing a NAS fails even unclaimed jobs. Retrying one manually
        -- creates new consent, independent of the previous account.
        CREATE TRIGGER IF NOT EXISTS playlist_manual_retry AFTER UPDATE OF state ON jobs
        WHEN OLD.state='failed' AND NEW.state='waiting'
        BEGIN
            DELETE FROM playlist_auto_jobs WHERE job=NEW.id;
        END;
    """)
    if "disposition" not in {r[1] for r in conn.execute("PRAGMA table_info(playlist_known)")}:
        conn.execute("ALTER TABLE playlist_known ADD COLUMN disposition TEXT NOT NULL DEFAULT 'seen'")
    backup.install(conn)
    # A cancellation can arrive during an inventory, before the first complete
    # comparison or while the same track is deferred in another mirrored list.
    # Keep cancellations only for the lifetime of the affected subscriptions.
    conn.execute("""CREATE TRIGGER IF NOT EXISTS playlist_cancelled AFTER DELETE ON jobs
        WHEN OLD.state IN ('waiting','failed')
        BEGIN
            UPDATE playlist_known SET disposition='cancelled' WHERE track=OLD.track
                AND playlist IN (SELECT playlist FROM playlist_follows);
            UPDATE playlist_follows SET pending=MAX(0,pending-1) WHERE playlist IN
                (SELECT playlist FROM playlist_repairs JOIN playlist_mirrors USING(playlist)
                 WHERE track=OLD.track);
            DELETE FROM playlist_repairs WHERE track=OLD.track AND playlist IN
                (SELECT playlist FROM playlist_mirrors);
        END""")


def invalidate(conn):
    """Called by the account writer under session_lock in its own write transaction."""
    # Only pending jobs created *by this feature* belong to the old consent.
    conn.execute("DELETE FROM jobs WHERE state='waiting' AND id IN (SELECT job FROM playlist_auto_jobs)")
    conn.execute("UPDATE playlist_auto_jobs SET revoked=1")
    conn.execute("DELETE FROM playlist_follows")
    _cancel_unused_scan(conn)


def _cancel_unused_scan(c):
    # Never cancel a scan started manually or shared by another active list.
    if c.execute("SELECT 1 FROM nas_progress WHERE ticket<>'' AND ticket="
                 "(SELECT value FROM options WHERE k='nas_mirror_scan') AND NOT EXISTS "
                 "(SELECT 1 FROM playlist_mirrors JOIN playlist_follows USING(playlist) "
                 "WHERE awaiting=1 AND paused=0)").fetchone():
        music_shelf.abort(c)


def _snapshot(owner, key):
    # The key must still be present in the active account, not just in Litz's
    # search cache or in an old browser window. Never accept a caller-supplied ID.
    cards = owner.engine.query("user_playlists", {"sources": ["netease"]})
    card = next((item for item in cards if item["key"] == key and item["kind"] == "playlist"
                 and item["source"] == "netease" and NUMBER.fullmatch(item["id"])), None)
    check(card, 409, "account")
    total = card["duration"]  # the catalog stores track_count here for playlists
    # The pinned web adapter omits track_count when it cannot tell us a positive
    # count. Treat that as unknown, never as a successful empty initial snapshot.
    check(total > 0, 409, "incomplete")
    check(total <= owner.personal.MAX, 413, "playlist_size")
    rows = owner.engine.query("playlist", {"source": "netease", "id": card["id"]})
    check(len(rows) == total and all(t["source"] == "netease" and t["kind"] == "song"
          and NUMBER.fullmatch(t["id"]) and KEY.fullmatch(t["key"]) for t in rows), 409, "incomplete")
    return {t["key"]: t for t in rows}


def _revision(key, scope, receiver, row, epoch):
    state = [key, scope, receiver, row["revision"] if row else "", epoch]
    return hashlib.sha256(json.dumps(state).encode()).hexdigest()[:32]


def _view(key, scope, receiver, row, paused, epoch):
    if not scope:
        return {"state": "authorize"}
    if not receiver:
        return {"state": "pair"}
    result = dict(state="off", revision=_revision(key, scope, receiver, row, epoch),
                  queuePaused=paused, selective=bool(STAMP.fullmatch(scope)),
                  mirroring=False, preparing=False, review=0)
    if row and row["scope"] == scope and row["receiver"] == receiver:
        result.update(state="paused" if row["paused"] else "active")
        if row["preparing"] is not None:
            result.update(mirroring=True, preparing=bool(row["preparing"]), review=row["review"])
        for field in ("checked", "success", "baseline", "added", "skipped", "pending", "issue"):
            result[field] = row[field]
    return result


def _record(c, key):
    return c.execute("SELECT f.*,m.preparing,m.awaiting,m.review FROM playlist_follows f "
                     "LEFT JOIN playlist_mirrors m USING(playlist) WHERE f.playlist=?", (key,)).fetchone()


def _record_seen(c, key, tracks):
    c.executemany("INSERT OR IGNORE INTO playlist_known(playlist,track) VALUES(?,?)", ((key, t) for t in tracks))


def _known(c, key):
    return {r[0] for r in c.execute("SELECT track FROM playlist_known WHERE playlist=?", (key,))}


def _enqueue(c, key, tracks, now):
    """Use the same stable keys, lease table and active limit as manual queueing."""
    known = _known(c, key)
    delta = [t for t in tracks if t not in known]
    if not delta:
        return 0, 0, 0
    found, ambiguous = backup.matches(c, tracks)
    room = QUEUE_LIMIT - c.execute("SELECT COUNT(*) FROM jobs WHERE state IN ('waiting','working')").fetchone()[0]
    added = 0
    accepted = []
    for uid in delta:
        song = tracks[uid]
        if c.execute("SELECT 1 FROM jobs WHERE track=?", (uid,)).fetchone() or uid in found or uid in ambiguous:
            accepted.append(uid)
            continue
        if room <= added:
            # Do not advance the watermark for overflow. On retry only songs
            # still present in the selected playlist are eligible.
            continue
        backup.insert(c, song, now)
        accepted.append(uid)
        added += 1
    _record_seen(c, key, accepted)
    return added, len(accepted) - added, len(delta) - len(accepted)


def _mirror(c, key, tracks, scope, status, now, op):
    # These candidates were never counted as seen. Drop them before comparing
    # the current snapshot, retaining any explicit cancellation during the scan.
    c.execute("DELETE FROM playlist_known WHERE playlist=? AND disposition='awaiting'", (key,))
    delta = tracks.keys() - _known(c, key)
    approved = dict(c.execute("SELECT track,mirror FROM playlist_repairs WHERE playlist=?", (key,)))
    # A removal during overflow withdraws the outstanding request immediately,
    # even when the current inventory cannot be used for new work.
    c.executemany("DELETE FROM playlist_repairs WHERE playlist=? AND track=?",
                  ((key, uid) for uid in approved.keys() - tracks.keys()))
    deferred = approved.keys() & tracks.keys()
    scan = status["catalog"]
    usable = scan["usable"] and scan["capable"] and scan["online"]
    ready = nas_delivery.mirror_audio(c, now)
    if not delta and not status["preparing"]:
        # Don't request another inventory just to wait for delivery. When we
        # have one, still discard entries already queued by another playlist.
        can_drain = ready or any(not approved[uid] for uid in deferred)
        if deferred and not usable and can_drain:
            active = c.execute("SELECT COUNT(*) FROM jobs WHERE state IN ('waiting','working')").fetchone()[0]
            can_drain = active < QUEUE_LIMIT
        if not deferred or (not usable and not can_drain):
            c.execute("UPDATE playlist_mirrors SET awaiting=0 WHERE playlist=?", (key,))
            _cancel_unused_scan(c)
            return 0, 0, len(deferred), now + (RETRY if deferred else PERIOD)
    if not usable:
        # Keep the watermark untouched. An authenticated receiver, not a phone
        # refresh, will wake us after the scan and fetch a fresh playlist.
        c.executemany("INSERT INTO playlist_known(playlist,track,disposition) VALUES(?,?,'awaiting')",
                      ((key, uid) for uid in delta))
        c.execute("UPDATE playlist_mirrors SET awaiting=1 WHERE playlist=?", (key,))
        due = now + RETRY
        if not scan["capable"] or not scan["online"]:
            if op == "mirror":
                due = 0
        elif scan["state"] not in ("pending", "scanning"):
            if (scan["skipped"] or scan["truncated"]) and op == "poll" and now < scan["updated"] + PERIOD:
                due = scan["updated"] + PERIOD
            else:
                music_shelf.request_scan(c, now, mirror=True)
        return 0, 0, len(deferred), due
    added, skipped, left, review = backup.mirror(c, key, tracks, scope, status, delta, now, QUEUE_LIMIT,
                                                mirror_ready=ready)
    _record_seen(c, key, delta)
    c.execute("UPDATE playlist_mirrors SET preparing=0,awaiting=0,review=? WHERE playlist=?", (review, key))
    return added, skipped, left, now + (RETRY if left else PERIOD)


class Follows:
    def __init__(self, owner):
        self.owner = owner
        self.fetching = threading.Lock()
        self.next_wake = 0
        self.audio_ready = False

    @contextmanager
    def _state(self, key, authorize=None):
        # The account writer also locks the session before opening SQLite.
        # Never invert the order, including on NAS claim.
        account = self.owner.personal
        lock = getattr(account, "session_lock", None)
        provider = getattr(account, "account_scope", None)
        with lock if lock is not None else nullcontext():
            scope = provider(self.owner) if lock is not None and callable(provider) else ""
            # A failed credential trial can roll back to the very same account.
            # Discard responses fetched while any trial was in flight.
            epoch = getattr(account, "follow_epoch", "")
            # A desktop write additionally pins one device under its grant
            # lock through commit. Release both locks before provider I/O.
            with (authorize() if authorize else nullcontext()) as verify, self.owner.connect() as c:
                c.execute("BEGIN IMMEDIATE")
                nas = c.execute("SELECT id FROM clients WHERE kind='nas' AND token IS NOT NULL").fetchone()
                receiver = nas[0] if nas else ""
                if verify is not None:
                    verify(c, scope, receiver)
                paused = self.owner.paused(c)
                # Older installations may have a scope without a linked account.
                # Background delivery requires the actual binding.
                bound = bool(c.execute(
                    "SELECT 1 FROM options WHERE k='netease_scope' AND value=? "
                    "AND EXISTS (SELECT 1 FROM options WHERE k='netease_bound' AND value='1') "
                    "AND NOT EXISTS (SELECT 1 FROM options WHERE k='netease_changing')", (scope,)
                ).fetchone())

                def view():
                    row = _record(c, key)
                    generation = epoch
                    if not row:
                        nonce = c.execute("SELECT value FROM options WHERE k='nas_follow_nonce'").fetchone()
                        if nonce:
                            generation = (epoch, nonce[0])
                    result = _view(key, scope, receiver, row, paused, generation)
                    if "revision" in result:
                        result["mirrorSupported"] = authorize is None and result["selective"]
                        result["mirrorBound"] = bound
                        result["catalog"] = backup.catalog(c, int(time.time()))
                    return result

                yield c, scope, receiver, view

    def phone(self, data, *, authorize=None):
        key, op = data.get("key"), data.get("op")
        check(isinstance(key, str) and KEY.fullmatch(key))
        check(op in ("state", "start", "mirror", "check", "pause", "resume", "stop", "scan",
                     "inspect", "repair", "repair_selected"))
        check(op != "mirror" or authorize is None, 403)
        fields = {"key", "op"}
        if op != "state":
            fields.add("revision")
        # The large response is opt-in. Old phones cap ordinary follow
        # responses at 512 KiB and must never receive the complete item list.
        selective = op == "repair_selected" or (op == "inspect" and data.get("selective") is True)
        if selective or op == "mirror":
            fields.add("scope")
            check(isinstance(data.get("scope"), str) and STAMP.fullmatch(data["scope"]))
            if op == "inspect":
                fields.add("selective")
        if op in ("repair", "repair_selected"):
            fields.add("proof")
            check(isinstance(data.get("proof"), str) and STAMP.fullmatch(data["proof"]))
        if op == "repair_selected":
            fields.add("keys")
            keys = data.get("keys")
            check(isinstance(keys, list) and 1 <= len(keys) <= 100
                  and all(isinstance(uid, str) and KEY.fullmatch(uid) for uid in keys)
                  and len(set(keys)) == len(keys))
        check(set(data) == fields)
        with self._state(key, authorize) as (c, scope, _, view):
            status = view()
            if op == "state":
                return status
            check("scope" not in fields or data["scope"] == scope, 409, "follow_changed")
            check(status.get("revision") and data["revision"] == status["revision"], 409, "follow_changed")
            state = status["state"]
            if op == "scan":
                music_shelf.request_scan(c, int(time.time()))
                return view()
            if op == "stop":
                check(state in ("active", "paused"), 409, "follow_changed")
                c.execute("DELETE FROM playlist_follows WHERE playlist=?", (key,))
                _cancel_unused_scan(c)
                # A late retry of the original off -> mirror request cannot
                # revive a stopped subscription. Do not retain its playlist ID.
                c.execute("INSERT OR REPLACE INTO options VALUES('nas_follow_nonce',?)", (secrets.token_hex(16),))
                return view()
            if op in ("pause", "resume"):
                check(state == ("active" if op == "pause" else "paused"), 409, "follow_changed")
                c.execute("UPDATE playlist_follows SET revision=?,paused=?,due=0 WHERE playlist=?",
                          (secrets.token_hex(16), op == "pause", key))
                if op == "pause":
                    _cancel_unused_scan(c)
                return view()
            if op == "mirror":
                check(status["mirrorSupported"] and not status["mirroring"] and state in ("off", "active", "paused"),
                      409, "follow_changed")
                check(status["mirrorBound"], 409, "account")
            elif op in ("repair", "repair_selected"):
                check(state in ("off", "active") and status["catalog"]["usable"], 409, "backup_changed")
            elif op != "inspect":
                check(state == ("off" if op == "start" else "active"), 409, "follow_changed")
            check(op == "inspect" or not status["queuePaused"], 409, "follow_paused")
        check(self.fetching.acquire(False), 409, "follow_busy")
        try:
            return self._read(key, data["revision"], op, data.get("proof"), authorize=authorize,
                              selective=selective, keys=data.get("keys"))
        finally:
            self.fetching.release()

    def _read(self, key, revision, op="poll", proof=None, *, authorize=None, selective=False, keys=None):
        # Provider I/O must not block the NAS claim transaction, a pause, or
        # account revocation. Re-read both identities before committing anything.
        issue = ""
        try:
            tracks = _snapshot(self.owner, key)
        except Problem as error:
            issue = error.code if error.code in ("playlist_size", "incomplete", "account") else "unavailable"
        except (OSError, ValueError, KeyError, TypeError, RuntimeError, HTTPException):
            issue = "unavailable"
        now = int(time.time())
        with self._state(key, authorize) as (c, scope, receiver, view):
            status = view()
            check(status.get("revision") == revision, 409, "follow_changed")
            if op == "inspect":
                if issue:
                    return dict(status, issue=issue)
                audit, _ = backup.inspect(c, key, tracks, scope, status, selective=selective)
                return dict(status, issue="", audit=audit)
            check(not status["queuePaused"], 409, "follow_paused")
            if op == "mirror" or (status["mirroring"] and op != "repair_selected"):
                check(status["mirrorBound"], 409, "account")
            if op == "repair_selected":
                if issue:
                    return dict(status, issue=issue, added=0)
                backup.repair_selected(c, key, tracks, scope, status, proof, keys, now, QUEUE_LIMIT)
                audit, _ = backup.inspect(c, key, tracks, scope, status, selective=True)
                return dict(status, issue="", added=len(keys), audit=audit)
            if op == "mirror" and issue:
                return dict(status, issue=issue)
            if op in ("start", "mirror", "repair") and status["state"] == "off":
                if issue:
                    return dict(status, issue=issue)
                c.execute("DELETE FROM playlist_follows WHERE playlist=?", (key,))
                check(c.execute("SELECT count(*) FROM playlist_follows").fetchone()[0] < FOLLOW_LIMIT,
                      409, "follow_limit")
                c.execute("INSERT INTO playlist_follows(playlist,receiver,scope,revision,baseline,checked,success,due)"
                          " VALUES(?,?,?,?,?,?,?,?)",
                          (key, receiver, scope, secrets.token_hex(16), len(tracks), now, now, now + PERIOD))
                if op != "mirror":
                    _record_seen(c, key, tracks)
            if op == "mirror":
                if status["state"] != "off":
                    # The old baseline is not evidence of NAS files. Preserve
                    # cancellations, prior absences and confirmed manual overflow.
                    c.executemany("DELETE FROM playlist_known WHERE playlist=? AND track=? AND disposition='seen'",
                                  ((key, uid) for uid in tracks))
                    c.execute("UPDATE playlist_follows SET revision=?,paused=0,baseline=? WHERE playlist=?",
                              (secrets.token_hex(16), len(tracks), key))
                c.execute("INSERT INTO playlist_mirrors(playlist) VALUES(?)", (key,))
                status = view()
            if issue:
                c.execute("UPDATE playlist_follows SET checked=?,due=?,issue=? WHERE playlist=?",
                          (now, now + RETRY, issue, key))
            elif op != "start":
                if op == "repair":
                    backup.confirm(c, key, tracks, scope, status, proof)
                    # No other current item can enter through the incremental path
                    # during a repair. Future additions are handled normally.
                    _record_seen(c, key, tracks)
                    c.execute("UPDATE playlist_follows SET revision=? WHERE playlist=?",
                              (secrets.token_hex(16), key))
                if status["mirroring"]:
                    added, skipped, pending, due = _mirror(c, key, tracks, scope, status, now, op)
                else:
                    filled, left = backup.drain(c, key, tracks, now, QUEUE_LIMIT)
                    added, skipped, pending = _enqueue(c, key, tracks, now)
                    pending += left
                    added += filled
                    due = now + (RETRY if pending else PERIOD)
                c.execute("UPDATE playlist_follows SET checked=?,success=?,due=?,added=?,skipped=?,"
                          "pending=?,issue='' WHERE playlist=?",
                          (now, now, due, added, skipped, pending, key))
            result = view()
            if not issue and op != "poll":
                result["audit"], _ = backup.inspect(c, key, tracks, scope, result)
            return result

    def wake(self, c, now):
        # Called only after NAS authentication. Use the existing receiver
        # heartbeat, no extra process, timer or phone-side background job.
        ready = nas_delivery.mirror_audio(c, now)
        if ready and not self.audio_ready:
            # Wake all affected lists on recovery or restart. The regular
            # poll still rechecks identity, inventory, membership and room.
            c.execute("UPDATE playlist_follows SET due=0 WHERE paused=0 AND playlist IN "
                      "(SELECT playlist FROM playlist_repairs WHERE mirror=1)")
        self.audio_ready = ready
        if time.monotonic() < self.next_wake:
            return
        row = c.execute("SELECT playlist FROM playlist_follows WHERE paused=0 AND due<=? "
                        "ORDER BY due,rowid LIMIT 1", (now,)).fetchone()
        if not row or not self.fetching.acquire(False):
            return
        self.next_wake = time.monotonic() + 30
        try:
            threading.Thread(target=self._poll, args=(row[0],), daemon=True).start()
        except RuntimeError:
            self.fetching.release()

    def _poll(self, key):
        try:
            with self._state(key) as (c, _, _, view):
                status = view()
                if status["state"] == "authorize" or (status.get("mirroring") and not status["mirrorBound"]):
                    # An interrupted credential trial can restore this very
                    # account. Wait without turning a temporary fence into a pause.
                    c.execute("UPDATE playlist_follows SET due=? WHERE playlist=?", (int(time.time()) + RETRY, key))
                    return
                if status["state"] != "active":
                    # An old generation cannot resume without a fresh opt-in.
                    c.execute("UPDATE playlist_follows SET paused=1 WHERE playlist=?", (key,))
                    _cancel_unused_scan(c)
                    return
                row = _record(c, key)
                if status["queuePaused"] or row["due"] > time.time():
                    return
                if row["awaiting"] and (not status["catalog"]["capable"]
                                        or status["catalog"]["state"] in ("pending", "scanning")):
                    c.execute("UPDATE playlist_follows SET due=? WHERE playlist=?", (int(time.time()) + RETRY, key))
                    return
            self._read(key, status["revision"])
        except (Problem, sqlite3.Error, OSError):
            # Paused/removed during a read, or the database is momentarily
            # busy. A rolled-back delta remains eligible at the next wake.
            return
        finally:
            self.fetching.release()
