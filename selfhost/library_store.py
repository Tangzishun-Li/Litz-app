"""Single-owner encrypted library. DeviceAccess authenticates every phone operation.
The optional second server can only fetch committed ciphertext and acknowledge copies.
All paths use content hashes, never filenames sent by a phone.
"""
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import tempfile
import threading
import time

CHUNK = 512 * 1024
MAX_ITEM = 1024**3
LIMIT = 6 * 1024**3
RESERVE = 1024**3
HISTORY = 5
ID = r"[0-9a-f]{64}"
UPLOAD = re.compile(r"/library/put/("+ID+r")/([0-9]{1,4})")
DOWNLOAD = re.compile(r"/library/get/("+ID+r")/([0-9]{1,4})")
LOCK = threading.Lock()


class Invalid(Exception):
    def __init__(self, status=400):
        self.status = status


def check(condition, status=400):
    if not condition:
        raise Invalid(status)


def valid(value):
    return isinstance(value, str) and re.fullmatch(ID, value)


def atomic(file, raw):
    fd, name = tempfile.mkstemp(dir=file.parent)
    try:
        with os.fdopen(fd, "wb") as out:
            out.write(raw)
            out.flush()
            os.fsync(out.fileno())
        os.replace(name, file)
    finally:
        Path(name).unlink(missing_ok=True)


def encode(record):
    return json.dumps(record, separators=(",", ":")).encode("ascii")


def sha(file):
    d = hashlib.sha256()
    with file.open("rb") as stream:
        for block in iter(lambda: stream.read(CHUNK), b""):
            d.update(block)
    return d.hexdigest()


def state(root):
    file = root / "editions.json"
    if not file.exists():
        return {"history": [], "copied": "", "at": 0}
    return json.loads(file.read_bytes())


def index(records):
    return {name: size for r in records for name, size in r["objects"].items()}


def summary(v):
    history = v["history"]
    return dict(head=history[0]["head"] if history else "", block=CHUNK,
                copies=v.get("copied", ""), copiedAt=v.get("at", 0), limit=LIMIT,
                versions=[dict(head=r["head"], at=r["at"], size=r["objects"][r["head"]],
                               files=len(r["objects"])-1, bytes=sum(r["objects"].values()))
                          for r in history])


def usage(root, v):
    # Keep interrupted uploads for two days. Remove only unreferenced store-owned
    # data. Never remove the current edition, even when space is exhausted.
    keep = index(v["history"])
    total = 0
    for file in root.iterdir():
        if re.fullmatch(ID+r"\.size", file.name):
            if file.stat().st_mtime < time.time()-172800:
                file.unlink()
            continue
        if not re.fullmatch(ID+r"\.(blob|part)", file.name):
            continue
        stat = file.stat()
        if file.stem not in keep and stat.st_mtime < time.time()-172800:
            file.unlink()
        else:
            total += stat.st_size
    return total


def begin(root, data, editions):
    key, size = data.get("id"), data.get("size")
    check(valid(key) and type(size) is int and 1 <= size <= MAX_ITEM)
    complete = root / (key+".blob")
    if complete.exists():
        check(complete.stat().st_size == size, 409)
        os.utime(complete, None)
        return dict(offset=size, complete=True)
    part = root / (key+".part")
    start = part.stat().st_size if part.exists() else 0
    if start > size or (start != size and start % CHUNK != 0):
        part.unlink()
        start = 0
    check(usage(root, editions)+size-start <= LIMIT, 507)
    check(shutil.disk_usage(root).free >= RESERVE + size-start, 507)
    if not part.exists():
        start = 0
    elif start == size:
        if sha(part) == key:
            os.replace(part, complete)
            (root / (key+".size")).unlink(missing_ok=True)
            return dict(offset=size, complete=True)
        part.unlink()
        start = 0
    atomic(root / (key+".size"), str(size).encode())
    return dict(offset=start, complete=False)


