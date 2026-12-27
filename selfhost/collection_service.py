"""Signed phone API + write-only reporters and a narrowly scoped NAS job consumer.
All storage is private to pulse-edge. No caller-supplied files, shell, or URLs.
"""
import base64
import os
import hashlib
import json
import math
import re
import secrets
import sqlite3
import threading
import time
from contextlib import contextmanager
from html.parser import HTMLParser
from urllib.parse import parse_qsl, urlencode, urlsplit
from urllib.request import Request

from sampler import http
import music_shelf
import music_quality
import nas_delivery
import playlist_follow
from music_account import AccountPlaylists
from netease_session import NeteaseSession
from music_shelf import Problem, check
from process_stats import Snapshots

ORIGIN = os.environ.get("LITZ_MUSIC_ENDPOINT","http://music-dl:8080/music/").rstrip("/") + "/"
SOURCES = ("netease", "qq", "kuwo", "kugou", "migu", "bilibili", "qishui", "apple", "spotify")
EXTRA = set(("album_audio_id album_id audio_id bvid cid content_id copyright_id file_hash "
             "format_type hash hq_hash is_vip level netease_level ogg_128_hash ogg_320_hash "
             "only_vip_download privilege quality res_hash resource_type rid song_id songid "
             "songmid songtype sq_hash track_id tsid").split())
COVER_SUFFIXES = ("music.126.net", "qpic.cn", "gtimg.cn", "kugou.com", "kuwo.cn", "mzstatic.com",
                  "migu.cn", "hdslb.com", "scdn.co", "qq.com")


def digest(s):
    return hashlib.sha256(s.encode()).hexdigest()


def decode(body, *, unique=False):
    try:
        data = json.loads(body or b"{}", object_pairs_hook=nas_delivery.unique_fields if unique else None)
        check(isinstance(data, dict))
        return data
    except (TypeError, ValueError, RecursionError):
        raise Problem()


def clean(text, size):
    return " ".join(str(text or "").split())[:size]


def safe_cover(url):
    try:
        parts = urlsplit(url or "")
        if (parts.scheme in ("https", "http") and not parts.username and not parts.password
                and not parts.port and parts.hostname and len(url) < 350 and "\\" not in url
                and any(parts.hostname.endswith("." + s) for s in COVER_SUFFIXES)):
            return "https://" + parts.hostname + parts.path
    except ValueError:
        pass
    return ""


def public_track(item):
    return {k: v for k, v in item.items() if k != "extra"}


def valid_id(value):
    return isinstance(value, str) and bool(re.fullmatch(r"[A-Za-z0-9_=.\-:]{1,128}", value))


class Catalog(HTMLParser):
    """go-music-dl renders cards as HTML. Consume attributes only, never execute JS."""
    def __init__(self, limit=300, ordered=False):
        super().__init__()
        self.items = {}
        self.limit = limit
        self.sequence = [] if ordered else None

    def handle_starttag(self, tag, attrs):
        if len(self.sequence if self.sequence is not None else self.items) >= self.limit:
            return
        a = dict(attrs)
        classes = (a.get("class") or "").split()
        cls = next((v for v in ("song-card", "playlist-card", "toplist-card") if v in classes), "")
        try:
            if tag == "li" and cls == "song-card":
                meta = {k[5:]: v for k, v in attrs if k.startswith("data-")}
                kind = "song"
            elif cls in ("playlist-card", "toplist-card"):
                if cls == "playlist-card":
                    match = re.fullmatch(r"navigateTo\('(.*?)'\)", a.get("onclick", ""))
                    if not match:
                        return
                    url = json.loads('"' + match[1] + '"')
                else:
                    url = a["href"]
                parts = urlsplit(url)
                kind = parts.path.rsplit("/", 1)[-1]
                if kind not in ("playlist", "album", "toplist_songs"):
                    return
                meta = dict(parse_qsl(parts.query, max_num_fields=30))
                if kind == "toplist_songs":
                    meta["id"] = meta.get("toplist_id")
                meta["artist"] = meta.get("creator", "")
                meta["duration"] = meta.get("track_count", 0)
            else:
                return
            sid = meta["id"]
            src = meta["source"]
            if not valid_id(sid) or src not in SOURCES:
                return
            key = digest(kind + "|" + src + "|" + sid)[:24]
            raw = json.loads(meta.get("extra") or "{}") or {}
            extra = {k: str(v) for k, v in raw.items()
                     if k in EXTRA and valid_id(str(v))}
            name = clean(meta.get("name"), 96)
            if not name:
                return
            self.items[key] = dict(key=key, kind=kind, id=sid, source=src, name=name,
                                   album=clean(meta.get("album"), 80), artist=clean(meta.get("artist"), 80),
                                   duration=max(0, min(864000, int(meta.get("duration") or 0))),
                                   cover=safe_cover(meta.get("cover")), extra=extra)
            if self.sequence is not None:
                self.sequence.append(self.items[key])
        except (KeyError, ValueError, AttributeError, TypeError):
            return


