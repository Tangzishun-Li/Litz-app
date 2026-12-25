"""One household per database. No plaintext, gateway keys or shared client secret."""

import base64
from contextlib import closing, contextmanager
from dataclasses import dataclass
from hashlib import sha256
import hmac
import os
from pathlib import Path
import re
import secrets
import sqlite3
import stat
import time

KINDS = frozenset(("book", "position", "playlist", "history", "queue", "favorites",
                   "read", "star", "interest"))
MAX_ROWS = 250_000
MAX_BYTES = 256 << 20  # Encoded boxes, excluding SQLite pages and indexes.
MAX_DEVICES = 16
PAGE = 16
DB_FILE = "sync.sqlite3"
SCHEMA = """
CREATE TABLE space (
    singleton INTEGER PRIMARY KEY CHECK (singleton=1),
    vault TEXT NOT NULL, key_check TEXT, rev INTEGER NOT NULL,
    records INTEGER NOT NULL, bytes INTEGER NOT NULL
);
CREATE TABLE devices (
    device TEXT PRIMARY KEY, owner INTEGER NOT NULL, token_hash BLOB NOT NULL UNIQUE
);
CREATE UNIQUE INDEX single_owner ON devices(owner) WHERE owner=1;
CREATE TABLE codes (
    role TEXT PRIMARY KEY, digest BLOB NOT NULL, expires INTEGER NOT NULL
);
CREATE TABLE objects (
    kind TEXT NOT NULL, key TEXT NOT NULL, base INTEGER NOT NULL, op TEXT NOT NULL UNIQUE,
    box TEXT NOT NULL, rev INTEGER NOT NULL UNIQUE, PRIMARY KEY(kind,key)
);
CREATE INDEX changes ON objects(kind,rev);
CREATE TABLE authority (
    space TEXT PRIMARY KEY, account TEXT NOT NULL, generation INTEGER NOT NULL CHECK(generation>=0)
);
CREATE TABLE revoked_devices (
    device TEXT PRIMARY KEY, generation INTEGER NOT NULL CHECK(generation>=0)
);
PRAGMA user_version = 1;
"""


class Rejected(Exception):
    def __init__(self, status=400, **reply):
        super().__init__()
        self.status, self.reply = status, reply


def ensure(ok, status=400):
    if not ok:
        raise Rejected(status)


def number(value, maximum=(1 << 63) - 1):
    ensure(type(value) is int and 0 <= value <= maximum)
    return value


def matches(value, pattern, status=400):
    ensure(isinstance(value, str) and re.fullmatch(pattern, value), status)
    return value


def kind(value):
    ensure(isinstance(value, str) and value in KINDS)
    return value


def fields(body, *keys):
    ensure(isinstance(body, dict) and body.keys() == set(keys))


def digest(value):
    return sha256(value.encode("ascii")).digest()


def private_path(path, directory):
    info = path.lstat()
    valid = stat.S_ISDIR(info.st_mode) if directory else stat.S_ISREG(info.st_mode) and info.st_nlink == 1
    if not valid or (os.name == "posix" and
                     (info.st_uid != os.geteuid() or info.st_mode & 0o077)):
        raise PermissionError("Use an owner-only storage location")


def reserve(path):
    # sqlite3 creates files using the process umask. Reserve a private file first.
    os.close(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600))


def database_path(state):
    root = Path(state)
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    private_path(root, True)
    return root / DB_FILE


def connect(path):
    conn = sqlite3.connect(path, timeout=4, uri=True)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA trusted_schema=OFF")
    return conn


def new_database(path):
    reserve(path)
    with closing(connect(path)) as db:
        db.executescript(SCHEMA)
        with db:
            vault = secrets.token_hex(16)
            db.execute("INSERT INTO space VALUES(1,?,NULL,0,0,0)", (vault,))
            db.execute("INSERT INTO authority VALUES(?,?,0)", (vault, vault))


def snapshot(source, target):
    """Create a new, credentials-free database. Existing files are never replaced."""
    source, target = Path(source), Path(target)
    private_path(source, False)
    private_path(target.parent, True)
    reserve(target)
    try:
        with closing(connect(target)) as db:
            db.executescript(SCHEMA)
            db.execute("ATTACH DATABASE ? AS src", (source.resolve().as_uri() + "?mode=ro",))
            with db:
                db.execute("BEGIN")
                ensure(db.execute("PRAGMA src.user_version").fetchone()[0] == 1)
                ensure(db.execute("PRAGMA src.quick_check").fetchone()[0] == "ok")
                db.execute("INSERT INTO main.space SELECT * FROM src.space")
                db.execute("INSERT INTO main.objects SELECT * FROM src.objects")
                info = db.execute("SELECT * FROM main.space").fetchone()
                ensure(info is not None and info["key_check"] is not None)
                totals = db.execute("""SELECT count(*),coalesce(sum(length(box)),0),coalesce(max(rev),0)
                                       FROM main.objects""").fetchone()
                ensure(tuple(totals) == (info["records"], info["bytes"], info["rev"]))
    except BaseException:
        target.unlink(missing_ok=True)
        raise


