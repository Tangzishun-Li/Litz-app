"""Compare an account playlist with a complete NAS inventory before authorized repairs."""
from collections import Counter
import hashlib
import json
import secrets

import music_shelf
from music_shelf import check

FRESH_FOR = 30 * 60
FAILURES = {"unavailable", "storage", "invalid", "timeout", "engine"}
QUALITY_FAILURES = {
    "quality_rights", "quality_paid", "quality_preview", "quality_limit", "quality_receiver",
    "quality_format", "quality_upstream", "quality_unsupported", "quality_unavailable",
    "quality_lossless_disabled",
}


def install(c):
    # Only overflow needs persistent consent. It expires together with the
    # exact playlist, receiver and account generation. No audio, URLs or names.
    c.execute("""CREATE TABLE IF NOT EXISTS playlist_repairs(
        playlist TEXT NOT NULL REFERENCES playlist_follows(playlist) ON DELETE CASCADE,
        track TEXT NOT NULL, expected TEXT NOT NULL, mirror INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY(playlist,track)
    ) WITHOUT ROWID""")
    if "mirror" not in {r[1] for r in c.execute("PRAGMA table_info(playlist_repairs)")}:
        # Existing overflow keeps its original one-time consent.
        c.execute("ALTER TABLE playlist_repairs ADD COLUMN mirror INTEGER NOT NULL DEFAULT 0")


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


def matches(c, tracks, *, review=False):
    # A receiver suffix is stronger than tags. A third-party file must have
    # unambiguous title, artist AND album. Never treat a title alone as proof.
    ids = Counter(uid[:12] for uid in tracks)
    names = Counter(label(t) for t in tracks.values())
    markers, albums = Counter(), Counter()
    marked, recordings, releases = set(), set(), set()
    for row in c.execute(
        "SELECT name,artist,album,marker FROM nas_songs LEFT JOIN nas_song_markers USING(version,pos) "
        "WHERE version=(SELECT active FROM nas_progress)"
    ):
        info = label(row)
        if row["marker"]:
            markers[row["marker"]] += 1
            marked.add(info)
        else:
            albums[info] += 1
        if review:
            if all(info[:2]):
                recordings.add(info[:2])
            if info[0] and info[2]:
                releases.add((info[0], info[2]))
    found, ambiguous = {}, {}
    for uid, song in tracks.items():
        info = label(song)
        if uid[:12] in markers:
            if ids[uid[:12]] == markers[uid[:12]] == 1:
                found[uid] = "marker"
            else:
                ambiguous[uid] = "ambiguous"
        elif all(info) and info in albums:
            if names[info] == albums[info] == 1 and info not in marked:
                found[uid] = "tags"
            else:
                ambiguous[uid] = "ambiguous"
        elif review and info in marked and all(info):
            # A matching label carrying another provider key is not proof.
            ambiguous[uid] = "ambiguous"
        elif review and info[:2] in recordings:
            # A release may be missing its album or credited to another one.
            # Review it before repairing old songs, without changing the
            # full-label rule for the existing incremental subscription.
            ambiguous[uid] = "album_mismatch"
        elif review and (info[0], info[2]) in releases:
            # The artist differs or is missing. A title alone never qualifies.
            ambiguous[uid] = "ambiguous"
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


def _classify(uid, job, found, ambiguous, deferred, usable, started, scope, bound):
    if job and ((bound and job["scope"] != scope) or job["scope"] not in (None, scope)):
        # A job from an earlier account must not disclose its failure or be
        # retried under a new one. Library files are separate evidence.
        return ("found", found[uid]) if uid in found else ("manual", "account")
    if job and job["state"] in ("waiting", "working"):
        return "queued", job["state"]
    if uid in found:
        return "found", found[uid]
    if uid in ambiguous:
        return "manual", ambiguous[uid]
    if uid in deferred:
        return "deferred", ""
    if job:
        detail = job["detail"] or ""
        if detail == "revoked" or detail in QUALITY_FAILURES:
            return "manual", detail
        if job["quality"] != "auto" or detail.startswith("quality_"):
            return "manual", "quality"
        if job["state"] == "failed":
            return "failed", detail if detail in FAILURES else "unknown"
    if not usable:
        return "verify", "scan_required"
    if not job:
        return "missing", ""
    if job["state"] == "done" and started and job["changed"] < int(started[0]):
        return "removed", ""
    return "verify", "written_after_scan"