class MusicEngine:
    def __init__(self, helper):
        self.helper = helper
        self.lock = threading.Lock()
        self.limit = threading.BoundedSemaphore(3)

    def ready(self):
        try:
            with http.open(ORIGIN + "healthz", timeout=.6) as response:
                return json.loads(response.read(512)).get("app") == "go-music-dl"
        except (ValueError, OSError):
            return False

    def start(self):
        with self.lock:
            if self.ready():
                return
            if not self.helper:
                raise Problem(503, "engine")
            self.helper("music", 9)
            for _ in range(15):
                time.sleep(.18)
                if self.ready():
                    return
        raise Problem(503, "engine")

    def query(self, path, params):
        check(self.limit.acquire(False), 429, "busy")
        try:
            self.start()
            url = ORIGIN + path + "?" + urlencode(params, doseq=True)
            with http.open(url, timeout=14) as r:
                maximum = 16 * 1024 * 1024 if path == "playlist" else 12 * 1024 * 1024
                raw = r.read(maximum + 1)
                check(len(raw) <= maximum, 413, "playlist_size")
            full = path == "playlist" and params.get("source") == "netease"
            catalog = Catalog(3001, ordered=True) if full else Catalog()
            catalog.feed(raw.decode("utf-8", "replace"))
            catalog.close()
            return catalog.sequence if full else list(catalog.items.values())
        finally:
            self.limit.release()


