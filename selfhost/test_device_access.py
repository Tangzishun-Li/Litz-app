import base64
import hashlib
import io
import json
import secrets
import tempfile
import threading
import time
import unittest
from email.message import Message
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace

from cryptography.hazmat.primitives import serialization, hashes
from cryptography.hazmat.primitives.asymmetric import ec
from device_access import DeviceAccess


def setup(root, audience="hub", expires=300):
    policy = dict(mode="pinned", generation=secrets.token_hex(16),
                  expires=int(time.time())+expires,
                  code_hash=hashlib.sha256(b"test-fixture-only").hexdigest())
    (root/"phone-policy.json").write_text(json.dumps(policy))
    return DeviceAccess(root,root,audience)


def signed(key, path="/device/check", body=None, ts=None, audience="hub"):
    h=Message()
    method="GET" if body is None else "POST"
    raw=body or b""
    h["Content-Length"]=str(len(raw))
    h["X-Pulse-Key"]=base64.b64encode(key.public_key().public_bytes(
        serialization.Encoding.DER,serialization.PublicFormat.SubjectPublicKeyInfo)).decode()
    h["X-Pulse-Time"]=str(ts or int(time.time()))
    h["X-Pulse-Nonce"]=secrets.token_hex(16)
    msg="\n".join(["pulse-1",audience,method,path,h["X-Pulse-Time"],h["X-Pulse-Nonce"],
                   hashlib.sha256(raw).hexdigest()]).encode()
    h["X-Pulse-Sig"]=base64.b64encode(key.sign(msg,ec.ECDSA(hashes.SHA256()))).decode()
    return SimpleNamespace(command=method,path=path,headers=h,rfile=io.BytesIO(raw))


class AccessTests(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root=Path(tmp.name)
        self.guard=setup(self.root)
        self.a,self.b=[ec.generate_private_key(ec.SECP256R1()) for _ in range(2)]

    def activate(self,key,code=b"test-fixture-only"):
        return self.guard.verify(signed(key,"/device/activate",code))

    def test_first_only(self):
        self.assertFalse(self.activate(self.b,b"wrong"))
        self.assertTrue(self.activate(self.a))
        self.assertFalse(self.activate(self.b))
        self.assertFalse(self.guard.verify(signed(self.b)))
        self.assertTrue(self.guard.verify(signed(self.a)))
        self.assertFalse(self.activate(self.a))
        self.assertFalse(setup(self.root).verify(signed(self.a)))

    def test_replay_restart(self):
        self.assertTrue(self.activate(self.a))
        r=signed(self.a)
        self.assertTrue(self.guard.verify(r))
        self.assertFalse(DeviceAccess(self.root,self.root,"hub").verify(r))
        self.assertFalse(self.guard.verify(signed(self.a,ts=int(time.time())-200)))
        self.assertFalse(self.guard.verify(signed(self.a,audience="seoul")))

    def test_tamper(self):
        self.assertTrue(self.activate(self.a))
        r=signed(self.a,"/rss/refresh",b"")
        r.path="/pc/refresh/111111"
        self.assertFalse(self.guard.verify(r))
        r=signed(self.a,"/quota/fixture",b"abc")
        r.rfile=io.BytesIO(b"def")
        self.assertFalse(self.guard.verify(r))

    def test_expiry_lock_and_malformed(self):
        self.guard=setup(self.root,expires=-1)
        self.assertFalse(self.activate(self.a))
        (self.root/"phone-policy.json").unlink()
        self.assertFalse(self.guard.verify(signed(self.a)))
        setup(self.root)
        r=signed(self.a)
        r.headers=Message()
        r.headers["Authorization"]="Bearer old"
        self.assertFalse(self.guard.verify(r))


def fixture():
    with tempfile.TemporaryDirectory() as tmp:
        servers=[]
        class Handler(BaseHTTPRequestHandler):
            def handle_request(self):
                self.send_response(204 if self.server.guard.verify(self) else 401)
                self.end_headers()
            do_GET=do_POST=handle_request
            def log_message(self,*args):pass
        for i,role in enumerate(("hub","seoul")):
            root=Path(tmp)/role
            root.mkdir()
            server=ThreadingHTTPServer(("127.0.0.1",19831+i),Handler)
            server.guard=setup(root,role)
            threading.Thread(target=server.serve_forever,daemon=True).start()
            servers.append(server)
        print("ready",flush=True)
        import sys
        sys.stdin.readline()
        for server in servers:
            server.shutdown()
            server.server_close()

if __name__=="__main__":
    unittest.main()
