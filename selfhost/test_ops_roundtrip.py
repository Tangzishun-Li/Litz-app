"""Exercise the Windows serializer, independent queue, real WSGI routes & paired reader together."""
import json
import secrets
import unittest

import ops_reporter
import test_ops
import test_ops_reporter as fixture


class BridgeToGateway(unittest.TestCase):
    def setUp(self):
        case = test_ops.OpsTest()
        self.addCleanup(case.doCleanups)
        case.setUp()
        case.activate_phone()
        self.app = case
        self.folder = case.root / "synthetic"
        self.queue = case.root / "queue"
        self.log = self.folder / "运维巡检" / "记录"
        self.log.mkdir(parents=True)
        self.policy = self.folder / "groups.json"
        catalog = self.folder / "state" / "catalog"
        catalog.mkdir(parents=True)
        fixture.document(self.policy, [dict(host="ca", group="app", mode="daily", days=14)])
        self.stamp = fixture.text(case.now() - 7200, fixture.STAMP)
        fixture.document(catalog / "one.json", dict(fixture.ledger(), stamp=self.stamp,
                         checked=fixture.text(case.now() - 7000, fixture.STAMP)))
        self.sidecar = self.folder / "evidence.json"

    def stage(self, offline=False):
        now = self.app.now()
        row = fixture.sample(now)
        if offline:
            del row["hosts"]["gz"]
        row["hosts"]["nas"]["updated"] = fixture.text(now - 140, "%m-%d %H:%M")
        with (self.log / fixture.text(now, "%Y-%m-%d.jsonl")).open("a", encoding="utf8") as file:
            file.write(json.dumps(row) + "\n")
        fixture.document(self.sidecar, dict(checked=row["checked"], groups=[
            dict(host="ca", group="app", stamp=self.stamp, uploadedAt=now-7100, presentAt=now-2)]))

    def run_queue(self, lose_response=False):
        def send(raw):
            self.assertNotIn(fixture.CANARY.encode(), raw)
            headers = ops_reporter.signed_headers(bytes.fromhex(self.app.secret_text), raw,
                                                   self.app.now(), secrets.token_hex(16))
            result = self.app.send(ops_reporter.ROUTE, "POST", raw, headers)
            self.assertEqual((204, b""), result)
            if lose_response:
                raise TimeoutError()
            return result[0]
        return ops_reporter.run(self.folder, self.policy, self.sidecar, self.queue, self.app.now(), send, "mock")

    def read(self, path):
        status, data = self.app.api("/ops/v1/" + path)
        self.assertEqual(status, 200)
        self.assertNotIn(fixture.CANARY.encode(), data)
        return json.loads(data)

    def test_lost_response_retry_and_one_recovery(self):
        self.stage(offline=True)
        self.assertEqual(1, self.run_queue(True)["pending"])
        self.app.fake_now[0] += 75
        self.assertEqual(0, self.run_queue()["pending"])
        summary = self.read("summary")
        b = summary["latest"]["backups"][0]
        self.assertLess(b["uploadedAt"], b["verifiedAt"])
        self.assertLess(b["verifiedAt"], b["presentAt"])
        self.assertNotIn("drillAt", b)
        self.app.fake_now[0] += 1800
        self.stage()
        self.assertEqual(0, self.run_queue()["pending"])
        events = self.read("events/0")["events"]
        self.assertEqual(["open", "recovered"], [e["phase"] for e in events
                         if e["code"] == "offline" and e["host"] == "gz"])
        self.assertTrue(self.read("history/gz")["points"])

    def test_source_offline_and_transfer_pending_are_independent_of_nas(self):
        now = self.app.now()
        row = fixture.sample(now)
        del row["hosts"]["gz"]
        row["hosts"]["nas"].update(issues=["采集有异常 " + fixture.CANARY],
            sourceIssues=[dict(index=0, kind="backup_failed", hosts=["gz"])])
        row["hosts"]["nas"]["updated"] = fixture.text(now-140, "%m-%d %H:%M")
        with (self.log / fixture.text(now, "%Y-%m-%d.jsonl")).open("a", encoding="utf8") as file:
            file.write(json.dumps(row) + "\n")
        fixture.document(self.folder / "state" / "catalog" / "new.json",
                         dict(fixture.ledger(), stamp=fixture.text(now-90, fixture.STAMP), status="pending"))
        fixture.document(self.sidecar, dict(checked=row["checked"], groups=[
            dict(host="ca", group="app", stamp=self.stamp, uploadedAt=now-7100, presentAt=now-2)]))
        self.assertEqual(0, self.run_queue()["pending"])
        summary = self.read("summary")
        alerts = {(e["host"], e["code"]) for e in summary["events"]}
        self.assertIn(("gz", "offline"), alerts)
        self.assertIn(("gz", "backup_failed"), alerts)
        self.assertFalse(any(host == "nas" for host, _ in alerts))
        backup = summary["latest"]["backups"][0]
        self.assertEqual((1, 1, now-90), (backup["versions"], backup["pending"], backup["collectedAt"]))
        for key in ("uploadedAt", "presentAt", "verifiedAt", "drillAt"):
            self.assertNotIn(key, backup)

    def test_backlog_is_not_recovery_until_current_sample_arrives(self):
        self.stage()
        self.run_queue()
        self.app.fake_now[0] += 1800
        self.stage()  # collected while the sender was offline
        self.app.fake_now[0] += 6000
        self.app.app.ops.maintenance()
        self.assertEqual("stale", self.read("summary")["state"])
        self.run_queue()
        self.assertEqual("stale", self.read("summary")["state"])
        self.assertEqual(["open"], [e["phase"] for e in self.read("events/0")["events"] if e["code"] == "stale"])
        self.stage()
        self.run_queue()
        self.assertEqual(["open", "recovered"], [e["phase"] for e in self.read("events/0")["events"]
                                                if e["code"] == "stale"])

    def test_independent_stale_check_never_creates_five_outages(self):
        self.stage()
        self.run_queue()
        self.assertEqual("ok", self.read("summary")["state"])
        self.app.fake_now[0] += 5401
        self.app.app.ops.maintenance()
        summary = self.read("summary")
        self.assertEqual("stale", summary["state"])
        self.assertEqual([("fleet", "stale")], [(e["host"],e["code"]) for e in summary["events"]])
        self.stage()
        self.run_queue()
        self.assertEqual("ok", self.read("summary")["state"])
        self.assertEqual(["open","recovered"], [e["phase"] for e in self.read("events/0")["events"]])
