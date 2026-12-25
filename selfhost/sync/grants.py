"""Per-device sync category grants (nine encrypted record kinds).

Migration boundary:
* A *true old* database has no grant tables at all. On first upgrade existing
  devices are explicitly materialized as legacy rows (all nine kinds,
  ``legacy=1``).
* An already-upgraded database (has ``sync_grant_meta`` or old grant tables)
  never infers permissions from a missing device row. Missing rows, dropped
  and recreated grant tables, or malformed JSON grant nothing; both data
  operations and v2 device listings fail closed.
* Old-protocol new pairings write an explicit legacy row so the boundary is
  recorded instead of remaining implicit.
"""

import json
import sqlite3

KINDS = ("book", "position", "playlist", "history", "queue", "favorites",
         "read", "star", "interest")
ALL_KINDS = tuple(sorted(KINDS))
_VERSION = "2"


def _tables(db):
    return {row[0] for row in db.execute(
        "SELECT name FROM sqlite_master WHERE type='table'")}


def _columns(db, table):
    return {row[1] for row in db.execute(f"PRAGMA table_info({table})")}


def ensure(db):
    tables = _tables(db)
    had_grants = "sync_device_grants" in tables
    had_invites = "sync_invite_grants" in tables
    had_meta = "sync_grant_meta" in tables
    had_upgrade_column = ("codes" in tables
                          and "grants" in _columns(db, "codes"))
    if not had_grants:
        db.execute("""CREATE TABLE sync_device_grants (
            device TEXT PRIMARY KEY, grants TEXT NOT NULL,
            legacy INTEGER NOT NULL DEFAULT 0 CHECK(legacy IN (0,1)))""")
    elif "legacy" not in _columns(db, "sync_device_grants"):
        db.execute("ALTER TABLE sync_device_grants "
                   "ADD COLUMN legacy INTEGER NOT NULL DEFAULT 0")
    db.execute("""CREATE TABLE IF NOT EXISTS sync_invite_grants (
        role TEXT PRIMARY KEY, grants TEXT NOT NULL)""")
    db.execute("""CREATE TABLE IF NOT EXISTS sync_grant_meta (
        k TEXT PRIMARY KEY, v TEXT NOT NULL)""")
    if "codes" in tables and "grants" not in _columns(db, "codes"):
        db.execute("ALTER TABLE codes ADD COLUMN grants TEXT")
    if not had_meta:
        if not had_grants and not had_upgrade_column and "devices" in tables:
            # True old database (or a fresh database before any device exists):
            # existing devices predate grants and are explicitly marked legacy.
            for row in db.execute("SELECT device FROM devices").fetchall():
                db.execute(
                    "INSERT OR IGNORE INTO sync_device_grants(device,grants,legacy) "
                    "VALUES(?,?,1)", (row[0], _encode(ALL_KINDS)))
        if had_invites:
            # Preserve pending v2 invite bindings from the previous schema.
            for row in db.execute("SELECT role,grants FROM sync_invite_grants").fetchall():
                try:
                    encoded = _encode(_decode(row[1]))
                except ValueError:
                    encoded = "!"
                db.execute("UPDATE codes SET grants=? WHERE role=? AND grants IS NULL",
                           (encoded, row[0]))
        db.execute("INSERT OR REPLACE INTO sync_grant_meta VALUES('version',?)",
                   (_VERSION,))
    else:
        row = db.execute("SELECT v FROM sync_grant_meta WHERE k='version'").fetchone()
        if row is None or row[0] != _VERSION:
            raise ValueError("unsupported grant state")


def normalize(value):
    if not isinstance(value, list) or len(value) > len(KINDS):
        raise ValueError("grants")
    if any(not isinstance(item, str) or item not in KINDS for item in value):
        raise ValueError("grants")
    if len(set(value)) != len(value):
        raise ValueError("grants")
    return tuple(sorted(value))


def encode(values):
    return _encode(normalize(list(values)))


def decode(raw):
    return _decode(raw)


def _encode(values):
    return json.dumps(list(sorted(values)), separators=(",", ":"))


def _decode(raw):
    try:
        value = json.loads(raw)
    except (TypeError, ValueError, RecursionError):
        raise ValueError("grants") from None
    if not isinstance(value, list):
        raise ValueError("grants")
    return normalize(value)


def set_device(db, device, values, *, legacy=False):
    db.execute("INSERT OR REPLACE INTO sync_device_grants(device,grants,legacy) "
               "VALUES(?,?,?)", (device, _encode(values), int(bool(legacy))))


def remove_device(db, device):
    try:
        db.execute("DELETE FROM sync_device_grants WHERE device=?", (device,))
    except sqlite3.Error:
        pass


def device_grants(db, device):
    try:
        row = db.execute("SELECT grants,legacy FROM sync_device_grants WHERE device=?",
                         (device,)).fetchone()
    except sqlite3.Error:
        return tuple(), False
    if row is None:
        return tuple(), False
    try:
        values = _decode(row[0])
    except (ValueError, TypeError):
        return tuple(), False
    return values, bool(row[1])


def allows(db, account, category):
    try:
        row = db.execute("SELECT grants FROM sync_device_grants WHERE device=?",
                         (account["device"],)).fetchone()
    except sqlite3.Error:
        return False
    if row is None:
        return False
    try:
        return category in _decode(row[0])
    except (ValueError, TypeError):
        return False


def set_invite(db, role, values):
    db.execute("INSERT OR REPLACE INTO sync_invite_grants VALUES(?,?)",
               (role, _encode(values)))


def clear_invite(db, role):
    try:
        db.execute("DELETE FROM sync_invite_grants WHERE role=?", (role,))
    except sqlite3.Error:
        pass


def clear_all_invites(db):
    try:
        db.execute("DELETE FROM sync_invite_grants")
    except sqlite3.Error:
        pass


def invite_grants(db, role):
    try:
        row = db.execute("SELECT grants FROM sync_invite_grants WHERE role=?",
                         (role,)).fetchone()
    except sqlite3.Error:
        return None
    return None if row is None else _decode(row[0])
