"""Per-installation P-256 signatures. Root/Administrator provisions policy outside HTTP."""
import base64
import hashlib
import hmac
import json
import re
import sqlite3
import time
from contextlib import closing
from pathlib import Path

from cryptography.exceptions import InvalidSignature, UnsupportedAlgorithm
from cryptography.hazmat.backends import default_backend
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec


class DeviceAccess:
    def __init__(self, root, state, audience):
        self.policy = Path(root) / "phone-policy.json"
        self.db = str(Path(state) / "phone-access.sqlite3")
        self.audience = audience
        with closing(sqlite3.connect(self.db)) as conn:
            conn.executescript("""
              CREATE TABLE IF NOT EXISTS used(nonce TEXT PRIMARY KEY, expires INTEGER);
              CREATE TABLE IF NOT EXISTS binding(id INTEGER PRIMARY KEY, generation TEXT, fingerprint TEXT);
              CREATE TABLE IF NOT EXISTS audit(hour INTEGER, event TEXT, total INTEGER,
                  last INTEGER, PRIMARY KEY(hour,event));
            """)

    @staticmethod
    def _log(conn, now, event):
        # Bounded hourly counters. Never log a path, phone identifier, address, key or body.
        hour = now // 3600
        conn.execute("DELETE FROM audit WHERE hour < ?", (hour - 24 * 30,))
        conn.execute("INSERT OR IGNORE INTO audit VALUES(?,?,0,?)", (hour, event, now))
        conn.execute("UPDATE audit SET total=total+1,last=? WHERE hour=? AND event=?",
                     (now, hour, event))

    def verify(self, handler):
        now = int(time.time())
        method, path = handler.command, handler.path
        headers = handler.headers
        handler.verified_body = b""
        handler.verified_binding = None
        try:
            policy = json.loads(self.policy.read_text(encoding="utf-8-sig"))
            if policy.get("mode") != "pinned":
                return self._record(now, "denied", False)
            if headers.get("Transfer-Encoding") or len(headers.get_all("Content-Length", [])) > 1:
                raise ValueError()
            size = int(headers.get("Content-Length", "0"))
            # Only signed, bounded library writes have a larger body. Authentication,
            # including the digest and nonce, is unchanged on each individual block.
            library = self.audience == "seoul" and method == "POST" and re.fullmatch(
                r"/library/(?:put/[0-9a-f]{64}/[0-9]{1,4}|publish)", path)
            if not 0 <= size <= (524288 if library else 4096) or (method == "GET" and size):
                raise ValueError()
            issued = headers.get("X-Pulse-Time", "")
            nonce = headers.get("X-Pulse-Nonce", "")
            if (not re.fullmatch("[0-9]{10}", issued) or abs(now-int(issued)) > 120
                    or not re.fullmatch("[a-f0-9]{32}", nonce)):
                raise ValueError()
            raw = base64.b64decode(headers.get("X-Pulse-Key", ""), validate=True)
            if len(raw) != 91:
                raise ValueError()
            fingerprint = hashlib.sha256(raw).hexdigest()
            signature = base64.b64decode(headers.get("X-Pulse-Sig", ""), validate=True)
            key = serialization.load_der_public_key(raw, backend=default_backend())
            if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
                raise ValueError()
            body = handler.rfile.read(size) if size else b""
            if len(body) != size:
                raise ValueError()
            message = "\n".join(("pulse-1", self.audience, method, path, issued, nonce,
                                 hashlib.sha256(body).hexdigest())).encode("ascii")
            key.verify(signature, message, ec.ECDSA(hashes.SHA256()))
            generation = policy["generation"]
            with closing(sqlite3.connect(self.db, timeout=2)) as conn, conn:
                conn.execute("BEGIN IMMEDIATE")
                # Rotation may have occurred while this request was being verified.
                if json.loads(self.policy.read_text(encoding="utf-8-sig")) != policy:
                    self._log(conn, now, "denied")
                    return False
                conn.execute("DELETE FROM used WHERE expires < ?", (now,))
                conn.execute("INSERT INTO used VALUES(?,?)", (nonce, int(issued)+120))
                bound = conn.execute("SELECT generation,fingerprint FROM binding WHERE id=1").fetchone()
                occupied = bound is not None and bound[0] == generation
                active = occupied and hmac.compare_digest(bound[1], fingerprint)
                if path == "/device/activate" and method == "POST":
                    ok = (not occupied and now <= policy["expires"] and
                          (not policy.get("pin") or hmac.compare_digest(policy["pin"], fingerprint[:32])) and
                          hmac.compare_digest(hashlib.sha256(body).hexdigest(), policy["code_hash"]))
                    if ok:
                        conn.execute("INSERT OR REPLACE INTO binding VALUES(1,?,?)", (generation, fingerprint))
                    event = "activated" if ok else "denied"
                else:
                    ok = active
                    event = ("write" if method == "POST" else "read") if ok else "denied"
                self._log(conn, now, event)
                if ok:
                    handler.verified_body = body
                    handler.verified_binding = (generation, fingerprint)
                return ok
        except (ValueError, TypeError, OSError, KeyError, AttributeError, OverflowError,
                InvalidSignature, UnsupportedAlgorithm, sqlite3.Error):
            return self._record(now, "denied", False)

    def still_bound(self, handler):
        """Recheck a verified request after slow I/O, without verifying the nonce twice."""
        receipt = getattr(handler, "verified_binding", None)
        if not receipt:
            return False
        generation, fingerprint = receipt
        try:
            with closing(sqlite3.connect(self.db, timeout=2)) as conn, conn:
                # Provisioning and revocation take this same lock before replacing policy.
                conn.execute("BEGIN IMMEDIATE")
                policy = json.loads(self.policy.read_text(encoding="utf-8-sig"))
                bound = conn.execute("SELECT generation,fingerprint FROM binding WHERE id=1").fetchone()
                return (policy.get("mode") == "pinned" and policy.get("generation") == generation
                        and bound is not None and bound[0] == generation
                        and hmac.compare_digest(bound[1], fingerprint))
        except (ValueError, TypeError, OSError, AttributeError, sqlite3.Error):
            return False

    def _record(self, now, event, result):
        try:
            with closing(sqlite3.connect(self.db, timeout=2)) as conn, conn:
                self._log(conn, now, event)
        except sqlite3.Error:
            return False
        return result
