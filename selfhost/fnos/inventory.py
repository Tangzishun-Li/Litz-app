"""One requested snapshot of the two music mounts. Never follows a link or uploads a path."""
import json
import os
from pathlib import Path
import re
import stat
import time
from urllib.error import HTTPError

TYPES = frozenset("mp3 aac flac wav ape m4a m4b opus ogg oga wma aiff aif alac webm dsf dff".split())
ROOTS = (Path("/library"), Path("/collection"))
MAX_TAG = 256 * 1024


def _safe(value):
    text = " ".join(str(value).replace("\x00", " ").encode("utf8", "ignore").decode().split())
    if "://" in text or text.startswith(("/", "\\")) or re.match(r"^[a-zA-Z]:[\\/]", text):
        return ""
    return re.sub(r"[\x00-\x1f\x7f]", "", text)[:96]


def _synch(b):
    if len(b) != 4 or any(i > 127 for i in b):
        raise ValueError()
    return (b[0] << 21) + (b[1] << 14) + (b[2] << 7) + b[3]


def _id3(stream):
    head = stream.read(6)
    version = head[3]
    if version not in (2, 3, 4) or head[5] & 0xc0:
        return {}
    remaining = _synch(stream.read(4))
    names = {b"TIT2": "title", b"TT2": "title", b"TPE1": "artist", b"TP1": "artist",
             b"TALB": "album", b"TAL": "album"}
    out = {}
    for _ in range(80):
        length = 6 if version == 2 else 10
        if remaining < length:
            break
        f = stream.read(length)
        if len(f) != length or not f[0]:
            break
        key, raw = (f[:3], f[3:6]) if version == 2 else (f[:4], f[4:8])
        n = _synch(raw) if version == 4 else int.from_bytes(raw, "big")
        remaining -= length + n
        if n <= 0 or remaining < 0:
            break
        if key not in names or n > 4096:
            stream.seek(n, 1)
            continue
        body = stream.read(n)
        if body and body[0] < 4:
            enc = ("latin1", "utf-16", "utf-16-be", "utf8")[body[0]]
            try:
                out[names[key]] = _safe(body[1:].decode(enc, "replace"))
            except UnicodeError:
                pass
        if len(out) == 3:
            break
    return out


def _comments(raw):
    def num(i):
        if i + 4 > len(raw):
            raise ValueError()
        return int.from_bytes(raw[i:i+4], "little")
    offset = 4 + num(0)
    entries = min(num(offset), 128)
    offset += 4
    result = {}
    for _ in range(entries):
        n = num(offset)
        offset += 4
        if offset + n > len(raw):
            break
        if n < 4096:
            field, _, value = raw[offset:offset+n].partition(b"=")
            if field.upper() in (b"TITLE", b"ARTIST", b"ALBUM"):
                result.setdefault(field.decode("ascii").lower(), _safe(value.decode("utf8", "ignore")))
        offset += n
    return result


def tags(stream):
    try:
        signature = stream.read(4)
        if signature.startswith(b"ID3"):
            stream.seek(0)
            return _id3(stream)
        if signature == b"fLaC":
            for _ in range(32):
                header = stream.read(4)
                if len(header) < 4:
                    break
                size = int.from_bytes(header[1:], "big")
                if (header[0] & 127) == 4 and size <= MAX_TAG:
                    return _comments(stream.read(size))
                if header[0] & 128:
                    break
                stream.seek(size, 1)
    except (OSError, ValueError, OverflowError, IndexError):
        pass
    return {}


def describe(stream, stem, fmt, size):
    meta = tags(stream)
    name = re.sub(r" \[[a-f0-9]{12}\]$", "", stem)
    artist, separator, title = name.partition(" - ")
    if not separator:
        title, artist = name, ""
    return [meta.get("title") or _safe(title) or "未命名",
            meta.get("artist") or _safe(artist), meta.get("album", ""), fmt, size]


def walk(roots, counters, deadline, markers=False):
    def skip(_):
        counters["skipped"] += 1
    for root in roots:
        if not root.is_dir() or root.is_symlink():
            if root == roots[0]:
                raise OSError("music directory unavailable")
            continue
        # fwalk on fnOS supplies a stable directory handle for each file. The portable
        # branch is only used on hosts without fwalk, such as a local Windows test.
        it = (os.fwalk(root, follow_symlinks=False, onerror=skip) if hasattr(os, "fwalk")
              else ((a, b, c, None) for a, b, c in os.walk(root, followlinks=False, onerror=skip)))
        for parent, dirs, files, directory in it:
            if time.monotonic() > deadline:
                raise TimeoutError()
            dirs[:] = sorted(d for d in dirs if not d.startswith((".", "@", "#")) and
                             not (Path(parent) / d).is_symlink())
            if len(Path(parent).relative_to(root).parts) >= 20:
                dirs.clear()
            for f in sorted(files):
                if f.startswith((".", "@", "#")):
                    continue
                stem, _, fmt = f.rpartition(".")
                fmt = fmt.lower()
                if not stem or fmt not in TYPES:
                    continue
                if time.monotonic() > deadline:
                    raise TimeoutError()
                try:
                    if directory is not None:
                        flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
                        info = os.stat(f, dir_fd=directory, follow_symlinks=False)
                        if not stat.S_ISREG(info.st_mode):
                            continue
                        opened = os.fdopen(os.open(f, flags, dir_fd=directory), "rb")
                    else:
                        path = Path(parent) / f
                        if path.is_symlink() or not path.is_file():
                            continue
                        opened = path.open("rb")
                    with opened as stream:
                        info = os.fstat(stream.fileno())
                        if not stat.S_ISREG(info.st_mode) or not 0 < info.st_size <= 2**44:
                            skip(None)
                            continue
                        song = describe(stream, stem, fmt, info.st_size)
                        if markers and root == roots[0] and info.st_size >= 1024:
                            tag = re.fullmatch(r".+ - .+ \[([0-9a-f]{12})\]", stem)
                            if tag:
                                song.append(tag[1])
                    yield song
                except OSError:
                    skip(None)


def publish(claim, token, call, roots=ROOTS):
    ticket = claim.get("scan")
    if not isinstance(ticket, str) or not re.fullmatch("[a-f0-9]{32}", ticket):
        raise ValueError("invalid ticket")
    limit = min(20000, max(1, int(claim.get("limit", 20000))))
    count = 0
    stats = {"skipped": 0, "truncated": False}
    batch = []
    length = 0

    def flush():
        nonlocal count, length
        if not batch:
            return
        answer = call("catalog", {"scan": ticket, "offset": count, "items": list(batch)}, token)
        count += len(batch)
        if answer.get("next") != count:
            raise ValueError("bad offset")
        batch.clear()
        length = 0

    try:
        for item in walk(roots, stats, time.monotonic() + 1680, claim.get("markers") is True):
            if count + len(batch) >= limit:
                stats["truncated"] = True
                break
            size = len(json.dumps(item, ensure_ascii=False, separators=(",", ":")).encode()) + 1
            if length + size > 3900 or len(batch) >= 90:
                flush()
            batch.append(item)
            length += size
        flush()
        call("catalog", dict(scan=ticket, offset=count, end=True, **stats), token)
        return count
    except HTTPError as exc:
        if exc.code == 409:  # cancelled by the phone
            return None
        if exc.code == 401:
            raise
    except (OSError, ValueError):
        pass
    try:
        call("catalog", dict(scan=ticket, failed=True), token)
    except HTTPError as exc:
        if exc.code != 409:
            raise
    return None
