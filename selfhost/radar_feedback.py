"""Optional RSS radar feedback. Only the signed gateway writes the owner's journal.

Use a private setgid directory with a trusted read-only group on POSIX. Publish
journal.json via its parent directory so replacements are visible to readers.
Only this file needs to be readable by the selection service. It must supply
its own trusted owner and original profile to combined() on every selection.
"""
from contextlib import contextmanager, nullcontext
from copy import deepcopy
from datetime import date, datetime, timedelta, timezone
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import stat
import tempfile
import threading
import time

JOURNAL = "journal.json"
MAX_PROFILE = 1024 * 1024
MAX_JOURNAL = 4 * 1024 * 1024
MAX_EVENTS = 10000
DAY_ZONE = timezone(timedelta(hours=8))
_WRITE_LOCK = threading.Lock()
_UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
_VERSION = re.compile(r"[0-9a-f]{64}")
_REPO = re.compile(r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?/[A-Za-z0-9_.-]{1,100}")
_READ = {"account", "action", "repo"}
_RATE = _READ | {"version", "eventId", "topic"}
_EVENT = {"version", "eventId", "date", "example", "topic"}
_MAX_TOPICS = 8
_MAX_NOTE = 240
_BAD_DATA = (ValueError, TypeError, KeyError, RecursionError, OverflowError)


class _OwnerChanged(ValueError):
    pass


class _Conflict(ValueError):
    pass


def _require(condition):
    if not condition:
        raise ValueError("invalid radar data")


def _object(pairs):
    result = dict(pairs)
    _require(len(result) == len(pairs))
    return result


def _decode(raw):
    value = json.loads(raw.decode("utf-8-sig"), object_pairs_hook=_object)
    _require(isinstance(value, dict))
    return value


def _encode(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"),
                      allow_nan=False).encode("utf-8")


def _digest(value):
    return sha256(_encode(value)).hexdigest()


def _read(path, limit):
    # Reject links, directories and special files, including broken links.
    try:
        info = path.lstat()
    except FileNotFoundError:
        return None
    _require(stat.S_ISREG(info.st_mode) and info.st_size <= limit)
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    with os.fdopen(os.open(path, flags | getattr(os, "O_BINARY", 0)), "rb") as stream:
        _require(stat.S_ISREG(os.fstat(stream.fileno()).st_mode))
        raw = stream.read(limit + 1)
    _require(len(raw) <= limit)
    return _decode(raw)


def _text(value, limit):
    return (isinstance(value, str) and 0 < len(value) <= limit
            and value.isprintable() and value.strip() == value)


def _repo(value):
    return (isinstance(value, str) and _REPO.fullmatch(value)
            and "--" not in value.split("/")[0] and value.split("/")[1] not in (".", "..")
            and not value.lower().endswith(".git"))


def _owner(account, actual):
    if not _text(account, 128) or actual != account:
        raise _OwnerChanged()


def _verify(account, current):
    if current is not None:
        try:
            actual = current()
        except Exception:
            # A missing or malformed RSS config cannot confirm the active owner.
            raise _OwnerChanged() from None
        _owner(account, actual)


def _still_active(folder, profile, account, current):
    active = _read(folder / "profile.json", MAX_PROFILE)
    if active is None or "account" not in active:
        raise _Conflict()
    _owner(account, active["account"])
    if active != profile:
        raise _Conflict()
    _verify(account, current)


def _score(value):
    return type(value) is int and 1 <= value <= 10


def _vote(row):
    if "rating" in row:
        _require("signal" not in row and _score(row["rating"]))
        return "rating"
    _require(row.get("signal") in ("like", "dislike"))
    return "signal"


def _validate_identity(row):
    _require(_text(row["eventId"], 36) and _UUID.fullmatch(row["eventId"]))
    _require(_text(row["version"], 64) and _VERSION.fullmatch(row["version"]))


def _validate_change(row, keys):
    _require(set(row) == keys | {_vote(row)})
    _require(_text(row["topic"], 64))
    _validate_identity(row)


def _validate_feedback(row, keys):
    # Never let a legacy score endpoint carry a note. Batch feedback is an
    # explicit, single consent for these named topics and the optional text.
    _require(set(row) in (keys, keys | {"note"}))
    _validate_identity(row)
    changes = row["changes"]
    _require(isinstance(changes, dict) and len(changes) <= _MAX_TOPICS)
    _require(all(_text(k, 64) and _score(v) for k, v in changes.items()))
    _require(bool(changes) or "note" in row)
    if "note" in row:
        note = row["note"]
        _require(isinstance(note, str) and 1 <= len(note) <= _MAX_NOTE and note == note.strip())
        _require(all(ch.isprintable() or ch == "\n" for ch in note))


def _request(body, account):
    _require(isinstance(body, bytes) and len(body) <= 4096)
    row = _decode(body)
    _require(_repo(row.get("repo")))
    if row.get("action") == "read":
        _require(set(row) == _READ)
    elif row.get("action") == "feedback":
        _validate_feedback(row, (_RATE - {"topic"}) | {"changes"})
    else:
        _require(row.get("action") == "rate")
        _validate_change(row, _RATE)
    _owner(account, row["account"])
    return row


def _apply(levels, row):
    _require(isinstance(row, dict))
    if "changes" in row:
        changes = row["changes"]
        _require(isinstance(changes, dict) and all(k in levels and _score(v) for k, v in changes.items()))
        previous = {k: levels[k] for k in changes}
        levels.update(changes)
        return previous
    _require(row.get("topic") in levels)
    topic = row["topic"]
    previous = levels[topic]
    if _vote(row) == "rating":
        levels[topic] = row["rating"]
    else:
        change = 1 if row["signal"] == "like" else -1
        levels[topic] = min(10, max(1, previous + change))
    return previous


def _levels(base, account):
    _require(isinstance(base, dict))
    _owner(account, base.get("account", account))
    topics = base["topics"]
    _require(isinstance(topics, list) and 1 <= len(topics) <= 64)
    _require(all(_text(topic, 64) for topic in topics) and len(set(topics)) == len(topics))
    _require(_score(base["default"]) and isinstance(base["feedback"], list))
    result = dict.fromkeys(topics, base["default"])
    for row in base["feedback"]:
        _require(isinstance(row, dict) and "changes" not in row)
        _apply(result, row)
    return result


def _journal(folder, account):
    data = _read(folder / JOURNAL, MAX_JOURNAL)
    if data is None:
        return []
    _require(set(data) == {"schema", "account", "events", "checksum"})
    _owner(account, data["account"])
    _require(type(data["schema"]) is int and data["schema"] in (1, 2))
    events = data["events"]
    _require(isinstance(events, list) and len(events) <= MAX_EVENTS)
    checksum = data.pop("checksum")
    _require(_digest(data) == checksum)
    seen = set()
    for row in events:
        _require(isinstance(row, dict))
        if "changes" in row:
            _require(data["schema"] == 2)
            _validate_feedback(row, (_EVENT - {"topic"}) | {"changes"})
        else:
            _validate_change(row, _EVENT)
        _require(_repo(row["example"]) and row["eventId"] not in seen)
        _require(date.fromisoformat(row["date"]).isoformat() == row["date"])
        seen.add(row["eventId"])
    return events


def combined(folder: Path, account: str, base: dict) -> dict:
    """Append events to the original profile. An empty directory means no votes yet."""
    try:
        _require(folder.is_dir() and not folder.is_symlink())
        levels = _levels(base, account)
        result = deepcopy(base)
        # Keep the numeric projection compatible with existing sampling. Only
        # explicitly submitted notes enter the separate, bounded selection input.
        result.pop("selectionNotes", None)
        notes = {}
        for event in _journal(folder, account):
            _apply(levels, event)
            if "changes" not in event:
                result["feedback"].append({k: v for k, v in event.items() if k not in ("version", "eventId")})
                continue
            for topic, score in event["changes"].items():
                result["feedback"].append(dict(date=event["date"], example=event["example"],
                                               topic=topic, rating=score))
            if "note" in event:
                repo = event["example"].lower()
                notes.pop(repo, None)
                notes[repo] = dict(repo=event["example"], note=event["note"])
        if notes:
            result["selectionNotes"] = list(notes.values())[-12:]
        return result
    except (OSError, *_BAD_DATA):
        raise ValueError("radar feedback unavailable") from None


def _suggestion(folder, account, repo, levels):
    data = _read(folder / "suggestions.json", MAX_PROFILE)
    if data is None or data.get("account") != account:
        return ""
    return _suggested_topic(data["repos"], repo, levels)


def _suggested_topic(repos, repo, levels):
    _require(isinstance(repos, dict))
    matches = [topic for key, topic in repos.items() if key.lower() == repo.lower()]
    return matches[0] if len(matches) == 1 and isinstance(matches[0], str) and matches[0] in levels else ""


@contextmanager
def _writer(folder):
    # Keep this lock on a stable inode. The journal inode changes at each commit.
    path = folder / ".writer.lock"
    with _WRITE_LOCK:
        _require(not path.is_symlink())
        flags = os.O_CREAT | os.O_RDWR | getattr(os, "O_NOFOLLOW", 0)
        fd = os.open(path, flags, 0o600)
        try:
            _require(stat.S_ISREG(os.fstat(fd).st_mode))
            if os.name == "nt":
                import msvcrt
                msvcrt.locking(fd, msvcrt.LK_LOCK, 1)
            else:
                import fcntl
                fcntl.flock(fd, fcntl.LOCK_EX)
            yield
        finally:
            os.close(fd)


def _publish(folder, account, events, profile, current):
    # Old readers fail closed on an unfamiliar journal instead of rewriting it.
    schema = 2 if any("changes" in event for event in events) else 1
    data = {"schema": schema, "account": account, "events": events}
    data["checksum"] = _digest(data)
    raw = _encode(data)
    _require(len(events) <= MAX_EVENTS and len(raw) <= MAX_JOURNAL)
    temp = tempfile.NamedTemporaryFile(dir=folder, prefix=".pending-", delete=False)
    try:
        with temp:
            temp.write(raw)
            temp.flush()
            if os.name == "posix":
                # mkstemp inherits the setgid directory's group, even with umask 077.
                os.fchmod(temp.fileno(), 0o640)
            os.fsync(temp.fileno())
        for attempt in range(6):
            _still_active(folder, profile, account, current)
            try:
                os.replace(temp.name, folder / JOURNAL)
                break
            except PermissionError:
                # A short-lived Windows reader can hold a non-delete-sharing handle.
                if os.name != "nt" or attempt == 5:
                    raise
                time.sleep(0.02)
        if os.name == "posix":
            fd = os.open(folder, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)
    finally:
        Path(temp.name).unlink(missing_ok=True)


def _respond(folder, account, row, profile, current):
    levels = _levels(profile, account)
    events = _journal(folder, account)
    repo = row["repo"]
    result = {"schema": 1, "account": account, "repo": repo, "levels": levels,
              "suggested": _suggestion(folder, account, repo, levels), "feedbackV2": True}
    writing = row["action"] != "read"
    # A retry must match the most recent event AND its exact precondition. Once
    # another event or a profile change intervenes, the client needs a fresh read.
    retry = writing and any(event["eventId"] == row["eventId"] for event in events)
    before = events[:-1] if retry else events
    for event in before:
        _apply(levels, event)
    version = _digest([profile, before])
    if writing:
        if row["version"] != version:
            raise _Conflict()
        if row["action"] == "feedback":
            if any(k not in levels or levels[k] == value for k, value in row["changes"].items()):
                return 400, {"code": "radar_request"}
            event = {k: row[k] for k in ("changes", "eventId", "version", "note") if k in row}
        else:
            if row["topic"] not in levels:
                return 400, {"code": "radar_request"}
            event = {k: row[k] for k in ("topic", "eventId", "version", _vote(row))}
        event["example"] = repo
        event["date"] = events[-1]["date"] if retry else datetime.now(DAY_ZONE).date().isoformat()
        if retry and events[-1] != event:
            raise _Conflict()
        previous = _apply(levels, event)
        if not retry:
            events.append(event)
            _publish(folder, account, events, profile, current)
        version = _digest([profile, events])
        if row["action"] == "feedback":
            note_digest = sha256(row["note"].encode("utf-8")).hexdigest() if "note" in row else ""
            result.update(eventId=row["eventId"], changes=row["changes"],
                          previousLevels=previous, noteSha256=note_digest)
        else:
            result.update(eventId=row["eventId"], topic=row["topic"], previous=previous,
                          rating=levels[row["topic"]])
    _still_active(folder, profile, account, current)
    result["version"] = version
    return 200, result


def handle(folder: Path, account: str, body: bytes, *, current=None) -> tuple[int, dict]:
    """Use the authenticated RSS owner, never the request body, to select a profile."""
    try:
        if not folder.is_dir() or folder.is_symlink():
            return 404, {"code": "radar_unavailable"}
        try:
            row = _request(body, account)
        except _OwnerChanged:
            raise
        except _BAD_DATA:
            return 400, {"code": "radar_request"}
        _verify(account, current)
        profile = _read(folder / "profile.json", MAX_PROFILE)
        if not profile or "account" not in profile:
            return 404, {"code": "radar_unavailable"}
        _owner(account, profile["account"])
        with _writer(folder) if row["action"] != "read" else nullcontext():
            return _respond(folder, account, row, profile, current)
    except _OwnerChanged:
        return 409, {"code": "rss_account"}
    except _Conflict:
        return 409, {"code": "radar_conflict"}
    except (OSError, *_BAD_DATA):
        return 503, {"code": "radar_unavailable"}