def write(root, match, block):
    key, number = match[1], int(match[2])
    part, expected = root / (key+".part"), root / (key+".size")
    check(expected.is_file(), 409)
    size = int(expected.read_text())
    start = number * CHUNK
    check(0 <= start < size and len(block) == min(CHUNK, size-start))
    check((part.stat().st_size if part.exists() else 0) == start, 409)
    if start == 0:
        check(usage(root,state(root)) + size <= LIMIT, 507)
    check(shutil.disk_usage(root).free > RESERVE + len(block), 507)
    with part.open("ab") as stream:
        stream.write(block)
        stream.flush()
        os.fsync(stream.fileno())
    at = start+len(block)
    if at == size:
        check(usage(root,state(root)) <= LIMIT, 507)
        if sha(part) != key:
            part.unlink()
            expected.unlink()
            raise Invalid(422)
        os.replace(part,root / (key+".blob"))
        expected.unlink()
    return dict(offset=at,complete=at==size)


def publish(root, data, v):
    expected = summary(v)["head"]
    check(isinstance(data.get("base"),str) and data["base"] == expected,409)
    head, names = data.get("head"), data.get("files")
    check(valid(head) and isinstance(names,list) and len(names)<=4096)
    check(all(valid(item) for item in names))
    check(len(names)==len(set(names)) and head not in names)
    objects = {}
    for key in [head]+names:
        obj = root / (key+".blob")
        check(obj.is_file(),409)
        objects[key] = obj.stat().st_size
    check(objects[head] <= 64*1024**2 and sum(objects.values()) <= LIMIT,413)
    new = dict(head=head,at=int(time.time()),objects=objects)
    # A publish, even of a previous head in the same second, invalidates
    # outstanding exports. This local marker never enters history or the replica.
    v = dict(v, publication=secrets.token_hex(16))
    v["history"] = [new] + [e for e in v["history"] if e["head"]!=head][:HISTORY-1]
    atomic(root/"editions.json",encode(v))
    return summary(v)


def read(root, match, v):
    key, offset = match[1], int(match[2])*CHUNK
    check(key in index(v["history"]),404)
    file = root / (key+".blob")
    check(file.is_file() and offset<file.stat().st_size,404)
    with file.open("rb") as f:
        f.seek(offset)
        return f.read(CHUNK)


def mirror_allowed(base, auth):
    file = base/"library-copy.sha256"
    if not file.is_file() or not re.fullmatch(r"Bearer [a-f0-9]{64}",auth):
        return False
    return hmac.compare_digest(file.read_text().strip(),hashlib.sha256(auth[7:].encode()).hexdigest())


def route(base, path, method="GET", body=b"", copy_auth=None):
    """Return status and a dict or bytes. Never pass unverified phone input here."""
    try:
        if copy_auth is not None:
            check(mirror_allowed(base, copy_auth),401)
        root = base / "library-v1"
        root.mkdir(mode=0o700,exist_ok=True)
        with LOCK:
            v = state(root)
            if method=="GET" and (m:=DOWNLOAD.fullmatch(path)):
                return 200, read(root,m,v)
            if copy_auth is not None:
                if method=="GET" and path=="/library/manifest":
                    return 200, {"history":v["history"]}
                if method=="POST" and path=="/library/ack":
                    check(len(body)<=128)
                    head=json.loads(body)["head"]
                    check(valid(head) and head==summary(v)["head"],409)
                    v.update(copied=head,at=int(time.time()))
                    atomic(root/"editions.json",encode(v))
                    return 200, {"ok":True}
                raise Invalid(404)
            if method=="GET" and path=="/library/status":
                return 200, summary(v)
            if method=="POST":
                if (m:=UPLOAD.fullmatch(path)):
                    return 200, write(root,m,body)
                check(len(body)<=CHUNK,413)
                data=json.loads(body)
                check(isinstance(data,dict))
                if path=="/library/begin":
                    return 200,begin(root,data,v)
                if path=="/library/publish":
                    return 200,publish(root,data,v)
            raise Invalid(404)
    except Invalid as error:
        return error.status,None
    except (ValueError,KeyError,TypeError,OverflowError,RecursionError):
        return 400,None
    except OSError:
        return 503,None
