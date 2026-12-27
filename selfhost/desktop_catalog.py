"""Ephemeral, device-pinned desktop search. No arbitrary track, path or URL inputs."""
from dataclasses import dataclass
import hashlib
import hmac
import json
import os
import re
import secrets
import time

from collection_service import SOURCES, clean
import desktop
import desktop_grants
import desktop_music as music
import music_quality
from music_shelf import Problem, check

TTL = 30 * 60
MAX_SEARCHES = 8


def _pin(digest, scope, nonce):
    return hashlib.sha256(b"search-v1:" + digest.encode() + scope.encode() + nonce).digest()


def allow(root, library, device):
    with library.personal.session_lock, desktop_grants._locked(root):
        scope = music._bound_scope(library)
        state = desktop_grants._read_state(root)
        row = state["devices"].get(device)
        check(row and "netease" in row["grants"] and state["netease"]
              and state.get("neteaseScope") == scope, 403)
        # Even a regrant to the same desktop invalidates earlier results.
        nonce = secrets.token_bytes(32)
        music._save_pin(root, music.SEARCH, (nonce + _pin(row["token"], scope, nonce)).hex().encode("ascii"))


def disable(root):
    with desktop_grants._locked(root):
        (root / music.SEARCH).unlink(missing_ok=True)


def _grant(root, auth, scope):
    try:
        with desktop._file(root, music.SEARCH) as fd:
            value = bytes.fromhex(os.read(fd, 129).decode("ascii"))
    except (OSError, ValueError):
        raise Problem(403) from None
    digest = desktop_grants._digest(auth[7:])
    check(len(value) == 64 and hmac.compare_digest(value[32:], _pin(digest, scope, value[:32])), 403)
    return value[32:]


@dataclass
class Search:
    grant: bytes
    deadline: float
    songs: dict


def _search(owner, data, verify, cache, grant, can_play):
    check(set(data) == {"op", "action", "scope", "q", "source"})
    src, q = data["source"], data["q"]
    check(isinstance(q, str) and 0 < len(q) <= 72 and clean(q, 72)
          and not q.strip().lower().startswith("http") and "://" not in q
          and all(ch.isprintable() or ch == "　" for ch in q))
    check(src == "mix" or src in SOURCES)
    sources = ["netease", "kuwo", "qq"] if src == "mix" else [src]
    rows = owner.engine.query("search", dict(q=clean(q, 72), type="song", sources=sources))
    verify()
    songs = {}
    for row in rows:
        if row.get("kind") == "song" and row.get("source") in sources:
            songs[row["key"]] = row
            if len(songs) == 100:
                break
    key = secrets.token_hex(12)
    if songs:
        while len(cache) >= MAX_SEARCHES:
            del cache[next(iter(cache))]
        cache[key] = Search(grant, time.monotonic() + TTL, songs)
    fields = ("key", "name", "source", "album", "artist", "duration")
    return dict(key=key, scope=data["scope"], playable=can_play(),
                items=[{k: item[k] for k in fields} for item in songs.values()])


def _delivery(root, owner, auth, principal, data, grant, song):
    scope, key = data["scope"], song["key"]
    # Same lock order, job uniqueness and quality policy as the playlist path.
    with owner.personal.session_lock, music.authorize_nas(root, auth, principal, scope) as verify, \
            owner.connect() as c:
        c.execute("BEGIN IMMEDIATE")
        nas = c.execute("SELECT id,seen FROM clients WHERE kind='nas' AND token IS NOT NULL").fetchone()
        verify(c, scope, nas["id"] if nas else "")
        check(_grant(root, auth, scope) == grant, 403)
        job = c.execute("SELECT id,state,quality,changed FROM jobs WHERE track=?", (key,)).fetchone()
        if job is not None:
            # A fresh search can find the same track under a different account.
            # Check the original job on both status and queue, including retries.
            check(c.execute("SELECT 1 FROM nas_job_origin WHERE job=? AND scope=?",
                            (job["id"], scope)).fetchone() is not None, 409)
        state = job["state"] if job else "new"
        retry = state == "failed" and job["quality"] == music_quality.AUTO
        proof = ""
        if state == "new" or retry:
            binding = json.dumps([data["key"], key, nas["id"], list(job) if job else None])
            proof = hmac.new(grant, binding.encode(), "sha256").hexdigest()[:32]
        now = int(time.time())
        if data["action"] == "queue" and proof:
            check(hmac.compare_digest(data["proof"], proof), 409)
            check(c.execute("SELECT COUNT(*) FROM jobs WHERE state IN ('waiting','working')").fetchone()[0]
                  < 500, 409, "queue_full")
            c.execute("INSERT OR IGNORE INTO tracks(id,item,accessed) VALUES(?,?,?)",
                      (key, json.dumps(song, ensure_ascii=False), now))
            stored = json.loads(c.execute("SELECT item FROM tracks WHERE id=?", (key,)).fetchone()[0])
            check(all(stored[k] == song[k] for k in ("key", "kind", "source", "id")), 409)
            if retry:
                c.execute("UPDATE jobs SET state='waiting', tries=0, detail='', actual_quality='', "
                          "changed=? WHERE track=? AND state='failed'", (now, key))
            else:
                c.execute("INSERT INTO jobs(id,track,state,changed,quality) VALUES(?,?,'waiting',?,?)",
                          (secrets.token_hex(12), key, now, music_quality.AUTO))
            state, proof = "waiting", ""
        return dict(state=state, proof=proof, paused=owner.paused(c), online=now - nas["seen"] <= 180,
                    key=data["key"], track=key, scope=scope)


def handle(root, owner, auth, principal, data):
    """Called with the desktop music slot held. No database writes on search or playback."""
    check(not principal.legacy and principal.allows("netease"), 403)
    scope = data.get("scope")
    check(isinstance(scope, str) and re.fullmatch("[a-f0-9]{32}", scope))
    grant = _grant(root, auth, scope)

    def verify():
        check(music._bound_scope(owner) == scope, 409)
        music._allowed(root, auth, scope, principal)
        check(_grant(root, auth, scope) == grant, 403)

    verify()
    cache = vars(owner).setdefault("_desktop_catalog", {})
    for key, hit in list(cache.items()):
        if hit.deadline <= time.monotonic() or hit.grant != grant:
            del cache[key]
    if data.get("op") == "lookup" and data.get("action") == "search":
        return _search(owner, data, verify, cache, grant,
                       lambda: music._may_play(root, auth, scope, principal))
    media = data.get("op") in ("play", "words")
    fields = {"op", "scope", "key", "track"}
    if media:
        check(data.get("catalog") is True and set(data) == fields | {"catalog"})
    else:
        check(data.get("op") == "lookup" and data.get("action") in ("status", "queue"))
        fields.add("action")
        if data["action"] == "queue":
            fields.add("proof")
            proof = data.get("proof")
            check(isinstance(proof, str) and re.fullmatch("[a-f0-9]{32}", proof))
        check(set(data) == fields)
    for field in ("key", "track"):
        check(isinstance(data[field], str) and re.fullmatch("[a-f0-9]{24}", data[field]))
    hit = cache.get(data["key"])
    check(hit and data["track"] in hit.songs, 409)
    song = hit.songs[data["track"]]
    if media:
        return music._media(root, owner, auth, scope, principal, data["op"], song, catalog_check=verify)
    return _delivery(root, owner, auth, principal, data, grant, song)
