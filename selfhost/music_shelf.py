"""Read-only NAS inventory and phone-managed song lists. No paths or media content."""
import base64
import binascii
import hashlib
import json
import re
import secrets
import time

MAX_FILES = 20000
PAGE_SIZE = 60
AUDIO_TYPES = frozenset("mp3 aac flac wav ape m4a m4b opus ogg oga wma aiff aif alac webm dsf dff".split())


class Problem(Exception):
    def __init__(self, status=400, code="invalid"):
        super().__init__(code)
        self.status, self.code = status, code


def check(valid, status=400, code="invalid"):
    if not valid:
        raise Problem(status, code)


def install(conn):
    conn.executescript("""
        CREATE TABLE IF NOT EXISTS nas_progress(
            id INTEGER PRIMARY KEY CHECK(id=1), active TEXT NOT NULL DEFAULT '',
            updated INTEGER DEFAULT 0, skipped INTEGER DEFAULT 0, truncated INTEGER DEFAULT 0,
            state TEXT DEFAULT 'idle', ticket TEXT DEFAULT '', deadline INTEGER DEFAULT 0,
            received INTEGER DEFAULT 0, detail TEXT DEFAULT '');
        INSERT OR IGNORE INTO nas_progress(id) VALUES (1);
        CREATE TABLE IF NOT EXISTS nas_songs(
            version TEXT NOT NULL, pos INTEGER NOT NULL, name TEXT NOT NULL,
            artist TEXT NOT NULL, album TEXT NOT NULL, format TEXT NOT NULL, bytes INTEGER NOT NULL,
            PRIMARY KEY(version, pos)) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS nas_song_markers(
            version TEXT NOT NULL, pos INTEGER NOT NULL, marker TEXT NOT NULL,
            PRIMARY KEY(version, pos),
            FOREIGN KEY(version, pos) REFERENCES nas_songs(version, pos) ON DELETE CASCADE
        ) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS song_lists(
            id TEXT PRIMARY KEY, title TEXT UNIQUE COLLATE NOCASE NOT NULL, changed INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS song_list_items(
            list TEXT NOT NULL REFERENCES song_lists(id) ON DELETE CASCADE,
            track TEXT NOT NULL REFERENCES tracks(id) ON DELETE RESTRICT,
            position INTEGER NOT NULL, PRIMARY KEY(list, track));
        CREATE INDEX IF NOT EXISTS song_lists_by_track ON song_list_items(track);
    """)


def forget_inventory(c):
    c.execute("DELETE FROM nas_songs")
    c.execute("DELETE FROM nas_progress")
    c.execute("DELETE FROM options WHERE k IN ('nas_scan_started','nas_mirror_scan')")
    c.execute("INSERT INTO nas_progress(id) VALUES (1)")


def abort(c, issue=""):
    c.execute("DELETE FROM options WHERE k='nas_mirror_scan'")
    if issue:
        # Keep the last library visible. Cancelling a later retry must not
        # turn it back into valid proof of absence after an unreadable mount.
        c.execute("DELETE FROM options WHERE k='nas_scan_started'")
    c.execute("DELETE FROM nas_songs WHERE version=(SELECT ticket FROM nas_progress)")
    c.execute("UPDATE nas_progress SET state=?,detail=?,ticket='',deadline=0,received=0",
              ("failed" if issue else "idle", issue))


def progress(c, now):
    r = c.execute("SELECT * FROM nas_progress").fetchone()
    if r["ticket"] and r["deadline"] <= now:
        abort(c, "timeout")
        r = c.execute("SELECT * FROM nas_progress").fetchone()
    return r


