"""Optional NetEase downloads for a paired NAS. No song requests or URLs on the wire."""
from contextlib import ExitStack
import hashlib
from http.client import HTTPConnection, HTTPSConnection, HTTPException
import json
import os
import re
import sqlite3
import threading
import time
from urllib.parse import urlencode, urlsplit

import music_quality
from music_shelf import Problem, check

LIMIT = 24 << 20
MEDIA = "application/vnd.litz.audio.v1"
_GATE = threading.BoundedSemaphore(1)
_NO_AUDIO = "account_audio_unavailable"
_COMPANION_STATES = ("saved", "exists", "missing", "failed")


def companion_states(data, ok):
    if "lyrics" not in data and "cover" not in data:
        return "", ""
    lyrics, cover = data.get("lyrics"), data.get("cover")
    check(ok and lyrics in _COMPANION_STATES and cover in _COMPANION_STATES)
    return lyrics, cover


def _mirrors_installed(c):
    return c.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='playlist_mirror_jobs'").fetchone()


def _mirror_job(c, job):
    # The delivery module also runs with the older, incremental-only playlist service.
    return bool(job and _mirrors_installed(c) and c.execute(
        "SELECT 1 FROM playlist_mirror_jobs WHERE job=?", (job,)).fetchone())


def ensure(c):
    """Bind a new job once, across manual queues, playlist sync and retries.

    No migration guesses for old jobs. Cancelling deletes the binding through
    the same foreign-key cascade used by job_receipts.
    """
    if "account_only" not in {r[1] for r in c.execute("PRAGMA table_info(jobs)")}:
        c.execute("ALTER TABLE jobs ADD COLUMN account_only INTEGER NOT NULL DEFAULT 0")
    c.executescript("""
        CREATE TABLE IF NOT EXISTS nas_job_origin(
            job TEXT PRIMARY KEY REFERENCES jobs(id) ON DELETE CASCADE, scope TEXT NOT NULL);
        CREATE TRIGGER IF NOT EXISTS capture_nas_job_origin AFTER INSERT ON jobs
        WHEN EXISTS (SELECT 1 FROM options WHERE k='netease_bound' AND value='1')
            AND NOT EXISTS (SELECT 1 FROM options WHERE k='netease_changing')
        BEGIN
            INSERT INTO nas_job_origin(job,scope)
            SELECT NEW.id,value FROM options WHERE k='netease_scope' AND value!='';
        END;
    """)
    if _mirrors_installed(c):
        # A failed job may be retried manually after the automatic association
        # has ended. That changes the tier policy, never the required transport.
        c.executescript("""
            CREATE TRIGGER IF NOT EXISTS require_mirror_audio AFTER INSERT ON playlist_mirror_jobs
            BEGIN
                UPDATE jobs SET account_only=1 WHERE id=NEW.job;
            END;
            UPDATE jobs SET account_only=1 WHERE account_only=0 AND id IN (SELECT job FROM playlist_mirror_jobs);
        """)


def _enabled():
    return os.getenv("LITZ_NAS_ACCOUNT_AUDIO") == "1"


def _scope(c):
    flags = dict(c.execute("SELECT k,value FROM options WHERE k IN "
                           "('netease_changing', 'netease_bound', 'netease_scope')"))
    if 'netease_changing' in flags:
        return None
    if flags.get('netease_bound', '0') == '0':
        return ""
    if flags.get('netease_bound') == '1':
        return flags.get('netease_scope') or None
    return None


def _receiver_ready(capabilities):
    formats, size = capabilities.get("formats"), capabilities.get("max_bytes")
    return (capabilities.get("audio") == "v1" and isinstance(formats, list) and "mp3" in formats
            and all(isinstance(fmt, str) for fmt in formats) and type(size) is int
            and music_quality.max_duration("standard", min(size, LIMIT)) > 0)