class Vault:
    def __init__(self, state):
        self.path = database_path(state)
        if not self.path.exists():
            new_database(self.path)
        private_path(self.path, False)
        with self.transaction(write=True) as db:
            ensure(db.execute("PRAGMA user_version").fetchone()[0] == 1)
            db.execute("""CREATE TABLE IF NOT EXISTS authority (
                space TEXT PRIMARY KEY, account TEXT NOT NULL,
                generation INTEGER NOT NULL CHECK(generation>=0))""")
            db.execute("""CREATE TABLE IF NOT EXISTS revoked_devices (
                device TEXT PRIMARY KEY,
                generation INTEGER NOT NULL CHECK(generation>=0))""")
            info = db.execute("SELECT vault FROM space WHERE singleton=1").fetchone()
            ensure(info is not None)
            db.execute("INSERT OR IGNORE INTO authority VALUES(?,?,0)",
                       (info["vault"], info["vault"]))

    @staticmethod
    def _generation(db):
        row = db.execute("SELECT generation FROM authority").fetchone()
        ensure(row is not None, 503)
        return row["generation"]

    @staticmethod
    def _bump_generation(db):
        generation = Vault._generation(db) + 1
        db.execute("UPDATE authority SET generation=?", (generation,))
        return generation

    @contextmanager
    def transaction(self, *, write=False):
        with closing(connect(self.path)) as db, db:
            db.execute("BEGIN IMMEDIATE" if write else "BEGIN")
            yield db

    def owner_code(self, *, recovery=False):
        # Never called through HTTP. Recovery takes effect immediately, even if
        # the replacement owner hasn't connected yet. Other devices stay paired.
        with self.transaction(write=True) as db:
            initialized = db.execute("SELECT key_check IS NOT NULL FROM space").fetchone()[0]
            ensure(bool(initialized) == recovery, 409)
            revoked = []
            if recovery:
                revoked = [row["device"] for row in db.execute(
                    "SELECT device FROM devices WHERE owner=1").fetchall()]
            db.execute("DELETE FROM devices WHERE owner=1")
            db.execute("DELETE FROM codes")
            if recovery:
                generation = Vault._bump_generation(db)
                for device in revoked:
                    db.execute("INSERT OR REPLACE INTO revoked_devices VALUES(?,?)",
                               (device, generation))
            return issue(db, "R" if recovery else "O")


def issue(db, role):
    code = role + "-" + base64.b32encode(secrets.token_bytes(16)).decode("ascii").rstrip("=")
    expires = int(time.time()) + 900
    db.execute("INSERT OR REPLACE INTO codes VALUES(?,?,?)", (role, digest(code), expires))
    return dict(code=code, expires=expires)


def pair(db, body):
    fields(body, "code", "check")
    code = matches(body["code"], "[OMR]-[A-Z2-7]{26}", 401)
    check = matches(body["check"], "[0-9a-f]{64}")
    role = code[0]
    ticket = db.execute("SELECT * FROM codes WHERE role=?", (role,)).fetchone()
    ensure(ticket and hmac.compare_digest(ticket["digest"], digest(code))
           and int(time.time()) < ticket["expires"], 401)
    info = db.execute("SELECT vault,key_check FROM space").fetchone()
    if info["key_check"] is None:
        ensure(role == "O", 401)
        db.execute("UPDATE space SET key_check=?", (check,))
    else:
        ensure(role != "O", 401)
        ensure(hmac.compare_digest(info["key_check"], check), 403)
    ensure(db.execute("SELECT count(*) FROM devices").fetchone()[0] < MAX_DEVICES, 409)
    device = secrets.token_hex(8)
    token = secrets.token_urlsafe(32)
    owner = role in ("O", "R")
    db.execute("INSERT INTO devices VALUES(?,?,?)", (device, owner, digest(token)))
    db.execute("DELETE FROM codes WHERE role=?", (role,))
    return dict(device=device, token=token, owner=owner, vault=info["vault"])


def authenticate(db, bearer):
    matches(bearer, "Bearer [A-Za-z0-9_-]{43}", 401)
    token_hash = digest(bearer[7:])
    account = db.execute("SELECT device,owner FROM devices WHERE token_hash=?", (token_hash,)).fetchone()
    ensure(account, 401)
    return account


def devices(db):
    return {"devices": [dict(device=row[0], owner=bool(row[1])) for row in
                        db.execute("SELECT device,owner FROM devices ORDER BY owner DESC,device")]}


def revoke(db, device):
    matches(device, "[0-9a-f]{16}")
    row = db.execute("SELECT owner FROM devices WHERE device=?", (device,)).fetchone()
    if row is not None and row["owner"]:
        db.execute("DELETE FROM codes")
    db.execute("DELETE FROM devices WHERE device=?", (device,))
    if row is not None:
        generation = Vault._bump_generation(db)
        db.execute("INSERT OR REPLACE INTO revoked_devices VALUES(?,?)",
                   (device, generation))
    return {}


