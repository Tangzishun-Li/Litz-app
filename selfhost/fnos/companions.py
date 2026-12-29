"""Optional local lyrics and artwork for a completed fnOS delivery. No network I/O."""
from contextlib import contextmanager
import os
from pathlib import Path
import re
import secrets
import stat


LOCAL = Path("/config/companions")
EXTENSIONS = {"lyrics": (".lrc", ".txt"), "cover": (".jpg", ".jpeg", ".png")}
LIMIT = {"lyrics": 256 << 10, "cover": 4 << 20}
MAX_TAG = 12 << 20
ENCODINGS = ("latin1", "utf-16", "utf-16-be", "utf-8")


def _lyrics(data, encoding=None):
    if len(data) > LIMIT["lyrics"]:
        raise ValueError()
    if encoding is None:
        encoding = "utf-16" if data.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig"
    text = data.decode(encoding).rstrip("\0")
    encoded = text.encode("utf-8")
    if (not text.strip() or len(encoded) > LIMIT["lyrics"]
            or re.search(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]", text)):
        raise ValueError()
    timed = re.search(r"\[[0-9]{1,3}:[0-5][0-9](?:[.:][0-9]{1,3})?\]", text)
    return (".lrc" if timed else ".txt"), encoded


def _cover(data):
    # Trust neither a tag's MIME type nor an optional input filename. Check
    # container boundaries without decompressing untrusted pixels.
    if len(data) > LIMIT["cover"]:
        raise ValueError()
    if len(data) >= 16 and data.startswith(b"\xff\xd8\xff") and data.endswith(b"\xff\xd9"):
        return ".jpg", data
    if (len(data) >= 45 and data.startswith(b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR")
            and data.endswith(b"\0\0\0\0IEND\xae\x42\x60\x82")):
        return ".png", data
    raise ValueError()


def _read(stream, count):
    data = stream.read(count)
    if len(data) != count:
        raise ValueError()
    return data


def _synch(raw):
    if len(raw) != 4 or any(n > 127 for n in raw):
        raise ValueError()
    return sum(n << shift for n, shift in zip(raw, (21, 14, 7, 0)))


def _after_description(data, start, encoding):
    width = 2 if encoding in (1, 2) else 1
    for pos in range(start, min(len(data), start + 4096), width):
        if data[pos:pos+width] == bytes(width):
            return data[pos+width:]
    raise ValueError()


def _id3_frame(data, kind, version):
    if len(data) < 5 or data[0] >= len(ENCODINGS):
        raise ValueError()
    if kind == "lyrics":
        # USLT/ULT: encoding, language, terminated descriptor, lyric text.
        body = _after_description(data, 4, data[0])
        encoding = ENCODINGS[data[0]]
        if encoding == "utf-16" and not body.startswith((b"\xff\xfe", b"\xfe\xff")):
            # Some writers supply the byte order only on the descriptor.
            if data[4:6] not in (b"\xff\xfe", b"\xfe\xff"):
                raise ValueError()
            body = data[4:6] + body
        return _lyrics(body, encoding)
    # PIC has a three-byte format, APIC has a terminated MIME type.
    pos = 4 if version == 2 else data.index(b"\0", 1, 256) + 1
    if pos >= len(data):
        raise ValueError()
    if data[pos] not in (0, 3):  # generic picture or front cover
        return None
    return _cover(_after_description(data, pos + 1, data[0]))


def _id3(stream, head, size, kind):
    version = head[3]
    end = 10 + _synch(head[6:])
    if version not in (2, 3, 4) or head[5] & 0xc0 or end > min(size, MAX_TAG):
        raise ValueError()
    wanted = (b"USLT", b"ULT") if kind == "lyrics" else (b"APIC", b"PIC")
    header_size = 6 if version == 2 else 10
    for _ in range(256):
        if stream.tell() + header_size > end:
            return None
        header = _read(stream, header_size)
        if not header[0]:
            return None
        name, raw = (header[:3], header[3:6]) if version == 2 else (header[:4], header[4:8])
        count = _synch(raw) if version == 4 else int.from_bytes(raw, "big")
        if not count or stream.tell() + count > end:
            raise ValueError()
        if name not in wanted:
            stream.seek(count, os.SEEK_CUR)
            continue
        if (version != 2 and header[9]) or count > LIMIT[kind] + 8192:
            raise ValueError()
        result = _id3_frame(_read(stream, count), kind, version)
        if result:
            return result
    raise ValueError()


def _flac_block(stream, end, kind):
    def number(order):
        if stream.tell() + 4 > end:
            raise ValueError()
        return int.from_bytes(_read(stream, 4), order)

    if kind == "lyrics":
        stream.seek(number("little"), os.SEEK_CUR)  # vendor string
        entries = number("little")
        if entries > 1024:
            raise ValueError()
        for _ in range(entries):
            count = number("little")
            if stream.tell() + count > end:
                raise ValueError()
            prefix = _read(stream, min(count, 32))
            field, sep, value = prefix.partition(b"=")
            if sep and field.upper() in (b"LYRICS", b"UNSYNCEDLYRICS", b"SYNCEDLYRICS"):
                if count > LIMIT[kind] + 32:
                    raise ValueError()
                return _lyrics(value + _read(stream, count - len(prefix)), "utf-8")
            stream.seek(count - len(prefix), os.SEEK_CUR)
        return None
    if number("big") not in (0, 3):
        return None
    stream.seek(number("big"), os.SEEK_CUR)  # MIME
    stream.seek(number("big") + 16, os.SEEK_CUR)  # description and image geometry
    count = number("big")
    if count > LIMIT[kind] or stream.tell() + count != end:
        raise ValueError()
    return _cover(_read(stream, count))


def _m4a(stream, size, kind):
    # Follow only the standard iTunes metadata hierarchy. Skip mdat (which
    # may precede moov) and all unrelated atoms without loading their bodies.
    stream.seek(0)
    end = size
    field = b"\xa9lyr" if kind == "lyrics" else b"covr"
    for wanted in (b"moov", b"udta", b"meta", b"ilst", field, b"data"):
        for _ in range(256):
            pos = stream.tell()
            if pos == end:
                return None
            if end - pos < 8:
                raise ValueError()
            header = _read(stream, 8)
            length = int.from_bytes(header[:4], "big") or end - pos
            if length == 1:
                if end - pos < 16:
                    raise ValueError()
                length = int.from_bytes(_read(stream, 8), "big")
            if not stream.tell() <= pos + length <= end:
                raise ValueError()
            if header[4:] == wanted:
                end = pos + length
                if wanted == b"meta":
                    stream.seek(4, os.SEEK_CUR)  # version and flags
                break
            stream.seek(pos + length)
        else:
            raise ValueError()
    count = end - stream.tell() - 8
    if not 0 < count <= LIMIT[kind]:
        raise ValueError()
    data_type = int.from_bytes(_read(stream, 8)[:4], "big")
    data = _read(stream, count)
    if kind == "cover":
        return _cover(data)
    if data_type not in (1, 2):
        raise ValueError()
    return _lyrics(data, "utf-8" if data_type == 1 else "utf-16-be")


def _embedded(stream, size, kind):
    stream.seek(0)
    head = _read(stream, 10)
    if head.startswith(b"ID3"):
        return _id3(stream, head, size, kind)
    if head[4:8] == b"ftyp":
        return _m4a(stream, size, kind)
    if not head.startswith(b"fLaC"):
        return None
    stream.seek(4)
    for _ in range(128):
        block = _read(stream, 4)
        end = stream.tell() + int.from_bytes(block[1:], "big")
        if end > min(size, MAX_TAG):
            raise ValueError()
        if block[0] & 127 == (4 if kind == "lyrics" else 6):
            result = _flac_block(stream, end, kind)
            if result:
                return result
        if block[0] & 128:
            return None
        stream.seek(end)
    raise ValueError()


@contextmanager
def _directory(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        yield fd
    finally:
        os.close(fd)


@contextmanager
def _file(directory, name):
    info = os.stat(name, dir_fd=directory, follow_symlinks=False)
    if not stat.S_ISREG(info.st_mode):
        raise ValueError()
    fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
    with os.fdopen(fd, "rb") as stream:
        actual = os.fstat(fd)
        if not stat.S_ISREG(actual.st_mode) or not os.path.samestat(info, actual):
            raise ValueError()
        yield stream, actual.st_size


def _local(directory, stem, kind, *, source=False):
    for ext in EXTENSIONS[kind]:
        try:
            with _file(directory, stem + ext) as (stream, size):
                if source and os.fstat(stream.fileno()).st_nlink != 1:
                    raise ValueError()
                if not 0 < size <= LIMIT[kind]:
                    raise ValueError()
                data = _read(stream, size)
                return _lyrics(data) if kind == "lyrics" else _cover(data)
        except FileNotFoundError:
            continue


def _publish(directory, stem, kind, payload):
    extension, data = payload
    temp = ".pulse-" + secrets.token_hex(12) + ".part"
    fd = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600, dir_fd=directory)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(data)
            stream.flush()
            os.fchmod(fd, 0o644)
            os.fsync(fd)
        try:
            os.link(temp, stem + extension, src_dir_fd=directory, dst_dir_fd=directory, follow_symlinks=False)
        except FileExistsError:
            return "exists" if _local(directory, stem, kind) else "failed"
        return "saved"
    finally:
        os.unlink(temp, dir_fd=directory)


def _one(library, audio, size, stem, key, kind):
    if _local(library, stem, kind):
        return "exists"
    failure = False
    try:
        payload = _embedded(audio, size, kind)
    except (OSError, ValueError, OverflowError):
        payload, failure = None, True
    if not payload:
        try:
            with _directory(LOCAL) as directory:
                payload = _local(directory, key, kind, source=True)
        except FileNotFoundError:
            pass
    if payload:
        return _publish(library, stem, kind, payload)
    return "failed" if failure else "missing"


def save(target, size, key):
    """Use the winning audio file, including after another lease won the link."""
    status = {"lyrics": "failed", "cover": "failed"}
    if not re.fullmatch(r"[a-f0-9]{24}", key) or size < 1024:
        return status
    with _directory(target.parent) as library, _file(library, target.name) as (audio, actual):
        if actual != size:
            return status
        for kind in status:
            try:
                status[kind] = _one(library, audio, size, target.stem, key, kind)
            except (OSError, ValueError, OverflowError):
                status[kind] = "failed"
    return status