def remember_receiver(c, receiver, capabilities):
    # A heartbeat without these declarations supersedes the previous one,
    # including when the claim returns a scan or no work.
    capable = _receiver_ready(capabilities)
    c.execute("INSERT OR REPLACE INTO options VALUES('nas_mirror_receiver',?)",
              (receiver if capable else "",))
    return capable and _enabled() and bool(_scope(c))


def mirror_audio(c, now):
    return bool(_enabled() and _scope(c) and c.execute(
        "SELECT 1 FROM clients WHERE kind='nas' AND token IS NOT NULL AND seen BETWEEN ? AND ? "
        "AND id=(SELECT value FROM options WHERE k='nas_mirror_receiver')", (now - 360, now)).fetchone())


def _proof(token_hash, job, lease, key, scope, mirror=False):
    fields = [token_hash, job, lease, key, scope]
    if mirror:
        fields.append("mirror")
    return hashlib.sha256(json.dumps(fields).encode()).hexdigest()


def offer(c, token_hash, capabilities, claim):
    """Called with the claim write lock. No account lock or network while holding SQLite."""
    job = claim.get("job")
    row = c.execute("SELECT quality,account_only FROM jobs WHERE id=?", (job,)).fetchone() if job else None
    mirror = _mirror_job(c, job)
    controlled = mirror or bool(row and row[1])
    if (not _enabled() or capabilities.get("audio") != "v1"
            or claim["track"]["source"] != "netease" or (controlled and not _receiver_ready(capabilities))):
        return dict(claim, audio="unavailable") if controlled else claim
    scope = _scope(c)
    if scope is None:
        return dict(claim, audio="unavailable")
    origin = c.execute("SELECT scope FROM nas_job_origin WHERE job=?", (claim["job"],)).fetchone()
    if scope == "" and not origin and not controlled:  # Legacy, no authorization linked from the phone.
        return claim
    if not origin or origin[0] != scope:
        return dict(claim, audio="unavailable")
    # Only one active NAS job is allowed. Pin this offer to the lease and the
    # current authorization, including across a restart. Never send the scope.
    key = claim["track"]["key"]
    value = _proof(token_hash, claim["job"], claim["lease"], key, scope, mirror)
    c.execute("INSERT OR REPLACE INTO options VALUES('nas_audio_offer',?)", (value,))
    formats = music_quality.normalize_formats(
        capabilities.get("formats") if isinstance(capabilities, dict) else None)
    max_bytes = music_quality.normalize_max_bytes(
        capabilities.get("max_bytes") if isinstance(capabilities, dict) else None)
    c.execute("INSERT OR REPLACE INTO options VALUES('nas_quality',?)",
              (json.dumps({"formats": list(formats), "maxBytes": max_bytes}),))
    quality = (row[0] if row else "") or music_quality.AUTO
    return dict(claim, audio="v1", quality=quality)


def receiver_capabilities(c, *, required=False):
    row = c.execute("SELECT value FROM options WHERE k='nas_quality'").fetchone()
    if row:
        try:
            data = json.loads(row[0], object_pairs_hook=unique_fields)
            check(isinstance(data, dict) and set(data) == {"formats", "maxBytes"}, 503)
            formats = data["formats"]
            check(isinstance(formats, list) and formats and
                  all(isinstance(f, str) and f in music_quality.RECEIVER_FORMATS for f in formats), 503)
            max_bytes = data["maxBytes"]
            check(type(max_bytes) is int and
                  music_quality.MIN_BYTES <= max_bytes <= music_quality.DEFAULT_MAX_BYTES, 503)
            return {"formats": list(music_quality.normalize_formats(formats)),
                    "maxBytes": max_bytes}
        except (ValueError, TypeError, Problem, RecursionError):
            pass
    check(not required, 409, "quality_receiver")
    return {"formats": ["mp3"], "maxBytes": music_quality.DEFAULT_MAX_BYTES}