@dataclass(frozen=True)
class Principal:
    """Minimal account/space/device/permission/revocation-generation view.

    This is deliberately independent of the HTTP wire JSON so existing clients
    keep their exact response shapes. ``account`` and ``space`` are both the
    opaque space identifier in this single-household service; keeping both
    fields makes the boundary explicit for callers that add multi-account
    routing later. Permissions are capability strings, not UI labels.
    """

    account: str
    space: str
    device: str
    permissions: tuple[str, ...]
    generation: int

    def as_dict(self):
        return {
            "account": self.account,
            "space": self.space,
            "device": self.device,
            "permissions": list(self.permissions),
            "generation": self.generation,
        }


PERMISSIONS = {
    True: ("manage", "read", "write"),
    False: ("read", "write"),
}


def principal(db, account):
    """Return the opaque safety boundary for an authenticated device row."""

    ensure(isinstance(account, sqlite3.Row) or isinstance(account, dict))
    info = db.execute("SELECT space,account,generation FROM authority").fetchone()
    ensure(info is not None, 503)
    owner = bool(account["owner"])
    return Principal(
        account=info["account"],
        space=info["space"],
        device=account["device"],
        permissions=PERMISSIONS[owner],
        generation=info["generation"],
    )


def revoked_generation(db, device):
    """Return the generation at which a device was revoked, or None."""

    matches(device, "[0-9a-f]{16}")
    row = db.execute("SELECT generation FROM revoked_devices WHERE device=?",
                     (device,)).fetchone()
    return None if row is None else row["generation"]


def manage(db, account, action, body):
    if action == "revoke":
        fields(body, "device")
        ensure(account["owner"] or body["device"] == account["device"], 403)
        return revoke(db, body["device"])
    fields(body)
    if action == "devices":
        return devices(db)
    ensure(account["owner"], 403)
    if action == "invite":
        ensure(db.execute("SELECT count(*) FROM devices").fetchone()[0] < MAX_DEVICES, 409)
        return issue(db, "M")
    ensure(action == "cancel")
    db.execute("DELETE FROM codes WHERE role='M'")
    return {}


def push(db, body):
    fields(body, "kind", "key", "base", "op", "box")
    category = kind(body["kind"])
    key = matches(body["key"], "[0-9a-f]{64}")
    base = number(body["base"])
    op = matches(body["op"], "[0-9a-f]{32}")
    box = matches(body["box"], "[A-Za-z0-9_-]+")
    ensure(39 <= len(box) <= 65536, 413)
    try:
        raw = base64.b64decode(box + "=" * (-len(box) % 4), altchars=b"-_", validate=True)
    except ValueError:
        raise Rejected() from None
    ensure(29 <= len(raw) <= 49152 and base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=") == box)
    old = db.execute("SELECT * FROM objects WHERE kind=? AND key=?", (category, key)).fetchone()
    if old:
        # An acknowledgement may have been lost after COMMIT.
        if old["op"] == op and old["base"] == base and old["box"] == box:
            return {"rev": old["rev"]}
        if old["rev"] != base or old["op"] == op:
            raise Rejected(409, current=dict(old))
    else:
        ensure(base == 0, 409)
    ensure(not db.execute("SELECT 1 FROM objects WHERE op=?", (op,)).fetchone(), 409)
    info = db.execute("SELECT * FROM space").fetchone()
    size = info["bytes"] + len(box) - (len(old["box"]) if old else 0)
    count = info["records"] + (0 if old else 1)
    ensure(size <= MAX_BYTES and count <= MAX_ROWS, 413)
    rev = info["rev"] + 1
    db.execute("""INSERT INTO objects VALUES(?,?,?,?,?,?)
                  ON CONFLICT(kind,key) DO UPDATE SET base=excluded.base, op=excluded.op,
                  box=excluded.box, rev=excluded.rev""", (category, key, base, op, box, rev))
    db.execute("UPDATE space SET rev=?,records=?,bytes=?", (rev, count, size))
    return {"rev": rev}


def poll(db, action, body):
    if action == "pull":
        fields(body, "kind", "after", "wait")
        cursors = {kind(body["kind"]): number(body["after"])}
    else:
        fields(body, "cursors", "wait")
        cursors = body["cursors"]
        ensure(isinstance(cursors, dict) and 1 <= len(cursors) <= len(KINDS))
    water = db.execute("SELECT rev FROM space").fetchone()[0]
    for name, after in cursors.items():
        kind(name)
        ensure(number(after) <= water, 409)
    if action == "wait":
        changed = any(db.execute("SELECT 1 FROM objects WHERE kind=? AND rev>? LIMIT 1",
                                 item).fetchone() for item in cursors.items())
        return {"changed": changed}
    rows = db.execute("SELECT * FROM objects WHERE kind=? AND rev>? ORDER BY rev LIMIT ?",
                      (body["kind"], body["after"], PAGE + 1)).fetchall()
    page = [dict(row) for row in rows[:PAGE]]
    return dict(rows=page, cursor=page[-1]["rev"] if page else body["after"], more=len(rows) > PAGE)