def _compare(c, key, tracks, scope, scan):
    started = c.execute("SELECT value FROM options WHERE k='nas_scan_started'").fetchone()
    found, ambiguous = matches(c, tracks, review=True) if scan["usable"] else ({}, {})
    bound = c.execute("SELECT 1 FROM options WHERE k='netease_bound' AND value='1'").fetchone()
    jobs = _jobs(c, tracks)
    deferred = {r[0] for r in c.execute("SELECT track FROM playlist_repairs WHERE playlist=?", (key,))}
    groups = {uid: _classify(uid, jobs.get(uid), found, ambiguous, deferred, scan["usable"],
                             started, scope, bound) for uid in tracks}
    return groups, jobs


def inspect(c, key, tracks, scope, status, *, selective=False):
    """Report disjoint states. A receipt, job or watermark never proves file presence."""
    scan = status["catalog"]
    keyset = c.execute("SELECT active FROM nas_progress").fetchone()[0]
    groups, jobs = _compare(c, key, tracks, scope, scan)
    counts = dict(total=len(tracks), found=0, queued=0, missing=0, failed=0, removed=0,
                  verify=0, manual=0, deferred=0)
    plan, examples, items = {}, [], []
    for uid, song in tracks.items():
        group, detail = groups[uid]
        counts[group] += 1
        if selective:
            items.append(dict(key=uid, name=song["name"][:80], artist=song["artist"][:64],
                              reason=group, detail=detail))
        if scan["usable"] and group in ("missing", "failed", "removed"):
            plan[uid] = _version(jobs.get(uid))
        if group not in ("found", "queued", "deferred") and len(examples) < 6:
            examples.append(dict(name=song["name"][:80], artist=song["artist"][:64], reason=group))
    # A confirmation may only act on the exact preview, never a changed
    # playlist, another scan, a different job, or a different receiver.
    token = ""
    if scan["usable"] and status["state"] in ("off", "active") and not status["queuePaused"]:
        payload = [status["revision"], keyset, sorted(tracks), sorted(plan.items())]
        if selective:
            nonce = c.execute("SELECT value FROM options WHERE k='nas_selection_nonce'").fetchone()
            # Keep a one-time selection distinct from consent to a whole-list
            # repair. Retain no playlist, song, account or receiver IDs here.
            snapshot = sorted((uid, t["name"], t["artist"], t["album"], t["duration"])
                              for uid, t in tracks.items())
            payload.extend(["selected", nonce[0] if nonce else "", snapshot])
        token = hashlib.sha256(json.dumps(payload).encode()).hexdigest()[:32]
    audit = dict(**counts, examples=examples, proof=token)
    if selective:
        audit["items"] = items
    return audit, plan


def insert(c, song, now, *, retry=None, mirror=False):
    # Refresh provider metadata from the verified account snapshot on retry.
    # Leave local favourites, the original account and quality intact.
    uid = song["key"]
    c.execute("INSERT INTO tracks(id,item,accessed) VALUES(?,?,?) ON CONFLICT(id) "
              "DO UPDATE SET item=excluded.item,accessed=excluded.accessed",
              (uid, json.dumps(song, ensure_ascii=False), now))
    if retry is None:
        job = secrets.token_hex(12)
        c.execute("INSERT INTO jobs(id,track,state,changed) VALUES(?,?,'waiting',?)", (job, uid, now))
    else:
        # An old receipt cannot complete the new attempt. Require a fresh lease.
        job = retry["id"]
        c.execute("DELETE FROM job_receipts WHERE job=?", (job,))
        c.execute("UPDATE jobs SET state='waiting', tries=0, lease=NULL, bytes=0, "
                  "detail='', actual_quality='', changed=? WHERE id=?", (now, job))
    c.execute("INSERT OR REPLACE INTO playlist_auto_jobs(job) VALUES(?)", (job,))
    if mirror:
        c.execute("INSERT INTO playlist_mirror_jobs(job) VALUES(?)", (job,))