def probe_settings(origin):
    host, port = _origin(origin)
    conn = HTTPConnection(host, port, timeout=4)
    try:
        conn.request("GET", "/music/settings",
                     headers={"Accept": "application/json"})
        with conn.getresponse() as reply:
            check(reply.status == 200, 503, "quality_unsupported")
            raw = reply.read(65537)
            check(len(raw) <= 65536, 503, "quality_unsupported")
            payload = json.loads(raw, object_pairs_hook=unique_fields)
    except Problem:
        raise
    except (ValueError, RecursionError, OSError, HTTPException):
        raise Problem(503, "quality_unsupported") from None
    finally:
        conn.close()
    try:
        return music_quality.parse_settings(payload)
    except ValueError:
        raise Problem(503, "quality_unsupported") from None


def unique_fields(pairs):
    obj = dict(pairs)
    if len(pairs) != len(obj):
        raise ValueError()
    return obj


def _fields(body):
    try:
        check(0 < len(body) <= 4096)
        data = json.loads(body, object_pairs_hook=unique_fields)
        check(isinstance(data, dict) and set(data) == {"job", "lease"})
        for key, n in (("job", 24), ("lease", 32)):
            value = data[key]
            check(isinstance(value, str) and len(value) == n and re.fullmatch("[0-9a-f]+", value))
        return data["job"], data["lease"]
    except (ValueError, RecursionError):
        raise Problem(400) from None


def _rights_row(song_id, status=403):
    # The pinned /inspect endpoint does NOT distinguish NetEase previews.
    # Ask the provider only for public, free download rights. No Cookie from the
    # phone, music backend, or NAS; no user-supplied host and no redirects.
    conn = HTTPSConnection("music.163.com", timeout=4)
    try:
        query = urlencode({"ids": "[" + song_id + "]"})
        conn.request("GET", "/api/song/enhance/privilege?" + query,
                     headers={"Accept": "application/json", "Referer": "https://music.163.com/"})
        with conn.getresponse() as reply:
            check(reply.status == 200, 502, _NO_AUDIO)
            raw = reply.read(32769)
            check(len(raw) <= 32768, 502, _NO_AUDIO)
            payload = json.loads(raw, object_pairs_hook=unique_fields)
    except (ValueError, RecursionError, OSError, HTTPException):
        raise Problem(502, _NO_AUDIO) from None
    finally:
        conn.close()
    check(isinstance(payload, dict) and type(payload.get("code")) is int
          and payload["code"] in (0, 200), 502, _NO_AUDIO)
    rows = payload.get("data")
    check(isinstance(rows, list) and len(rows) == 1 and isinstance(rows[0], dict), 502, _NO_AUDIO)
    row = rows[0]
    check(all(type(row.get(k)) is int for k in ("id", "fee", "st", "pl", "dl"))
          and str(row["id"]) == song_id, status, "quality_rights")
    check(row["fee"] == row["st"] == 0, status, "quality_paid")
    check(not row.get("freeTrialInfo") and not row.get("preview_only"), status, "quality_preview")
    return row


def _quality(song_id, duration):
    row = _rights_row(song_id)
    bitrate = min(row["dl"], row["pl"])
    check(bitrate >= 128000, 403, "quality_rights")
    # The upstream tag writer buffers the song. Bound its work before requesting it.
    return "high" if bitrate >= 320000 and duration <= 360 else "standard"


def _mirror_qualities(item, snapshot):
    candidates, reason = music_quality.mirror_tiers(snapshot, item["duration"])
    check(candidates, 409, reason)
    rights = manual_track_rights(item)
    check(rights.get("freeTrialInfo") is None, 409, "quality_preview")
    ceiling = min(rights["dl"], rights["pl"])
    allowed = tuple(q for q in candidates if music_quality.BITRATES[q] <= ceiling)
    check(allowed, 409, "quality_rights")
    return allowed


def _manual_quality(song_id, duration, quality, snapshot):
    check_manual_track({"id": song_id, "source": "netease", "kind": "song",
                        "duration": duration}, quality, snapshot)
    return quality


