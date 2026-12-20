"""Local fixtures only. The synthetic sidecar never accepts arbitrary requests."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

import gateway_status as status


def document():
    route = dict(id="a", name="线路甲", online=True, rttMs=20, lossPercent=0.5, lastSeen=123, local=False)
    container = dict(name="demo", state="running", health="healthy", cpu=170.5, memory=4096,
                     memoryLimit=8192, restarts=0, startedAt=10, rx=100, tx=10)
    snapshot = dict(capturedAt=120, total=1, partial=False, containers=[container])
    return dict(now=123, name="家庭 NAS", mode="auto", selected="a", routes=[route], snapshot=snapshot, stale=False)


class StatusTest(unittest.TestCase):
    def test_endpoint_and_file_are_opt_in_and_local_only(self):
        with patch.dict(os.environ, {"LITZ_GATEWAY_URL": "", "LITZ_GATEWAY_TOKEN_FILE": ""}):
            with self.assertRaises(status.Problem) as disabled:
                status.read()
            self.assertEqual(404, disabled.exception.status)
            with patch.object(status, "_fetch") as fetch:
                for origin in ("http://localhost:1234", "https://127.0.0.1:1234", "http://127.0.0.1:0",
                               "http://127.0.0.1:65536", "http://user@127.0.0.1:1234", "http://[::1]:1234",
                               "http://127.0.0.1:1234/path", "http://127.0.0.1:1234?q", "http://127.0.0.1:1234"):
                    os.environ["LITZ_GATEWAY_URL"] = origin
                    with self.assertRaises(status.Problem) as invalid:
                        status.read()
                    self.assertEqual(503, invalid.exception.status)
                fetch.assert_not_called()
        with tempfile.TemporaryDirectory() as root:
            token = Path(root) / "status"
            token.write_bytes(b"a" * 64 + b"\n")
            token.chmod(0o600)
            if not hasattr(os, "O_NOFOLLOW"):
                with self.assertRaises(status.Problem):
                    status._token(token)
                return
            self.assertEqual("a" * 64, status._token(token))
            link = Path(root) / "alias"
            link.symlink_to(token)
            with self.assertRaises(OSError):
                status._token(link)
            token.chmod(0o644)
            with self.assertRaises(status.Problem):
                status._token(token)
            token.chmod(0o600)
            for invalid in (b"A" * 64, b"a" * 63, b"a" * 64 + b"\n\n", b"a" * 65):
                token.write_bytes(invalid)
                with self.assertRaises(status.Problem):
                    status._token(token)

    def test_fixed_get_no_redirect_size_limit_and_deadline(self):
        calls = []
        reply = json.dumps(document()).encode()
        code = 200
        trickle = False

        class Sidecar(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def do_GET(self):
                calls.append((self.path, self.headers.get("Authorization"), self.headers.get("Cookie")))
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                if code == 302:
                    self.send_header("Location", "/unexpected")
                self.end_headers()
                try:
                    if trickle:
                        for _ in range(20):
                            self.wfile.write(b" ")
                            time.sleep(0.04)
                    self.wfile.write(reply)
                except OSError:
                    pass

        with ThreadingHTTPServer(("127.0.0.1", 0), Sidecar) as server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                env = {"LITZ_GATEWAY_URL": "http://127.0.0.1:" + str(server.server_port),
                       "LITZ_GATEWAY_TOKEN_FILE": "synthetic"}
                with patch.dict(os.environ, env), patch.object(status, "_token", return_value="b" * 64):
                    self.assertEqual(document(), json.loads(status.read()))
                    for code, reply in ((302, b"redirect"), (200, b"x" * (status.LIMIT + 1)),
                                        (200, b"{}"), (403, b"private error")):
                        with self.assertRaises(status.Problem) as failure:
                            status.read()
                        self.assertEqual(502, failure.exception.status)
                        self.assertNotIn("private", str(failure.exception))
                    code = 200
                    reply = json.dumps(document()).encode()
                    trickle = True
                    with patch.object(status, "TIMEOUT", 0.2), self.assertRaises(status.Problem):
                        status.read()
            finally:
                server.shutdown()
                thread.join()
        self.assertEqual([("/internal/v1/status", "Bearer " + "b" * 64, None)] * 6, calls)

    def test_only_safe_fields_are_returned_and_partial_reports_are_marked(self):
        data = document()
        data["token"] = "private"
        data["routes"][0]["endpoint"] = "private"
        data["snapshot"]["containers"][0]["command"] = "private"
        self.assertEqual(document(), json.loads(status._status(json.dumps(data).encode())))
        data["snapshot"]["total"] = 500
        self.assertTrue(json.loads(status._status(json.dumps(data).encode()))["snapshot"]["partial"])
        data.update(selected="", stale=True, snapshot=None)
        self.assertIsNone(json.loads(status._status(json.dumps(data).encode()))["snapshot"])

    def test_bad_status_never_becomes_a_valid_snapshot(self):
        for mutate in (
            lambda d: d.update(routes=d["routes"] * 13),
            lambda d: d.update(routes=d["routes"] * 2),
            lambda d: d.update(selected="missing"),
            lambda d: d.update(stale=0),
            lambda d: d["routes"][0].update(lossPercent=float("nan")),
            lambda d: d["routes"][0].update(online=1),
            lambda d: d["snapshot"].update(total=257, containers=[{"name": "demo", "state": "running"}] * 257),
            lambda d: d["snapshot"]["containers"][0].update(cpu=-1),
            lambda d: d["snapshot"]["containers"][0].update(rx="0"),
        ):
            data = document()
            mutate(data)
            with self.assertRaises(status.Problem):
                status._status(json.dumps(data).encode())
        with self.assertRaises(status.Problem):
            status._status(b'{"now":1,"now":2}')