def repair_selected(c, key, tracks, scope, status, proof, keys, now, limit):
    """An explicit, atomic selection never opts in to future playlist updates."""
    audit, plan = inspect(c, key, tracks, scope, status, selective=True)
    check(audit["proof"] and proof == audit["proof"] and all(uid in plan for uid in keys),
          409, "backup_changed")
    busy = c.execute("SELECT COUNT(*) FROM jobs WHERE state IN ('waiting','working')").fetchone()[0]
    check(busy + len(keys) <= limit, 409, "queue_full")
    jobs = _jobs(c, keys)
    for uid in keys:
        insert(c, tracks[uid], now, retry=jobs.get(uid))
    if status["state"] == "active":
        # Do not re-queue a cancelled selection on the next incremental check.
        # Unselected new songs still belong to that separate opt-in.
        c.executemany("INSERT OR IGNORE INTO playlist_known(playlist,track) VALUES(?,?)",
                      ((key, uid) for uid in keys))
    # Even after cancelling every selected job the previous proof cannot
    # authorize its replay. Leave legacy whole-list proofs unaffected.
    c.execute("INSERT OR REPLACE INTO options VALUES('nas_selection_nonce',?)", (secrets.token_hex(16),))


def confirm(c, key, tracks, scope, status, proof):
    audit, plan = inspect(c, key, tracks, scope, status)
    check(plan and audit["proof"] and proof == audit["proof"], 409, "backup_changed")
    c.executemany("INSERT INTO playlist_repairs(playlist,track,expected) VALUES(?,?,?)",
                  ((key, uid, expected) for uid, expected in plan.items()))


def mirror(c, key, tracks, scope, status, delta, now, limit, *, mirror_ready):
    """A new opt-in covers the initial gaps and unseen additions, never a recurring repair."""
    scan = status["catalog"]
    check(status["mirroring"] and scan["usable"] and scan["capable"] and scan["online"],
          409, "backup_changed")
    groups, jobs = _compare(c, key, tracks, scope, scan)
    plan = []
    review = 0
    for uid, (group, detail) in groups.items():
        # Only the initial confirmation can retry an old, clearly transient
        # failure or replace a receipt that predates this complete scan.
        retry = status["preparing"] and (group == "removed" or
                                         (group == "failed" and detail in ("timeout", "engine")))
        if uid in delta and (group == "missing" or retry):
            plan.append((key, uid, _version(jobs.get(uid))))
        elif group in ("manual", "verify", "failed", "removed"):
            review += 1
    c.executemany("INSERT INTO playlist_repairs(playlist,track,expected,mirror) VALUES(?,?,?,1)", plan)
    # Recheck old overflow against account and file evidence too. A matching
    # job version alone cannot make a now-foreign task eligible for retry.
    eligible = {uid for uid, (group, _) in groups.items() if group == "deferred"}
    eligible.update(uid for _, uid, _ in plan)
    added, left = _drain(c, key, tracks, now, limit, jobs, eligible, mirror_ready=mirror_ready)
    return added, len(delta - eligible), left, review


def drain(c, key, tracks, now, limit):
    if not c.execute("SELECT 1 FROM playlist_repairs WHERE playlist=?", (key,)).fetchone():
        return 0, 0
    found, ambiguous = matches(c, tracks, review=True)
    eligible = tracks.keys() - found.keys() - ambiguous.keys()
    return _drain(c, key, tracks, now, limit, _jobs(c, tracks), eligible)


def _drain(c, key, tracks, now, limit, jobs, eligible, *, mirror_ready=False):
    """Continue only approved, unchanged entries within the shared active queue cap."""
    rows = c.execute("SELECT track,expected,mirror FROM playlist_repairs WHERE playlist=? "
                     "ORDER BY mirror,track", (key,)).fetchall()
    if not rows:
        return 0, 0
    room = limit - c.execute("SELECT COUNT(*) FROM jobs WHERE state IN ('waiting','working')").fetchone()[0]
    added = 0
    for uid, expected, mirror_job in rows:
        job = jobs.get(uid)
        if uid in eligible and _version(job) == expected:
            # Only new mirror requests depend on controlled audio. Preserve
            # their consent without reserving a shared slot until it is ready.
            if added >= room or (mirror_job and not mirror_ready):
                continue
            insert(c, tracks[uid], now, retry=job, mirror=mirror_job)
            added += 1
        c.execute("DELETE FROM playlist_repairs WHERE playlist=? AND track=?", (key, uid))
    left = c.execute("SELECT COUNT(*) FROM playlist_repairs WHERE playlist=?", (key,)).fetchone()[0]
    return added, left
