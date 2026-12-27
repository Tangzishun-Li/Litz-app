"""Opt-in NetEase playlist deltas for the existing, authenticated NAS queue."""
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
            track TEXT NOT NULL, PRIMARY KEY(playlist,track)) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS playlist_auto_jobs(
            job TEXT PRIMARY KEY REFERENCES jobs(id) ON DELETE CASCADE,
            revoked INTEGER NOT NULL DEFAULT 0);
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
    backup.install(conn)


def invalidate(conn):
    """Called by the account writer under session_lock in its own write transaction."""
    # Only pending jobs created *by this feature* belong to the old consent.
    conn.execute("DELETE FROM jobs WHERE state='waiting' AND id IN (SELECT job FROM playlist_auto_jobs)")
    conn.execute("UPDATE playlist_auto_jobs SET revoked=1")
    conn.execute("DELETE FROM playlist_follows")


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
                  queuePaused=paused, selective=bool(STAMP.fullmatch(scope)))
    if row and row["scope"] == scope and row["receiver"] == receiver:
        result.update(state="paused" if row["paused"] else "active")
        for field in ("checked", "success", "baseline", "added", "skipped", "pending", "issue"):
            result[field] = row[field]
    return result


def _record(c, key):
    return c.execute("SELECT * FROM playlist_follows WHERE playlist=?", (key,)).fetchone()


def _record_seen(c, key, tracks):
    c.executemany("INSERT INTO playlist_known(playlist,track) VALUES(?,?)", ((key, t) for t in tracks))


def _enqueue(c, key, tracks, now):
    """Use the same stable keys, lease table and active limit as manual queueing."""
    known = {r[0] for r in c.execute("SELECT track FROM playlist_known WHERE playlist=?", (key,))}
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


class Follows:
    def __init__(self, owner):
        self.owner = owner
        self.fetching = threading.Lock()
        self.next_wake = 0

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

                def view():
                    result = _view(key, scope, receiver, _record(c, key), paused, epoch)
                    if "revision" in result:
                        result["catalog"] = backup.catalog(c, int(time.time()))
                    return result

                yield c, scope, receiver, view

    def phone(self, data, *, authorize=None):
        key, op = data.get("key"), data.get("op")
        check(isinstance(key, str) and KEY.fullmatch(key))
        check(op in ("state", "start", "check", "pause", "resume", "stop", "scan",
                     "inspect", "repair", "repair_selected"))
        fields = {"key", "op"}
        if op != "state":
            fields.add("revision")
        # The large response is opt-in. Old phones cap ordinary follow
        # responses at 512 KiB and must never receive the complete item list.
        selective = op == "repair_selected" or (op == "inspect" and data.get("selective") is True)
        if selective:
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
            check(not selective or data["scope"] == scope, 409, "follow_changed")
            check(status.get("revision") and data["revision"] == status["revision"], 409, "follow_changed")
            state = status["state"]
            if op == "scan":
                music_shelf.inventory(c, {"op": "scan"})
                return view()
            if op == "stop":
                check(state in ("active", "paused"), 409, "follow_changed")
                c.execute("DELETE FROM playlist_follows WHERE playlist=?", (key,))
                return view()
            if op in ("pause", "resume"):
                check(state == ("active" if op == "pause" else "paused"), 409, "follow_changed")
                c.execute("UPDATE playlist_follows SET revision=?,paused=?,due=0 WHERE playlist=?",
                          (secrets.token_hex(16), op == "pause", key))
                return view()
            if op in ("repair", "repair_selected"):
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
            if op == "repair_selected":
                if issue:
                    return dict(status, issue=issue, added=0)
                backup.repair_selected(c, key, tracks, scope, status, proof, keys, now, QUEUE_LIMIT)
                audit, _ = backup.inspect(c, key, tracks, scope, status, selective=True)
                return dict(status, issue="", added=len(keys), audit=audit)
            if op == "start" or (op == "repair" and status["state"] == "off"):
                if issue:
                    return dict(status, issue=issue)
                c.execute("DELETE FROM playlist_follows WHERE playlist=?", (key,))
                check(c.execute("SELECT count(*) FROM playlist_follows").fetchone()[0] < FOLLOW_LIMIT,
                      409, "follow_limit")
                c.execute("INSERT INTO playlist_follows(playlist,receiver,scope,revision,baseline,checked,success,due)"
                          " VALUES(?,?,?,?,?,?,?,?)",
                          (key, receiver, scope, secrets.token_hex(16), len(tracks), now, now, now + PERIOD))
                _record_seen(c, key, tracks)
            if issue:
                c.execute("UPDATE playlist_follows SET checked=?,due=?,issue=? WHERE playlist=?",
                          (now, now + RETRY, issue, key))
            elif op != "start":
                if op == "repair":
                    backup.confirm(c, key, tracks, scope, status, proof)
                    # No other current item can enter through the incremental path
                    # during a repair. Future additions are handled normally.
                    c.executemany("INSERT OR IGNORE INTO playlist_known(playlist,track) VALUES(?,?)",
                                  ((key, uid) for uid in tracks))
                    c.execute("UPDATE playlist_follows SET revision=? WHERE playlist=?",
                              (secrets.token_hex(16), key))
                filled, left = backup.drain(c, key, tracks, now, QUEUE_LIMIT)
                added, skipped, pending = _enqueue(c, key, tracks, now)
                pending += left
                c.execute("UPDATE playlist_follows SET checked=?,success=?,due=?,added=?,skipped=?,"
                          "pending=?,issue='' WHERE playlist=?",
                          (now, now, now + (RETRY if pending else PERIOD), added + filled, skipped, pending, key))
            result = view()
            if not issue and op != "poll":
                result["audit"], _ = backup.inspect(c, key, tracks, scope, result)
            return result

    def wake(self, c, now):
        # Called only after NAS authentication. Use the existing receiver
        # heartbeat, no extra process, timer or phone-side background job.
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
                if status["state"] != "active":
                    # An old generation cannot resume without a fresh opt-in.
                    c.execute("UPDATE playlist_follows SET paused=1 WHERE playlist=?", (key,))
                    return
                if status["queuePaused"] or _record(c, key)["due"] > time.time():
                    return
            self._read(key, status["revision"])
        except (Problem, sqlite3.Error, OSError):
            # Paused/removed during a read, or the database is momentarily
            # busy. A rolled-back delta remains eligible at the next wake.
            return
        finally:
            self.fetching.release()