class Library:
    def __init__(self, db, helper=None):
        self.db = str(db)
        self.engine = MusicEngine(helper)
        self.personal = AccountPlaylists()
        self.netease = NeteaseSession()
        self.follows = playlist_follow.Follows(self)
        self.costs = Snapshots()
        with self.connect() as conn:
            conn.executescript("""
                CREATE TABLE IF NOT EXISTS clients(
                  id TEXT PRIMARY KEY, kind TEXT NOT NULL, name TEXT NOT NULL,
                  code TEXT UNIQUE, expiry INTEGER NOT NULL, token TEXT UNIQUE,
                  seen INTEGER DEFAULT 0, sample TEXT);
                CREATE TABLE IF NOT EXISTS tracks(
                  id TEXT PRIMARY KEY, item TEXT NOT NULL, saved INTEGER DEFAULT 0,
                  accessed INTEGER NOT NULL);
                CREATE TABLE IF NOT EXISTS jobs(
                  id TEXT PRIMARY KEY, track TEXT UNIQUE NOT NULL,
                  state TEXT NOT NULL, changed INTEGER NOT NULL, lease TEXT,
                  tries INTEGER DEFAULT 0, detail TEXT DEFAULT '', bytes INTEGER DEFAULT 0,
                  quality TEXT NOT NULL DEFAULT 'auto', actual_quality TEXT NOT NULL DEFAULT '',
                  FOREIGN KEY(track) REFERENCES tracks(id));
                CREATE TABLE IF NOT EXISTS job_receipts(
                  job TEXT PRIMARY KEY REFERENCES jobs(id) ON DELETE CASCADE, proof TEXT NOT NULL);
                CREATE TABLE IF NOT EXISTS options(k TEXT PRIMARY KEY, value TEXT);
                CREATE INDEX IF NOT EXISTS updated ON jobs(changed);
            """)
            music_shelf.install(conn)
            playlist_follow.install(conn)
            columns = {row[1] for row in conn.execute("PRAGMA table_info(jobs)")}
            for name, definition in (
                ("quality", "TEXT NOT NULL DEFAULT 'auto'"),
                ("actual_quality", "TEXT NOT NULL DEFAULT ''"),
                ("companions", "INTEGER NOT NULL DEFAULT 0"),
                ("lyrics_state", "TEXT NOT NULL DEFAULT ''"),
                ("cover_state", "TEXT NOT NULL DEFAULT ''"),
            ):
                if name not in columns:
                    conn.execute(f"ALTER TABLE jobs ADD COLUMN {name} {definition}")
            nas_delivery.ensure(conn)

    @contextmanager
    def connect(self):
        conn = sqlite3.connect(self.db, timeout=3)
        conn.row_factory = sqlite3.Row
        try:
            with conn:
                conn.execute("PRAGMA foreign_keys=ON")
                yield conn
        finally:
            conn.close()

    def nodes(self):
        with self.connect() as c:
            return {r["id"]: dict(name=r["name"], pending=not r["token"], expires=r["expiry"],
                                  sample=json.loads(r["sample"]) if r["sample"] else None)
                    for r in c.execute("SELECT * FROM clients WHERE kind='node' ORDER BY rowid")}

    @staticmethod
    def unlease(c, now):
        c.execute("""UPDATE jobs SET state=CASE WHEN tries>=3 THEN 'failed' ELSE 'waiting' END,
                  detail='timeout', lease=NULL, changed=? WHERE state='working' AND changed<?""",
                  (now, now-600))

    def pair(self, data):
        kind, name = data.get("kind"), clean(data.get("name"), 32)
        check(kind in ("nas", "node") and name)
        key = "n" + secrets.token_hex(8)
        code = base64.b32encode(secrets.token_bytes(12)).decode().rstrip("=")
        until = int(time.time()) + 900
        with self.connect() as c:
            c.execute("BEGIN IMMEDIATE")
            c.execute("DELETE FROM clients WHERE token IS NULL AND expiry<?", (until-900,))
            if kind == "nas":
                check(not c.execute("SELECT 1 FROM clients WHERE kind='nas' AND token IS NOT NULL").fetchone(),
                      409, "already_bound")
                c.execute("DELETE FROM clients WHERE kind='nas' AND token IS NULL")
            check(c.execute("SELECT count(*) FROM clients WHERE kind='node'").fetchone()[0] < 32
                  or kind == "nas", 409, "limit")
            c.execute("INSERT INTO clients(id, kind, name, code, expiry) VALUES(?,?,?,?,?)",
                      (key, kind, name, digest(code), until))
        return dict(id=key, code=code, expires=until)

    def manage(self, action, data):
        key = data.get("id")
        check(valid_id(key))
        with self.connect() as c:
            c.execute("BEGIN IMMEDIATE")
            r = c.execute("SELECT * FROM clients WHERE id=?", (key,)).fetchone()
            check(r, 404, "missing")
            if action == "remove":
                if r["kind"] == "nas":
                    music_shelf.forget_inventory(c)
                    c.execute("DELETE FROM options WHERE k IN ('nas_mirror_receiver','nas_audio_offer','nas_quality')")
                    c.execute("UPDATE jobs SET state='failed',lease=NULL,detail='revoked' WHERE state IN ('working','waiting')")
                c.execute("DELETE FROM clients WHERE id=?", (key,))
            else:
                name = clean(data.get("name"), 32)
                check(name)
                c.execute("UPDATE clients SET name=? WHERE id=?", (name, key))
        return {"ok": True}

    @staticmethod
    def telemetry(data, old, now):
        sample = {}
        for k, high in (("cpu", 100), ("memory", 100), ("disk", 100), ("rx", 1e12), ("tx", 1e12),
                        ("memory_gb", 1e7), ("disk_gb", 1e10), ("cores", 100000), ("uptime", 1e12)):
            val = data.get(k)
            check(type(val) in (int, float) and 0 <= val <= high and math.isfinite(val))
            sample[k] = int(val) if k in ("cores", "uptime") else round(val, 2)
        check(sample["cores"] > 0)
        if data.get("manualProcesses") is True:
            sample["manualProcesses"]=True
        previous = json.loads(old) if old else {}
        # Accept counters only, never client-supplied "today", times or service names.
        # Anchor on the first measurement of this UTC+8 day or a new counter segment.
        rx, tx = data.get("rx_bytes"), data.get("tx_bytes")
        if all(type(n) is int and 0 <= n < 2**63 for n in (rx, tx)):
            stats = {"rxBytes": rx, "txBytes": tx, "since": now}
            prior = previous.get("traffic")
            if (isinstance(prior, dict)
                    and all(type(prior.get(k)) is int and 0 <= prior[k] < 2**63
                            for k in ("since", "rxBytes", "txBytes"))
                    and all(type(prior.get(k, 0)) is int and 0 <= prior.get(k, 0) <= prior[total]
                            for k, total in (("rxToday", "rxBytes"), ("txToday", "txBytes")))
                    and type(previous.get("seen")) is int
                    and 0 < prior["since"] <= previous["seen"] < now
                    and (prior["since"] + 28800) // 86400 == (now + 28800) // 86400
                    and type(previous.get("uptime")) is int
                    and sample["uptime"] >= previous["uptime"]
                    and rx >= prior["rxBytes"] and tx >= prior["txBytes"]):
                stats.update(since=prior["since"],
                             rxToday=prior.get("rxToday", 0) + rx - prior["rxBytes"],
                             txToday=prior.get("txToday", 0) + tx - prior["txBytes"])
            sample["traffic"] = stats
        h = previous.get("history", [])
        sample.update(seen=now, history=(h + [[now, sample["cpu"]]])[-72:])
        return json.dumps(sample)

    def worker(self, path, auth, body):
        """Workers can only report a sample OR lease/acknowledge one NAS job."""
        now = int(time.time())
        with self.connect() as c:
            if path == "/agent/join":
                data = decode(body)
                code = str(data.get("code", "")).upper().replace("-", "")
                kind = data.get("kind")
                check(kind in ("nas", "node") and re.fullmatch("[A-Z2-7]{20}", code), 401)
                token = secrets.token_hex(32)
                changed = c.execute("UPDATE clients SET token=?,code=NULL WHERE code=? AND kind=? "
                                    "AND token IS NULL AND expiry>?", (digest(token), digest(code), kind, now))
                check(changed.rowcount == 1, 401)
                return {"token": token}
            check(re.fullmatch(r"Bearer [0-9a-f]{64}", auth), 401)
            token = digest(auth[7:])
            c.execute("BEGIN IMMEDIATE")
            user = c.execute("SELECT * FROM clients WHERE token=?", (token,)).fetchone()
            check(user, 401)
            data = decode(body, unique=path in ("/agent/claim", "/agent/finish"))
            if path == "/agent/process" and user["kind"] == "node":
                check(user["sample"] and json.loads(user["sample"]).get("manualProcesses"),403)
                check(self.costs.submit(user["id"],data),409)
                return {"ok":True}
            if path == "/agent/report" and user["kind"] == "node":
                check(now-user["seen"] >= 4, 429)
                value = self.telemetry(data, user["sample"], now)
                c.execute("UPDATE clients SET seen=?,sample=? WHERE token=?", (now, value, token))
                ticket=self.costs.ticket(user["id"])
                if ticket and data.get("manualProcesses") is True:
                    return {"ok":True,"processRequest":ticket}
                return {"ok": True}
            check(user["kind"] == "nas" and path in ("/agent/claim", "/agent/finish", "/agent/catalog"), 401)
            c.execute("UPDATE clients SET seen=? WHERE token=?", (now, token))
            if path == "/agent/catalog":
                return music_shelf.upload(c, data, now)
            if path == "/agent/finish":
                size = data.get("bytes", 0)
                check(type(size) is int and 0 <= size <= 1024**3)
                detail = data.get("detail")
                check(detail in ("saved", "exists", "unavailable", "storage", "invalid", "timeout",
                                 "engine", "quality_rights", "quality_paid", "quality_preview",
                                 "quality_limit", "quality_receiver", "quality_format",
                                 "quality_upstream", "quality_unsupported", "quality_unavailable",
                                 "quality_lossless_disabled"))
                check(valid_id(data.get("job")) and valid_id(data.get("lease")))
                ok = detail in ("saved", "exists")
                check(not ok or size > 0)
                fields = [user["id"], data["job"], data["lease"], detail, size]
                lyrics, cover = nas_delivery.companion_states(data, ok)
                if lyrics:
                    # Keep proofs for pre-upgrade and audio-only receipts identical.
                    fields.extend((lyrics, cover))
                proof = digest(json.dumps(fields, separators=(",", ":")))
                receipt = c.execute("SELECT proof FROM job_receipts WHERE job=?", (data["job"],)).fetchone()
                if receipt and secrets.compare_digest(receipt[0], proof):
                    return {"ok": True, "repeated": True}
                change = c.execute("UPDATE jobs SET state=?, detail=?, bytes=?, changed=?, lease=NULL, "
                                   "lyrics_state=?, cover_state=?, companions=0 "
                                   "WHERE id=? AND state='working' AND lease=? AND (companions=1 OR ?='')",
                                   ("done" if ok else "failed", detail, size, now, lyrics, cover,
                                    data["job"], data["lease"], lyrics))
                check(change.rowcount == 1, 409)
                c.execute("INSERT OR REPLACE INTO job_receipts VALUES(?,?)", (data["job"], proof))
                return {"ok": True}
            self.unlease(c, now)
            check("companions" not in data or type(data["companions"]) is bool)
            ready = nas_delivery.remember_receiver(c, user["id"], data)
            # Only an authenticated receiver may wake the background check.
            # The worker never holds this transaction across a provider call.
            if not self.paused(c):
                self.follows.wake(c, now)
            scan = music_shelf.claim(c, user["id"], data.get("catalog") is True, now)
            if scan:
                return scan
            if self.paused(c) or c.execute("SELECT 1 FROM jobs WHERE state='working'").fetchone():
                return {"wait": 60}
            r = c.execute("SELECT j.id,t.item FROM jobs j JOIN tracks t ON t.id=j.track WHERE "
                          "j.state='waiting' AND (NOT EXISTS (SELECT 1 FROM options WHERE k='netease_changing') "
                          "OR NOT EXISTS (SELECT 1 FROM playlist_auto_jobs WHERE job=j.id)) "
                          "AND (j.account_only=0 OR (? AND NOT EXISTS "
                          "(SELECT 1 FROM playlist_auto_jobs WHERE job=j.id AND revoked=1))) "
                          "ORDER BY j.changed,j.rowid LIMIT 1", (ready,)).fetchone()
            if not r:
                return {"wait": 30}
            lease = secrets.token_hex(16)
            companions = data.get("companions") is True
            c.execute("UPDATE jobs SET state='working', lease=?, changed=?, tries=tries+1, "
                      "companions=?, lyrics_state='', cover_state='' WHERE id=?",
                      (lease, now, companions, r["id"]))
            claim = {"job": r["id"], "lease": lease, "track": json.loads(r["item"])}
            if companions:
                claim["companions"] = True
            return nas_delivery.offer(c, token, data, claim)

    @staticmethod
    def paused(c):
        return bool(c.execute("SELECT 1 FROM options WHERE k='paused' AND value='1'").fetchone())

    def track(self, key):
        check(valid_id(key))
        with self.connect() as c:
            r = c.execute("SELECT item FROM tracks WHERE id=?", (key,)).fetchone()
            check(r, 404, "expired")
            return json.loads(r[0])

    def find(self, data):
        if data.get("kind") == "account_playlists":
            return self.personal.request(self, data)
        detail = data.get("key")
        if detail:
            item = self.track(detail)
            path = item["kind"]
            check(path in ("album", "playlist", "toplist_songs"))
            params = {"source": item["source"]}
            if path == "toplist_songs":
                params.update(toplist_id=item["id"], toplist_name=item["name"])
            else:
                params["id"] = item["id"]
        elif data.get("kind") == "charts":
            path, params = "toplists", {}
        else:
            kind = data.get("kind", "song")
            q = clean(data.get("q"), 72)
            src = data.get("source")
            check(kind in ("song", "album", "playlist") and q and not q.lower().startswith("http")
                  and "://" not in q and (src in SOURCES or src == "mix"))
            path = "search"
            params = dict(q=q, type=kind, sources=["netease", "kuwo", "qq"] if src == "mix" else [src])
        # Legacy search has a single, bounded response. The new playlist path
        # uses signed continuation requests without changing old phone clients.
        items = self.engine.query(path, params)
        if path == "playlist" and params.get("source") == "netease":
            items = list({row["key"]: row for row in items}.values())[:300]
        self.remember_tracks(items)
        return {"items": [public_track(i) for i in items]}

    def remember_tracks(self, items):
        now = int(time.time())
        with self.connect() as c:
            c.executemany("INSERT INTO tracks(id,item,accessed) VALUES(?,?,?) ON CONFLICT(id) "
                          "DO UPDATE SET item=excluded.item,accessed=excluded.accessed",
                          [(i["key"], json.dumps(i, ensure_ascii=False), now) for i in items])
            c.execute("DELETE FROM tracks WHERE id IN (SELECT id FROM tracks WHERE saved=0 AND "
                      "id NOT IN (SELECT track FROM jobs) AND id NOT IN (SELECT track FROM song_list_items) "
                      "ORDER BY accessed DESC,rowid DESC LIMIT -1 OFFSET 3000)")

    def quality_snapshot(self):
        with self.connect() as c:
            receiver = nas_delivery.receiver_capabilities(c)
        if not nas_delivery._enabled():
            return music_quality.capabilities(
                upstream=None, error="quality_unsupported",
                receiver_formats=receiver["formats"], receiver_max=receiver["maxBytes"])
        upstream = None
        error = ""
        try:
            upstream = nas_delivery.probe_settings(ORIGIN)
        except Problem:
            error = "quality_unsupported"
        except (OSError, ValueError, TypeError, RecursionError, sqlite3.Error):
            error = "quality_unsupported"
        return music_quality.capabilities(
            upstream=upstream, error=error,
            receiver_formats=receiver["formats"], receiver_max=receiver["maxBytes"])

    def qualities(self, data=None):
        snapshot = self.quality_snapshot()
        keys = []
        if data is not None:
            check(isinstance(data, dict) and set(data) == {"keys"}, 400, "invalid")
            raw = data["keys"]
            check(isinstance(raw, list) and 1 <= len(raw) <= 100 and all(valid_id(i) for i in raw),
                  400, "invalid")
            keys = list(dict.fromkeys(raw))
        if not keys:
            snapshot["scope"] = "account"
            return snapshot
        with self.connect() as c:
            items = []
            for key in keys:
                r = c.execute("SELECT item FROM tracks WHERE id=?", (key,)).fetchone()
                check(r, 404, "expired")
                items.append(json.loads(r[0]))
        snapshot = dict(snapshot, scope="tracks",
                        options=[dict(option) for option in snapshot["options"]])
        rights = {}
        for option in snapshot["options"]:
            value = option["value"]
            if value not in music_quality.MANUAL or not option.get("available"):
                continue
            for item in items:
                if item.get("source") != "netease" or item.get("kind") != "song":
                    option.update(available=False, reason="track_unavailable",
                                  reasonText="仅网易云歌曲支持手动音质选择")
                    break
                problem = music_quality.track_problem(snapshot, value, item.get("duration"))
                if problem:
                    option.update(available=False, reason="track_limit",
                                  reasonText="所选歌曲超过该档位时长上限（最长 " +
                                             str(option.get("maxDuration", 0)) + " 秒）")
                    break
                identity = str(item.get("id"))
                if identity not in rights:
                    try:
                        rights[identity] = ("ok", nas_delivery.manual_track_rights(item))
                    except Problem as error:
                        code = error.code if error.code in (
                            "quality_rights", "quality_paid", "quality_preview") else "quality_upstream"
                        rights[identity] = ("error", code)
                status, detail = rights[identity]
                if status == "error":
                    reason, text = {
                        "quality_rights": ("track_rights", "所选歌曲可用码率不足以使用该档位"),
                        "quality_paid": ("track_paid", "所选歌曲需要付费购买，未绕过限制"),
                        "quality_preview": ("track_preview", "所选歌曲仅提供试听，未下载"),
                        "quality_upstream": ("track_upstream", "暂时无法逐曲核对下载权益，仅可按自动档入库"),
                    }[detail]
                    option.update(available=False, reason=reason, reasonText=text)
                    break
                if min(detail["dl"], detail["pl"]) < music_quality.BITRATES[value]:
                    option.update(available=False, reason="track_rights",
                                  reasonText="所选歌曲可用码率不足以使用该档位")
                    break
        return snapshot

    def control(self, data):
        now = int(time.time())
        op = data.get("op")
        keys = data.get("keys", [])
        check(op in ("queue", "cancel", "retry", "save", "forget", "pause", "resume"))
        check(isinstance(keys, list) and len(keys) <= 100 and all(valid_id(i) for i in keys))
        quality = data.get("quality")
        if quality is not None:
            if quality == "lossless":
                if op in ("queue", "retry"):
                    raise Problem(409, "quality_lossless_disabled")
                raise Problem(400, "quality_invalid")
            check(isinstance(quality, str) and quality in music_quality.VALUES, 400, "quality_invalid")
            check(op in ("queue", "retry"), 400, "quality_invalid")
        snapshot = None
        if op in ("queue", "retry") and quality in music_quality.MANUAL:
            check(bool(keys), 400, "invalid")
            preflight = []
            with self.connect() as c:
                for key in dict.fromkeys(keys):
                    r = c.execute("SELECT item FROM tracks WHERE id=?", (key,)).fetchone()
                    check(r, 404, "expired")
                    preflight.append(json.loads(r[0]))
            snapshot = self.quality_snapshot()
            option = music_quality.option_for(snapshot, quality)
            check(option is not None and option.get("available"), 409,
                  music_quality.problem_code(snapshot, quality))
            for item in preflight:
                nas_delivery.check_manual_track(item, quality, snapshot)
        count = 0
        with self.connect() as c:
            c.execute("BEGIN IMMEDIATE")
            if op in ("pause", "resume"):
                c.execute("INSERT OR REPLACE INTO options VALUES('paused',?)", ("1" if op == "pause" else "0",))
                return {"count": 1}
            check(keys)
            for key in dict.fromkeys(keys):
                r = c.execute("SELECT item FROM tracks WHERE id=?", (key,)).fetchone()
                check(r, 404, "expired")
                item = json.loads(r[0])
                if op == "queue":
                    check(item["kind"] == "song")
                    chosen = quality if quality is not None else music_quality.AUTO
                    if chosen in music_quality.MANUAL:
                        check(item.get("source") == "netease", 409, "quality_unavailable")
                        problem = music_quality.track_problem(snapshot, chosen, item.get("duration"))
                        check(not problem, 409, problem)
                    changed = c.execute(
                        "INSERT OR IGNORE INTO jobs(id,track,state,changed,quality) VALUES(?,?,'waiting',?,?)",
                        (secrets.token_hex(12), key, now, chosen))
                elif op in ("save", "forget"):
                    changed = c.execute("UPDATE tracks SET saved=? WHERE id=?", (now if op == "save" else 0, key))
                elif op == "cancel":
                    changed = c.execute("DELETE FROM jobs WHERE track=? AND state IN ('waiting','failed')", (key,))
                else:
                    if quality is not None:
                        if quality in music_quality.MANUAL:
                            check(item.get("source") == "netease", 409, "quality_unavailable")
                            problem = music_quality.track_problem(snapshot, quality, item.get("duration"))
                            check(not problem, 409, problem)
                        changed = c.execute(
                            "UPDATE jobs SET state='waiting', tries=0, detail='', actual_quality='', "
                            "changed=?, quality=? WHERE track=? AND state='failed'",
                            (now, quality, key))
                    else:
                        changed = c.execute(
                            "UPDATE jobs SET state='waiting', tries=0, detail='', actual_quality='', "
                            "changed=? WHERE track=? AND state='failed'", (now, key))
                count += changed.rowcount
            if op in ("queue", "retry"):
                check(c.execute("SELECT count(*) FROM jobs WHERE state IN ('waiting','working')").fetchone()[0]
                      <= 500, 409, "queue_full")
        return {"count": count}

    def status(self, data=None):
        data = data or {}
        page = data.get("page", 0)
        group = data.get("group", "queue")
        check(type(page) is int and 0 <= page <= 100000 and group in ("queue", "saved", "done"))
        with self.connect() as c:
            self.unlease(c, int(time.time()))
            nas = c.execute("SELECT id,name,seen FROM clients WHERE kind='nas' AND token IS NOT NULL").fetchone()
            counts = dict(c.execute("SELECT state,COUNT(*) FROM jobs GROUP BY state"))
            counts["saved"] = c.execute("SELECT COUNT(*) FROM tracks WHERE saved>0").fetchone()[0]
            if group == "saved":
                sql = ("SELECT t.item,'saved' state,t.saved changed,'' detail,0 bytes,"
                       "'' quality,'' actual_quality FROM tracks t WHERE "
                       "t.saved>0 ORDER BY t.saved DESC,t.rowid DESC")
            else:
                sql = ("SELECT t.item,j.state,j.changed,j.detail,j.bytes,j.quality,j.actual_quality, "
                       "j.lyrics_state,j.cover_state "
                       "FROM jobs j JOIN tracks t ON j.track=t.id "
                       + ("WHERE j.state='done' " if group == "done" else "WHERE j.state!='done' ")
                       + "ORDER BY (j.state='working') DESC,j.changed DESC,j.rowid DESC")
            rows = c.execute(sql + " LIMIT 81 OFFSET ?", (page*80,)).fetchall()
            items = []
            for r in rows[:80]:
                item = dict(public_track(json.loads(r["item"])), state=r["state"], at=r["changed"],
                            detail=r["detail"], size=r["bytes"])
                if group != "saved":
                    quality = r["quality"] or music_quality.AUTO
                    actual = r["actual_quality"] or ""
                    item.update(quality=quality, actualQuality=actual,
                                qualityNote=music_quality.note_for(quality, actual))
                    if group == "done" and r["lyrics_state"] and r["cover_state"]:
                        item.update(lyricsState=r["lyrics_state"], coverState=r["cover_state"])
                items.append(item)
            return {"items": items, "nas": dict(nas) if nas else None, "counts": counts,
                    "more": len(rows) > 80, "paused": self.paused(c), "at": int(time.time())}

    def phone(self, path, body=None):
        if body is None:
            if path=="/processes/seoul":
                return self.costs.read("service",local=True)
            detail=re.fullmatch(r"/processes/(n[a-f0-9]{16})",path)
            if detail:
                item=self.nodes().get(detail[1])
                check(item and not item["pending"],404)
                sample=item.get("sample") or {}
                check(sample.get("manualProcesses") is True,409,"manual_disabled")
                check(time.time()-sample["seen"]<=60,503)
                return self.costs.read(detail[1])
            if path == "/music/status":
                return self.status()
            if path == "/music/qualities":
                return self.qualities()
            raise Problem(404)
        if path == "/music/netease":
            return self.netease.request(self, ORIGIN, body)
        data = decode(body)
        if path == "/music/qualities":
            return self.qualities(data)
        if path == "/links/pair":
            return self.pair(data)
        if path in ("/links/remove", "/links/rename"):
            return self.manage(path.split("/")[-1], data)
        if path in ("/music/catalog", "/music/playlists"):
            with self.connect() as c:
                c.execute("BEGIN IMMEDIATE")
                if path == "/music/catalog":
                    return music_shelf.inventory(c, data)
                return music_shelf.playlists(c, data)
        if path == "/music/search":
            return self.find(data)
        if path == "/music/control":
            return self.control(data)
        if path == "/music/follow":
            status = self.follows.phone(data)
            if status.get("mirrorSupported") is True:
                with self.connect() as c:
                    status["mirrorAudio"] = (status.get("mirrorBound") is True and not status["queuePaused"]
                                             and nas_delivery.mirror_audio(c, int(time.time())))
            return status
        if path == "/music/library":
            return self.status(data)
        raise Problem(404)

    @contextmanager
    def preview(self, key, lyric=False, byte_range=None):
        with self.preview_item(self.track(key), lyric, byte_range) as response:
            yield response

    @contextmanager
    def preview_item(self, item, lyric=False, byte_range=None):
        """Play a server-resolved recording without adding it to the user's library."""
        check(item["kind"] == "song")
        check(self.engine.limit.acquire(False), 429, "busy")
        try:
            self.engine.start()
            params = {k: item[k] for k in ("id", "source", "artist", "name", "album")}
            params["extra"] = json.dumps(item["extra"])
            if lyric:
                url = ORIGIN + "lyric?"
            else:
                params["stream"] = "1"
                url = ORIGIN + "download?"
            req=Request(url + urlencode(params))
            if byte_range is not None and not lyric:
                req.add_header("Range",byte_range)
            with http.open(req, timeout=13) as response:
                yield response
        finally:
            self.engine.limit.release()