def check_manual_track(item, quality, snapshot):
    """Validate one concrete song; account settings alone never grant a track tier."""
    check(quality in music_quality.MANUAL, 400, "quality_invalid")
    option = music_quality.option_for(snapshot, quality)
    check(option is not None and option.get("available"), 409,
          music_quality.problem_code(snapshot, quality))
    check(item.get("source") == "netease" and item.get("kind") == "song",
          409, "quality_unavailable")
    problem = music_quality.track_problem(snapshot, quality, item.get("duration"))
    check(not problem, 409, problem)
    row = manual_track_rights(item)
    bitrate = min(row["dl"], row["pl"])
    check(bitrate >= music_quality.BITRATES[quality], 409, "quality_rights")


def manual_track_rights(item):
    song_id = str(item.get("id", ""))
    check(bool(re.fullmatch("[1-9][0-9]{0,18}", song_id)), 409, "quality_unavailable")
    return _rights_row(song_id, 409)


def _origin(origin):
    check(isinstance(origin, str) and re.fullmatch(
        r"http://(?:music-dl:8080|(?:127\.0\.0\.1|\[::1\]|localhost):[0-9]{1,5})/music/",
        origin), 503, _NO_AUDIO)
    url = urlsplit(origin)
    check(url.port, 503, _NO_AUDIO)
    return url.hostname, url.port


def _metadata(item):
    check(item["kind"] == "song" and item["source"] == "netease" and
          re.fullmatch("[1-9][0-9]{0,18}", item["id"]) and
          item["key"] == hashlib.sha256(("song|netease|" + item["id"]).encode()).hexdigest()[:24] and
          type(item["duration"]) is int and 1 <= item["duration"] <= 900, 409, _NO_AUDIO)
    fields = {k: item[k] for k in ("id", "source", "name", "artist", "album")}
    # Only a catalog cover on the provider CDN, never a client URL or extra fields.
    cover = item.get("cover") or ""
    if re.fullmatch(r"https://[a-z0-9-]+\.music\.126\.net/[a-zA-Z0-9_/.,%~=-]{1,310}", cover):
        fields["cover"] = cover
    fields["embed"] = "1"
    return fields


