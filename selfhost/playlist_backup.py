"""One confirmed repair of an account playlist against a complete, recent NAS inventory."""
from collections import Counter
import hashlib
import json
import secrets

import music_shelf
from music_shelf import check

FRESH_FOR = 30 * 60


def install(c):
    # Only overflow needs persistent consent. It expires together with the
    # exact playlist, receiver and account generation. No audio, URLs or names.
    c.execute("""CREATE TABLE IF NOT EXISTS playlist_repairs(
        playlist TEXT NOT NULL REFERENCES playlist_follows(playlist) ON DELETE CASCADE,
        track TEXT NOT NULL, expected TEXT NOT NULL, PRIMARY KEY(playlist,track)
    ) WITHOUT ROWID""")


def catalog(c, now):
    scan = music_shelf.progress(c, now)
    nas = c.execute("SELECT sample,seen FROM clients WHERE kind='nas' AND token IS NOT NULL").fetchone()
    started = c.execute("SELECT value FROM options WHERE k='nas_scan_started'").fetchone()
    complete = (scan["state"] == "idle" and bool(scan["active"]) and bool(started)
                and not scan["truncated"] and not scan["skipped"]
                and 0 <= now - scan["updated"] <= FRESH_FOR)
    return dict(capable=bool(nas and nas["sample"] == "inventory-v1"),
                online=bool(nas and 0 <= now - nas["seen"] <= 360), state=scan["state"],
                updated=scan["updated"], skipped=scan["skipped"], truncated=bool(scan["truncated"]),
                received=scan["received"], detail=scan["detail"], usable=complete)


def label(item):
    return tuple(" ".join(item[field].casefold().split()) for field in ("name", "artist", "album"))


def matches(c, tracks):
    # A receiver suffix is stronger than tags. A third-party file must have
    # unambiguous title, artist AND album. Never treat a title alone as proof.
    ids = Counter(uid[:12] for uid in tracks)
    names = Counter(label(t) for t in tracks.values())
    markers, albums = set(), Counter()
    for row in c.execute(
        "SELECT name,artist,album,marker FROM nas_songs LEFT JOIN nas_song_markers USING(version,pos) "
        "WHERE version=(SELECT active FROM nas_progress)"
    ):
        if row["marker"]:
            markers.add(row["marker"])
        else:
            albums[label(row)] += 1
    found, ambiguous = set(), set()
    for uid, song in tracks.items():
        info = label(song)
        if uid[:12] in markers:
            (found if ids[uid[:12]] == 1 else ambiguous).add(uid)
        elif all(info) and info in albums:
            (found if names[info] == albums[info] == 1 else ambiguous).add(uid)
    return found, ambiguous


def _jobs(c, tracks):
    result = {}
    ids = list(tracks)
    for start in range(0, len(ids), 400):
        group = ids[start:start+400]
        result.update((r["track"], r) for r in c.execute(
            "SELECT j.id,j.track,j.state,j.detail,j.quality,j.changed,n.scope FROM jobs j "
            "LEFT JOIN nas_job_origin n ON n.job=j.id WHERE j.track IN (" +
            ",".join("?" for _ in group) + ")", group))
    return result


def _version(job):
    if not job:
        return ""
    return json.dumps([job["id"], job["state"], job["changed"], job["detail"], job["quality"]])