def claim(c, client_id, scan_capable, now):
    # This field is unused for the NAS role. Older agents must never be assigned a scan.
    c.execute("UPDATE clients SET sample=? WHERE id=? AND kind='nas'",
              ("inventory-v1" if scan_capable else None, client_id))
    r = progress(c, now)
    if scan_capable and r["state"] == "pending":
        if c.execute("SELECT 1 FROM options WHERE k='nas_mirror_scan' AND value=? AND "
                     "(EXISTS (SELECT 1 FROM options WHERE (k='paused' AND value='1') OR k='netease_changing') "
                     "OR NOT EXISTS (SELECT 1 FROM options WHERE k='netease_bound' AND value='1'))",
                     (r["ticket"],)).fetchone():
            return None
        c.execute("UPDATE nas_progress SET state='scanning',deadline=?", (now + 1800,))
        return {"scan": r["ticket"], "limit": MAX_FILES, "markers": True}
    return None


def _row(values):
    check(type(values) is list and len(values) == 5)
    title, artist, album, fmt, size = values
    check(all(isinstance(t, str) and len(t) <= 96 and not re.search(r"[\x00-\x1f\x7f\ud800-\udfff]", t)
              for t in (title, artist, album)))
    check(bool(title.strip()) and isinstance(fmt, str) and fmt in AUDIO_TYPES)
    check(type(size) is int and 0 < size <= 2**44)
    return title, artist, album, fmt, size


def upload(c, data, now):
    r = progress(c, now)
    check(r["state"] == "scanning" and data.get("scan") == r["ticket"], 409, "scan_obsolete")
    if data.get("failed") is True:
        abort(c, "source")
        return {"ok": True}
    offset = data.get("offset")
    check(type(offset) is int and offset == r["received"], 409, "scan_obsolete")
    if data.get("end") is True:
        skipped = data.get("skipped", 0)
        check(type(skipped) is int and 0 <= skipped <= 10000000)
        check(type(data.get("truncated", False)) is bool)
        # Activate only a complete snapshot. An unreachable mount must not erase a usable library.
        if not offset and r["active"] and c.execute("SELECT 1 FROM nas_songs WHERE version=? LIMIT 1",
                                                    (r["active"],)).fetchone():
            abort(c, "empty")
            return {"ok": True}
        c.execute("DELETE FROM nas_songs WHERE version<>?", (r["ticket"],))
        c.execute("DELETE FROM options WHERE k='nas_mirror_scan'")
        # A file delivered during a scan may not be visible until the next one.
        c.execute("INSERT OR REPLACE INTO options VALUES('nas_scan_started',?)", (str(r["deadline"] - 1800),))
        c.execute("UPDATE nas_progress SET state='idle',active=ticket,updated=?,ticket='',received=0,"
                  "deadline=0,detail='',skipped=?,truncated=?", (now, skipped, int(data.get("truncated", False))))
        return {"ok": True}
    batch = data.get("items")
    check(isinstance(batch, list) and 1 <= len(batch) <= 96 and offset + len(batch) <= MAX_FILES)
    checked, markers = [], []
    for i, value in enumerate(batch):
        # Old receivers send five fields. The optional suffix identifies Litz files
        # even if their audio tags differ. Never accept filenames or paths.
        if isinstance(value, list) and len(value) == 6:
            marker = value[-1]
            check(isinstance(marker, str) and re.fullmatch("[0-9a-f]{12}", marker))
            markers.append((r["ticket"], offset + i, marker))
            value = value[:5]
        checked.append((r["ticket"], offset + i, *_row(value)))
    c.executemany("INSERT INTO nas_songs VALUES(?,?,?,?,?,?,?)", checked)
    c.executemany("INSERT INTO nas_song_markers VALUES(?,?,?)", markers)
    c.execute("UPDATE nas_progress SET received=received+?", (len(checked),))
    return {"next": offset + len(checked)}


def request_scan(c, now, *, mirror=False):
    """Queue one receiver inventory without loading a page of the old catalog."""
    nas = c.execute("SELECT sample FROM clients WHERE kind='nas' AND token IS NOT NULL").fetchone()
    check(nas is not None and nas["sample"] == "inventory-v1", 409, "receiver_needed")
    check(not progress(c, now)["ticket"], 409, "scan_active")
    ticket = secrets.token_hex(16)
    c.execute("UPDATE nas_progress SET ticket=?,state='pending',detail='',deadline=?,received=0",
              (ticket, now + 900))
    if mirror:
        c.execute("INSERT OR REPLACE INTO options VALUES('nas_mirror_scan',?)", (ticket,))