class Delivery:
    """One-shot HTTP body: audio bytes then a binary 32-byte SHA-256 completion marker."""

    def __init__(self, owner, origin, auth, body):
        self.stack = ExitStack()
        self.owner = owner
        self.prefix = b""
        self.quality = music_quality.AUTO
        self.actual_quality = ""
        self.max_bytes = LIMIT
        self.receiver_formats = ["mp3"]
        try:
            check(re.fullmatch("Bearer [0-9a-f]{64}", auth), 401)
            self.user = hashlib.sha256(auth[7:].encode()).hexdigest()
            self.job, self.lease = _fields(body)
            host, port = _origin(origin)
            # One active delivery per gateway process. No open write transaction
            # or account lock during a download.
            check(_GATE.acquire(False), 429, "busy")
            self.stack.callback(_GATE.release)
            self._prepare(host, port)
        except BaseException:
            self.close()
            raise

    def _lease(self, consume=False):
        with self.owner.connect() as c:
            if consume:
                c.execute("BEGIN IMMEDIATE")
            check(c.execute("SELECT 1 FROM clients WHERE kind='nas' AND token=?", (self.user,)).fetchone(), 401)
            row = c.execute(
                "SELECT j.track,t.item,n.scope,j.quality,j.account_only FROM jobs j JOIN tracks t ON j.track=t.id "
                "JOIN nas_job_origin n ON n.job=j.id WHERE j.id=? "
                "AND j.state='working' AND j.lease=? AND j.changed BETWEEN ? AND ?",
                (self.job, self.lease, int(time.time()) - 599, int(time.time()))).fetchone()
            scope = _scope(c)
            check(_enabled() and row and scope and row["scope"] == scope
                  and not self.owner.paused(c), 409, _NO_AUDIO)
            if row["account_only"]:
                check(not c.execute("SELECT 1 FROM playlist_auto_jobs WHERE job=? AND revoked=1",
                                    (self.job,)).fetchone(), 409, _NO_AUDIO)
            if consume:
                self.mirror = _mirror_job(c, self.job)
                value = _proof(self.user, self.job, self.lease, row["track"], scope, self.mirror)
                check(c.execute("DELETE FROM options WHERE k='nas_audio_offer' AND value=?",
                                (value,)).rowcount == 1, 409, _NO_AUDIO)
                self.scope = scope
                receiver = receiver_capabilities(c, required=bool(row["account_only"]))
                self.receiver_formats = receiver["formats"]
                self.max_bytes = min(LIMIT, receiver["maxBytes"])
                self.quality = row["quality"] or music_quality.AUTO
                if self.quality not in music_quality.VALUES:
                    self.quality = music_quality.AUTO
                item = json.loads(row["item"])
                check(item["key"] == row["track"], 409, _NO_AUDIO)
                return item
            check(scope == self.scope, 409, _NO_AUDIO)
            if self.mirror:
                check(_mirror_job(c, self.job), 409, _NO_AUDIO)
        # A failed trial login can restore both the old credentials and the
        # persisted scope. Its in-memory epoch still changes. Never acquire the
        # session lock from a database transaction, even on a retry.
        check(getattr(self.owner.personal, "follow_epoch", None) == self.epoch, 409, _NO_AUDIO)

    def _prepare(self, host, port):
        end = time.monotonic() + 27
        try:
            item = self._lease(consume=True)
            fields = _metadata(item)
            account = self.owner.personal
            check(hasattr(account, "session_lock") and hasattr(account, "cards")
                  and hasattr(account, "account_scope"), 503, _NO_AUDIO)
            check(account.session_lock.acquire(False), 429, "busy")
            try:
                self.epoch = getattr(account, "follow_epoch", None)
                self._lease()
            finally:
                account.session_lock.release()
            if self.mirror:
                # Keep the queued preference automatic. Re-evaluate every lease
                # against current settings and a fresh public download grant.
                allowed_tiers = _mirror_qualities(item, self.owner.quality_snapshot())
                fields["quality"] = allowed_tiers[0]
            elif self.quality == music_quality.AUTO:
                fields["quality"] = _quality(item["id"], item["duration"])
            else:
                snapshot = self.owner.quality_snapshot()
                fields["quality"] = _manual_quality(item["id"], item["duration"],
                                                    self.quality, snapshot)
            # Check the actual login via the existing read-only playlist route.
            # This worker never logs into the management UI or handles its cookies.
            check(account.cards(self.owner), 403)
            check(self.owner.engine.limit.acquire(False), 429, "busy")
            self.stack.callback(self.owner.engine.limit.release)
            remaining = end - time.monotonic()
            check(remaining > 1, 504, _NO_AUDIO)
            conn = HTTPConnection(host, port, timeout=remaining)
            self.stack.callback(conn.close)
            # Connect before the account lock. Block account changes only while
            # dispatching the request, never while the backend tags the file.
            conn.connect()
            check(account.session_lock.acquire(False), 429, "busy")
            try:
                check(account.account_scope(self.owner) == self.scope, 409, _NO_AUDIO)
                self._lease()
                conn.request("GET", "/music/download?" + urlencode(fields))
            finally:
                account.session_lock.release()
            response = self.stack.enter_context(conn.getresponse())
            self.feed = response
            allowed = set(music_quality.CONTENT_TYPES["mp3"])
            check(response.status == 200 and response.headers.get_content_type() in allowed
                  and response.headers.get_content_disposition() == "attachment"
                  and not response.headers.get("Content-Range") and not response.headers.get("Content-Encoding"),
                  502, _NO_AUDIO)
            self.headers = [("Content-Type", MEDIA)]
            self.size = None
            length = response.headers.get_all("Content-Length", [])
            if length:
                check(len(length) == 1 and length[0].isdigit() and
                      not response.headers.get("Transfer-Encoding"), 502, _NO_AUDIO)
                self.size = int(length[0])
                check(1024 <= self.size <= LIMIT, 413, _NO_AUDIO)
                check(self.size <= self.max_bytes, 413, "quality_limit")
                self.headers.append(("Content-Length", str(self.size + 32)))
            else:
                # Large Gin c.Data responses normally use chunked transfer.
                check(response.chunked, 502, _NO_AUDIO)
            self.deadline = time.monotonic() + 180
            self._read_for_inspection()
            if self.mirror:
                check("mp3" in self.receiver_formats, 409, "quality_receiver")
                quality, reason = music_quality.mirror_quality(self.prefix, item["duration"], allowed_tiers)
                check(not reason, 502 if reason == "quality_format" else 409, reason)
                self._lease()
            else:
                actual = music_quality.inspect_audio(self.prefix)
                check(actual is not None, 502, "quality_format")
                check(actual["format"] in self.receiver_formats, 409, "quality_receiver")
                check(actual["format"] == "mp3", 502, "quality_format")
                quality = actual["quality"]
            self.actual_quality = quality
            self._record_actual(quality)
        except (KeyError, TypeError, ValueError, RecursionError, OSError, HTTPException):
            raise Problem(502, _NO_AUDIO) from None

    def _read_for_inspection(self):
        # Mirror grants apply to every frame. Buffer one bounded response in
        # memory under _GATE and validate it before the gateway sends HTTP 200.
        # Legacy deliveries only need a prefix for their quality indication.
        self._lease()
        head = self.feed.read(10)
        check(len(head) == 10, 502, "quality_format")
        peek = music_quality.prefix_size(head)
        check(peek, 502, "quality_format")
        limit = self.size if self.size is not None else self.max_bytes
        want = limit if self.mirror else min(limit, peek)
        self.prefix = bytearray(head)
        next_check = 1 << 20
        while len(self.prefix) < want:
            block = self.feed.read(min(want - len(self.prefix), 65536))
            check(time.monotonic() <= self.deadline, 504, _NO_AUDIO)
            if not block:
                break
            check(len(block) <= want - len(self.prefix), 413, "quality_limit")
            self.prefix.extend(block)
            if len(self.prefix) >= next_check:
                self._lease()
                next_check += 1 << 20
        if self.mirror:
            check(self.size in (None, len(self.prefix)), 502, "quality_format")
            if len(self.prefix) == limit:
                check(not self.feed.read(1), 413, "quality_limit")
            check(time.monotonic() <= self.deadline, 504, _NO_AUDIO)

    def _record_actual(self, actual):
        if not actual:
            return
        with self.owner.connect() as c:
            c.execute("BEGIN IMMEDIATE")
            c.execute("UPDATE jobs SET actual_quality=? WHERE id=? AND state='working' AND lease=?",
                      (actual, self.job, self.lease))

    def __iter__(self):
        checksum = hashlib.sha256()
        sent = 0
        next_check = 0
        try:
            pending = memoryview(self.prefix)
            while True:
                if pending:
                    block, pending = pending[:65536].tobytes(), pending[65536:]
                elif self.mirror:
                    # Never append uninspected bytes from the upstream socket.
                    break
                else:
                    block = self.feed.read(65536)
                if not block:
                    break
                if sent >= next_check:
                    self._lease()
                    next_check = sent + (1 << 20)
                sent += len(block)
                if sent > self.max_bytes or time.monotonic() > self.deadline:
                    return
                checksum.update(block)
                yield block
            if sent >= 1024 and self.size in (None, sent) and time.monotonic() <= self.deadline:
                self._lease()
                yield checksum.digest()
        except (OSError, HTTPException, sqlite3.Error, Problem):
            # Dropping the completion marker makes the receiver discard its .part.
            return
        finally:
            self.close()

    def close(self):
        self.prefix = b""
        self.stack.close()
