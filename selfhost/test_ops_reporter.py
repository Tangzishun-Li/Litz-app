"""Synthetic Windows evidence and outbound-only shipping tests. No production data or network."""
import copy
from datetime import datetime
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import ops_reporter as ship
from ops_snapshot import DAY, TZ, STAMP, CHECKED, HOSTS, policy_rows, snapshot, timestamp

T = timestamp("2025-01-01 00:05:00", CHECKED)
CANARY = "should-never-leave-this-computer"


def text(t, pattern=CHECKED):
    return datetime.fromtimestamp(t, TZ).strftime(pattern)


def sample(t=T):
    hosts = {sid: dict(total=10000000000, free=4000000000, mem=3000, avail=1500,
                       load=0.57, checks=4, logs=6.1, issues=[], arbitrary=CANARY) for sid in HOSTS}
    hosts["nas"] = dict(total=1 << 44, free=1 << 43, issues=[], verified=2, empty_books=1,
                        updated="12-31 23:59", database=CANARY)
    hosts["ca"].update(load=31, defender=dict(running=True, working=51, cpu=None, secret=CANARY))
    hosts["gz"].update(containers=4, journal=9.1, cap=512, pending=1)
    return dict(checked=text(t), scheduled=True, hosts=hosts, issues=[], command=CANARY)


def policy():
    return [dict(host="ca", group="app", mode="daily", days=10, paths=[CANARY]),
            dict(host="gz", group="library", mode="book", keep=4)]


def document(p, v):
    p.parent.mkdir(exist_ok=True, parents=True)
    p.write_text(json.dumps(v), encoding="utf-8")


def ledger():
    return dict(sid="ca", code="app", stamp=text(T-600, STAMP), status="ok", sig=CANARY,
                checked=text(T-120, STAMP), files=555, raw=CANARY)


class Projection(unittest.TestCase):
    def test_redaction_units_and_new_year(self):
        data = sample()
        data["hosts"][CANARY] = dict(issues=[CANARY])
        data["hosts"]["gz"]["issues"] = ["未运行 " + CANARY, "容器健康异常 " + CANARY]
        data["issues"] = ["some name\u3000未运行 " + CANARY]
        data["hosts"]["gz"]["services"] = [{"id": CANARY, "state": "up"}, {"id": "web", "state": "down",
                                              "command": CANARY}, {"id": "web", "state": "up"}]
        before = copy.deepcopy(data)
        result = snapshot(data, policy_rows(policy()), [ledger()])
        self.assertNotIn(CANARY, json.dumps(result))
        self.assertEqual(result["backupAt"], T-360)
        self.assertEqual(result["issues"], [])
        self.assertEqual(data, before)
        a, g = result["hosts"][:2]
        self.assertEqual(a["load"], 31)
        self.assertNotIn("rotated", a)
        self.assertNotIn("cpu", a["defender"])
        self.assertEqual(g["load"], 0.57)
        self.assertEqual(g["services"], [dict(id="web", state="down")])
        self.assertEqual(g["issues"], ["container"])
        self.assertEqual(g["pending"], 1)

    def test_one_high_observation_does_not_bypass_sustained_detection(self):
        entry = sample()
        entry["hosts"]["ca"].update(load=97, avail=55, issues=["CPU 或负载偏高", "可用内存低于 10%"])
        result = snapshot(entry)["hosts"][0]
        self.assertEqual((result["load"], result["avail"], result["issues"]), (97, 55, []))

    def test_backup_proof_is_not_an_upload_or_restore(self):
        item = ledger()
        cfg = policy_rows(policy())
        records = [item, dict(item, stamp=text(T-100, STAMP), status="pending"),
                   dict(item, status="expired")]
        a, b = snapshot(sample(), cfg, records)["backups"]
        self.assertEqual((a["versions"], a["pending"], a["collectedAt"], a["verifiedAt"]), (1, 1, T-100, T-120))
        self.assertTrue(b["empty"])
        for key in ("presentAt", "uploadedAt", "drillAt"):
            self.assertNotIn(key, a)
        extra = dict(checked=text(T), groups=[dict(host="ca", group="app", stamp=item["stamp"],
            presentAt=T, uploadedAt=T-400, failed=True, drillAt=T+900, message=CANARY)])
        r = snapshot(sample(), cfg, records, extra=extra, drills={"drillAt": T-3600})
        self.assertEqual(r["drillAt"], T-3600)
        a = r["backups"][0]
        self.assertNotIn("drillAt", a)
        self.assertEqual(a["presentAt"], T)
        self.assertEqual(a["uploadedAt"], T-400)
        self.assertTrue(a["failed"])
        extra["groups"][0]["stamp"] = text(T-50, STAMP)
        stale = snapshot(sample(), cfg, records, extra=extra)["backups"][0]
        for key in ("uploadedAt", "presentAt"):
            self.assertNotIn(key, stale)
        self.assertFalse(stale["failed"])
        # The ledger's own decrypt-check timestamp is independent evidence and
        # remains visible even when the optional sidecar stamp no longer matches.
        self.assertEqual(T-120, stale["verifiedAt"])
        extra["checked"] = text(T-1)
        self.assertFalse(snapshot(sample(), cfg, records, extra=extra)["backups"][0]["failed"])

    def test_missing_service_and_fleet_unavailable(self):
        entry = sample()
        del entry["hosts"]["gz"], entry["hosts"]["nas"]
        entry["issues"] += ["匿名 未能完成检查（异常）"]
        entry["hosts"]["ca"]["issues"] = ["检查美西重复的主控服务", "复查旧服务 " + CANARY]
        result = snapshot(entry)
        self.assertEqual([x["id"] for x in result["hosts"] if not x["reachable"]], ["gz", "nas"])
        self.assertEqual(result["issues"], [])
        self.assertEqual(result["hosts"][0]["issues"], ["duplicate"])
        self.assertNotIn("backupAt", result)
        self.assertNotIn("total", result["hosts"][-1])

    def test_no_unknown_metrics_or_implicit_zero(self):
        data = sample()
        data["hosts"]["ca"].update(load=False, total=-1, mem=float("nan"), rotated=0)
        host = snapshot(data)["hosts"][0]
        self.assertEqual(host["rotated"], 0)
        self.assertNotIn("load", host)
        self.assertNotIn("free", host)
        self.assertNotIn("mem", host)
        self.assertIn("other", host["issues"])
        with self.assertRaises(ValueError):
            policy_rows(policy() + [dict(host="gz", group=CANARY, mode="daily")])
        with self.assertRaises(ValueError):
            ship.decode(b'{"v":1,"v":1}')