def inspect(c, key, tracks, scope, status):
    """Report disjoint states. A receipt, job or watermark never proves file presence."""
    scan = status["catalog"]
    keyset = c.execute("SELECT active FROM nas_progress").fetchone()[0]
    started = c.execute("SELECT value FROM options WHERE k='nas_scan_started'").fetchone()
    found, ambiguous = matches(c, tracks) if scan["usable"] else (set(), set())
    bound = c.execute("SELECT 1 FROM options WHERE k='netease_bound' AND value='1'").fetchone()
    jobs = _jobs(c, tracks)
    deferred = {r[0] for r in c.execute("SELECT track FROM playlist_repairs WHERE playlist=?", (key,))}
    counts = dict(total=len(tracks), found=0, queued=0, missing=0, failed=0, removed=0,
                  verify=0, manual=0, deferred=0)
    plan, examples = {}, []
    for uid, song in tracks.items():
        job = jobs.get(uid)
        if job and job["state"] in ("waiting", "working"):
            group = "queued"
        elif uid in found:
            group = "found"
        elif uid in deferred:
            group = "deferred"
        elif not scan["usable"]:
            group = "failed" if job and job["state"] == "failed" else "verify"
        elif uid in ambiguous:
            group = "manual"
        elif not job:
            group = "missing"
        elif job["state"] == "done" and (not started or job["changed"] >= int(started[0])):
            group = "verify"
        elif ((bound and job["scope"] != scope) or job["scope"] not in (None, scope)
              or job["quality"] != "auto"
              or job["detail"] == "revoked" or job["detail"].startswith("quality_")):
            # Never implicitly change account, quality choice, or a rights refusal.
            group = "manual"
        else:
            group = "failed" if job["state"] == "failed" else "removed"
        counts[group] += 1
        if scan["usable"] and group in ("missing", "failed", "removed"):
            plan[uid] = _version(job)
        if group not in ("found", "queued", "deferred") and len(examples) < 6:
            examples.append(dict(name=song["name"][:80], artist=song["artist"][:64], reason=group))
    # A confirmation may only act on the exact preview, never a changed
    # playlist, another scan, a different job, or a different receiver.
    token = ""
    if scan["usable"] and status["state"] in ("off", "active") and not status["queuePaused"]:
        payload = [status["revision"], keyset, sorted(tracks), sorted(plan.items())]
        token = hashlib.sha256(json.dumps(payload).encode()).hexdigest()[:32]
    return dict(**counts, examples=examples, proof=token), plan


def insert(c, song, now):
    uid = song["key"]
    c.execute("INSERT INTO tracks(id,item,accessed) VALUES(?,?,?) ON CONFLICT(id) "
              "DO UPDATE SET item=excluded.item,accessed=excluded.accessed",
              (uid, json.dumps(song, ensure_ascii=False), now))
    job = secrets.token_hex(12)
    c.execute("INSERT INTO jobs(id,track,state,changed) VALUES(?,?,'waiting',?)", (job, uid, now))
    c.execute("INSERT INTO playlist_auto_jobs(job) VALUES(?)", (job,))


def confirm(c, key, tracks, scope, status, proof):
    audit, plan = inspect(c, key, tracks, scope, status)
    check(plan and audit["proof"] and proof == audit["proof"], 409, "backup_changed")
    c.executemany("INSERT INTO playlist_repairs(playlist,track,expected) VALUES(?,?,?)",
                  ((key, uid, expected) for uid, expected in plan.items()))


def drain(c, key, tracks, now, limit):
    """Continue a large, explicitly approved selection without changing the active queue cap."""
    rows = c.execute("SELECT track,expected FROM playlist_repairs WHERE playlist=?", (key,)).fetchall()
    if not rows:
        return 0, 0
    jobs = _jobs(c, tracks)
    found, ambiguous = matches(c, tracks)
    room = limit - c.execute("SELECT COUNT(*) FROM jobs WHERE state IN ('waiting','working')").fetchone()[0]
    added = 0
    for uid, expected in rows:
        job = jobs.get(uid)
        if uid in tracks and uid not in found and uid not in ambiguous and _version(job) == expected:
            if added >= room:
                continue
            if job is None:
                insert(c, tracks[uid], now)
            else:
                # Retain the job's original account & quality. A new lease is
                # required and an old receipt cannot complete the new attempt.
                ident = job["id"]
                c.execute("DELETE FROM job_receipts WHERE job=?", (ident,))
                c.execute("UPDATE jobs SET state='waiting', tries=0, lease=NULL, bytes=0, "
                          "detail='', actual_quality='', changed=? WHERE id=?", (now, ident))
                c.execute("INSERT OR REPLACE INTO playlist_auto_jobs(job) VALUES(?)", (ident,))
            added += 1
        c.execute("DELETE FROM playlist_repairs WHERE playlist=? AND track=?", (key, uid))
    left = c.execute("SELECT COUNT(*) FROM playlist_repairs WHERE playlist=?", (key,)).fetchone()[0]
    return added, left