def inventory(c, data):
    now = int(time.time())
    nas = c.execute("SELECT seen,sample FROM clients WHERE kind='nas' AND token IS NOT NULL").fetchone()
    op = data.get("op", "list")
    page, q, mode = data.get("page", 0), data.get("q", ""), data.get("sort", "title")
    orders = {"title": "name COLLATE NOCASE", "artist": "artist COLLATE NOCASE,album COLLATE NOCASE",
              "size": "bytes DESC", "album": "album COLLATE NOCASE,artist COLLATE NOCASE"}
    check(type(page) is int and 0 <= page < 1000 and isinstance(q, str) and len(q) <= 80)
    check(isinstance(mode, str) and mode in orders)
    if op == "scan":
        request_scan(c, now)
    elif op == "cancel":
        # Expiry invalidates the previous proof of absence. A late cancel
        # must leave the timeout visible instead of restoring an idle scan.
        if progress(c, now)["ticket"]:
            abort(c)
    elif op == "clear":
        forget_inventory(c)
    else:
        check(op == "list")
    r = progress(c, now)
    total, size = c.execute("SELECT COUNT(*),COALESCE(SUM(bytes),0) FROM nas_songs WHERE version=?",
                            (r["active"],)).fetchone()
    keyword = q.strip().lower()
    where = " FROM nas_songs WHERE version=? AND instr(lower(name||' '||artist||' '||album||' '||format),?)>0"
    args = (r["active"], keyword)
    matches = c.execute("SELECT COUNT(*)" + where, args).fetchone()[0] if keyword else total
    rows = c.execute("SELECT pos,name,artist,album,format,bytes" + where + " ORDER BY " + orders[mode] +
                     ",pos LIMIT ? OFFSET ?", args + (PAGE_SIZE, page * PAGE_SIZE)).fetchall()
    return dict(paired=bool(nas), capable=bool(nas and nas["sample"] == "inventory-v1"),
                seen=nas["seen"] if nas else 0, state=r["state"], received=r["received"],
                updated=r["updated"], detail=r["detail"], truncated=bool(r["truncated"]), skipped=r["skipped"],
                count=total, size=size, matches=matches, more=(page + 1)*PAGE_SIZE < matches,
                items=[dict(x) for x in rows])


def _list_title(value):
    check(isinstance(value, str) and not re.search(r"[\x00-\x1f\x7f\ud800-\udfff]", value))
    title = " ".join(value.split())
    check(1 <= len(title) <= 36)
    return title


def _edition(c, key):
    row = c.execute("SELECT title FROM song_lists WHERE id=?", (key,)).fetchone()
    check(row, 404, "list_missing")
    ordered = [r[0] for r in c.execute("SELECT track FROM song_list_items WHERE list=? ORDER BY position", (key,))]
    rev = hashlib.sha256(json.dumps([key, row[0], ordered], separators=(",", ":")).encode()).hexdigest()
    return rev, ordered


def _order(encoded, tracks):
    # 1000 big-endian short ordinals plus the base revision fit in an ordinary 4 KiB signed request.
    check(isinstance(encoded, str) and len(encoded) <= 2668)
    try:
        raw = base64.b64decode(encoded, validate=True)
    except (ValueError, binascii.Error):
        raise Problem()
    check(len(raw) % 2 == 0 and len(raw) <= len(tracks)*2)
    indices = [int.from_bytes(raw[i:i+2], "big") for i in range(0, len(raw), 2)]
    check(len(set(indices)) == len(indices) and all(i < len(tracks) for i in indices))
    return [tracks[i] for i in indices]