class Queue(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        d = Path(folder.name).resolve()
        self.root = d / "synthetic"
        self.directory = d / "out"
        self.policy = d / "rules.json"
        self.path = self.root / "运维巡检" / "记录" / "2025-01-01.jsonl"
        self.path.parent.mkdir(parents=True)
        document(self.policy, policy())
        document(self.root / "state/catalog/one.json", ledger())
        document(self.root / "state/last-drill.json", dict(time=text(T-44, STAMP), archives=3, sqlite=1,
                 summary={"site-records":[0, 0], "private":CANARY}))
        document(self.root / "state/last-pg-drill.json", dict(time=text(T-33, STAMP), tables_read=3))
        document(self.root / "运维巡检/维护状态.json", {"ca": {"day": "2025-01-01", "bytes": 120}})
        self.post = []
        self.record(T)

    def record(self, t):
        with self.path.open("a", encoding="utf8") as fp:
            fp.write(json.dumps(sample(t)) + "\n")

    def attempt(self, when, code=204, who="mock"):
        def send(body):
            self.assertNotIn(CANARY.encode(), body)
            self.post.append(body)
            if isinstance(code, Exception):
                raise code
            return code
        return ship.run(self.root, self.policy, None, self.directory, when, send, who)

    def test_retry_exact_payload_after_restart_and_no_input_writes(self):
        before = {p:p.read_bytes() for p in self.root.rglob("*") if p.is_file()}
        self.assertEqual(self.attempt(T, TimeoutError())["pending"], 1)
        self.assertEqual(self.attempt(T+1)["pending"], 1)
        self.assertEqual(self.attempt(T+60)["pending"], 0)
        self.assertEqual(self.attempt(T+120)["count"], 1)
        self.assertEqual(len(self.post), 2)
        self.assertEqual(self.post[0], self.post[1])
        parsed = json.loads(self.post[0])
        self.assertEqual(parsed["pgDrillAt"], T-33)
        self.assertEqual(parsed["drillAt"], T-44)
        self.assertEqual(parsed["hosts"][0]["freedBytes"], 120)
        self.assertEqual(before, {p:p.read_bytes() for p in self.root.rglob("*") if p.is_file()})
        self.assertNotIn(CANARY.encode(), next(self.directory.glob("*.sqlite3")).read_bytes())

    def test_replay_and_partial_tail(self):
        self.record(T)
        self.record(T+1)
        with self.path.open("ab") as file:
            file.write(b'not JSON\n' + json.dumps(sample(T+2)).encode())
        self.assertEqual(self.attempt(T+3)["count"], 2)
        self.assertEqual([json.loads(x)["checked"] for x in self.post], [T+1, T])
        self.assertEqual(json.loads(self.post[1])["backups"], [])
        with self.path.open("ab") as file:
            file.write(b"\n")
        self.assertEqual(self.attempt(T+6)["count"], 3)
        self.assertEqual(len(self.post), 3)
        self.assertEqual(self.attempt(T+32*DAY)["count"], 0)

    def test_archives_without_restore_do_not_count(self):
        document(self.root / "state/last-drill.json", dict(time=text(T-40, STAMP), archives=3, sqlite=3, summary={}))
        self.assertEqual(self.attempt(T)["partial"], 0)
        self.assertNotIn("drillAt", json.loads(self.post[0]))
        self.assertIn("pgDrillAt", json.loads(self.post[0]))

    def test_credentials_and_independent_queue(self):
        self.attempt(T, 401)
        self.assertEqual(self.attempt(T+1, who="second")["pending"], 0)
        self.assertEqual(len(list(self.directory.glob("*.sqlite3"))), 2)
        self.path.rename(self.path.with_suffix(".gone"))
        self.assertEqual(self.attempt(T+70)["pending"], 0)
        self.assertEqual(len(self.post), 3)

    def test_cannot_inject_summary_or_plaintext(self):
        (self.root / "最近运行.txt").write_text(CANARY)
        (self.root / "运维巡检/巡检告警.txt").write_text(CANARY)
        document(self.root / "state/catalog/one.json", dict(stamp=CANARY, status="ok", sid="ca", code="app"))
        self.assertEqual(self.attempt(T)["partial"], 1)
        self.assertEqual(json.loads(self.post[0])["issues"], ["other"])
        for url in ("http://example.invalid", "https://a:b@example.invalid", "https://example.invalid/?next",
                    "https://example.invalid/../status", "https://example.invalid/#", "https://example.invalid:0"):
            with self.assertRaises(ValueError):
                ship.endpoint(url)

    def test_malformed_supplement_still_sends_sanitized_health(self):
        document(self.root / "state/last-drill.json", [CANARY])
        self.assertEqual(self.attempt(T)["partial"], 1)
        self.assertEqual(json.loads(self.post[0])["issues"], ["other"])

    def test_large_backfill_does_not_starve_current_health(self):
        self.attempt(T)
        for interval in range(1, 45):
            self.record(T + interval)
        self.assertEqual(self.attempt(T+44)["pending"], 12)
        self.assertEqual(json.loads(self.post[1])["checked"], T+44)
        self.assertEqual(self.attempt(T+50)["pending"], 0)

    def test_redirect_and_secret_not_forwarded(self):
        key = self.directory.parent / "writer.key"
        key.write_bytes(b"1a"*32)
        key.chmod(0o600)
        sender = ship.Sender("https://example.invalid/pulse-edge", key)
        with patch("ops_reporter.http.client.HTTPSConnection") as http:
            conn = http.return_value
            conn.getresponse.return_value.__enter__.return_value.status = 307
            self.assertEqual(self.attempt_mock(sender)["pending"], 1)
            self.assertEqual(http.call_count, 1)
            method, path, payload, headers = conn.request.call_args.args
            self.assertEqual((method, path), ("POST", "/pulse-edge/ops/v1/report"))
            self.assertNotIn("1a"*32, str(headers))
            self.assertEqual(headers, ship.signed_headers(bytes.fromhex("1a"*32), payload,
                                                          int(headers["X-Ops-Time"]), headers["X-Ops-Nonce"]))
            self.assertNotIn("Authorization", headers)
            conn.close.assert_called_once()

    def attempt_mock(self, sender):
        return ship.run(self.root, self.policy, None, self.directory, T, sender, "mock")