def playlists(c, data):
    now = int(time.time())
    op, k = data.get("op", "list"), data.get("list", "")
    page, keys = data.get("page", 0), data.get("keys", [])
    check(isinstance(k, str) and (not k or re.fullmatch("[0-9a-f]{24}", k)))
    check(type(page) is int and 0 <= page < 1000)
    check(isinstance(keys, list) and len(keys) <= 100
          and all(isinstance(i, str) and re.fullmatch("[0-9a-f]{24}", i) for i in keys))
    if k:
        revision, original = _edition(c, k)
        if op == "revise" or "base" in data:
            check(data.get("base") == revision, 409, "list_conflict")
    else:
        check(op in ("list", "create"))
    added = 0
    if op in ("create", "rename"):
        title = _list_title(data.get("title"))
        check(not c.execute("SELECT 1 FROM song_lists WHERE title=? AND id!=?", (title, k)).fetchone(),
              409, "list_exists")
        if op == "create":
            check(not k)
            check(c.execute("SELECT COUNT(*) FROM song_lists").fetchone()[0] < 80, 409, "list_limit")
            k = secrets.token_hex(12)
            c.execute("INSERT INTO song_lists VALUES(?,?,?)", (k, title, now))
        else:
            c.execute("UPDATE song_lists SET title=?,changed=? WHERE id=?", (title, now, k))
    if op in ("create", "add") and keys:
        position = c.execute("SELECT COALESCE(MAX(position),0) FROM song_list_items WHERE list=?", (k,)).fetchone()[0]
        for key in dict.fromkeys(keys):
            item = c.execute("SELECT item FROM tracks WHERE id=?", (key,)).fetchone()
            check(item and json.loads(item[0]).get("kind") == "song", 404, "expired")
            position += 1
            added += c.execute("INSERT OR IGNORE INTO song_list_items VALUES(?,?,?)", (k, key, position)).rowcount
        check(c.execute("SELECT COUNT(*) FROM song_list_items WHERE list=?", (k,)).fetchone()[0] <= 1000,
              409, "list_limit")
        c.execute("UPDATE song_lists SET changed=? WHERE id=?", (now, k))
    elif op == "revise":
        check(not keys)
        order = _order(data.get("order"), original)
        c.execute("DELETE FROM song_list_items WHERE list=?", (k,))
        c.executemany("INSERT INTO song_list_items VALUES(?,?,?)",
                      ((k, key, i+1) for i, key in enumerate(order)))
        c.execute("UPDATE song_lists SET changed=? WHERE id=?", (now, k))
    elif op in ("drop", "first"):
        check(len(keys) == 1)
        if op == "drop":
            c.execute("DELETE FROM song_list_items WHERE list=? AND track=?", (k, keys[0]))
        else:
            c.execute("UPDATE song_list_items SET position=(SELECT MIN(position)-1 FROM song_list_items "
                      "WHERE list=?) WHERE list=? AND track=?", (k, k, keys[0]))
        c.execute("UPDATE song_lists SET changed=? WHERE id=?", (now, k))
    elif op == "delete":
        c.execute("DELETE FROM song_lists WHERE id=?", (k,))
        k = ""
    else:
        check(op in ("list", "create", "rename"))
    lists = c.execute("SELECT p.id,p.title,COUNT(s.track) count FROM song_lists p LEFT JOIN song_list_items s "
                      "ON p.id=s.list GROUP BY p.id ORDER BY p.changed DESC,p.rowid DESC").fetchall()
    items = []
    if k:
        rows = c.execute("SELECT t.item FROM tracks t JOIN song_list_items s ON t.id=s.track WHERE s.list=? "
                         "ORDER BY s.position LIMIT ? OFFSET ?", (k, PAGE_SIZE+1, page * PAGE_SIZE))
        items = [json.loads(x[0]) for x in rows]
        for item in items:
            item.pop("extra", None)
    return dict(lists=[dict(x) for x in lists], selected=k, added=added,
                revision=_edition(c, k)[0] if k else "",
                items=items[:PAGE_SIZE], more=len(items)>PAGE_SIZE)
