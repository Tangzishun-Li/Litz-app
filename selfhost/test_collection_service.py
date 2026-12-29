import io
import json
import tempfile
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from unittest.mock import patch
from collection_service import Library, Catalog, Problem
from fnos import receiver

CARD = """<li class="song-card" data-id="123" data-name="Bach"
data-artist="../composer" data-source="netease" data-duration="211"
data-cover="http://p1.music.126.net/a.jpg?track=1" data-extra='{"url":"foo","song_id":"123"}'>"""


class Flow(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.lib = Library(self.root / "test.db")
        c = Catalog()
        c.feed(CARD)
        self.lib.engine.query = lambda *_: list(c.items.values())
        self.song = self.lib.find({"q": "test", "source": "mix"})["items"][0]
        self.key = self.song["key"]

    def pair(self, kind):
        obj = self.lib.pair({"kind": kind, "name": "house"})
        body = json.dumps(dict(code=obj["code"], kind=kind))
        token = self.lib.worker("/agent/join", "", body)["token"]
        with self.assertRaises(Problem):
            self.lib.worker("/agent/join", "", body)
        return obj["id"], "Bearer " + token

    def queue(self):
        return self.lib.control({"keys": [self.key], "op": "queue"})["count"]

    def test_isolation(self):
        key, node = self.pair("node")
        _, nas = self.pair("nas")
        for action, token in (("claim", node), ("report", nas), ("finish", node), ("report", "")):
            with self.assertRaises(Problem):
                self.lib.worker("/agent/"+action, token, b"{}")
        values = dict(cores=2, cpu=73, memory=22, memory_gb=8, disk=55, disk_gb=40, tx=2, rx=2, uptime=322)
        with self.assertRaises(Problem):
            self.lib.worker("/agent/report", node, json.dumps(dict(values,cpu=101)))
        self.lib.worker("/agent/report", node, json.dumps(values))
        self.assertEqual(73, self.lib.nodes()[key]["sample"]["cpu"])
        self.lib.manage("rename", {"id": key, "name":"test"})
        self.assertEqual("test", self.lib.nodes()[key]["name"])
        self.lib.manage("remove", {"id": key})
        with self.assertRaises(Problem):
            self.lib.worker("/agent/report", node, json.dumps(values))
        self.assertFalse(self.lib.nodes())

    def test_queue(self):
        key, nas = self.pair("nas")
        self.assertEqual(1, self.queue())
        self.assertEqual(0, self.queue())
        self.lib.control({"op":"pause"})
        self.assertIn("wait", self.lib.worker("/agent/claim", nas, "{}"))
        self.lib.control({"op":"resume"})
        with ThreadPoolExecutor(4) as pool:
            leases = list(pool.map(lambda _: self.lib.worker("/agent/claim", nas, "{}"), range(8)))
        self.assertEqual(1,sum("job" in r for r in leases))
        a = next(r for r in leases if "job" in r)
        self.assertEqual({"song_id":"123"},a["track"]["extra"])
        with self.assertRaises(Problem):
            self.lib.worker("/agent/finish", nas, json.dumps(dict(a,lease="wrong",detail="invalid")))
        with self.lib.connect() as c:
            c.execute("UPDATE jobs SET changed=0")
        b = self.lib.worker("/agent/claim", nas, "{}")
        self.assertNotEqual(a["lease"],b["lease"])
        self.lib.worker("/agent/finish", nas, json.dumps(dict(b,detail="storage")))
        self.assertEqual(1, self.lib.status()["counts"]["failed"])
        self.lib.control(dict(op="retry",keys=[self.key]))
        self.lib.manage("remove", {"id":key})
        with self.assertRaises(Problem):
            self.lib.worker("/agent/claim", nas, "{}")
        self.assertEqual(1, self.lib.control(dict(op="cancel",keys=[self.key]))["count"])

    def test_repeated_finish_is_idempotent_and_conflicting_receipt_rejected(self):
        _, nas = self.pair("nas")
        self.queue()
        claim = self.lib.worker("/agent/claim", nas, "{}")
        body = {"job": claim["job"], "lease": claim["lease"], "bytes": 3000, "detail": "saved"}
        def finish(data):
            return self.lib.worker("/agent/finish", nas, json.dumps(data))
        with ThreadPoolExecutor(3) as pool:
            results = list(pool.map(finish, [body]*3))
        self.assertEqual(2, sum(r.get("repeated") is True for r in results))
        self.assertEqual(1, self.lib.status()["counts"]["done"])
        self.assertNotIn("job",self.lib.worker("/agent/claim", nas, "{}"))
        for different in (dict(body,detail="storage"),dict(body,bytes=3001),dict(body,lease="other")):
            with self.assertRaises(Problem) as error:
                finish(different)
            self.assertEqual(409,error.exception.status)
        self.assertEqual(3000,self.lib.status({"group":"done"})["items"][0]["size"])

    def test_out_of_space_and_network_retry_only_send_one_file(self):
        _, nas = self.pair("nas")
        self.queue()
        with patch.object(receiver.shutil,"disk_usage") as disk, patch.object(receiver.client,"open") as conn:
            disk.return_value.free = 0
            self.assertEqual(("storage",0),receiver.receive(self.lib.track(self.key),self.root))
            conn.assert_not_called()
        def call(action, data, token):
            result = self.lib.worker("/agent/"+action,"Bearer "+token,json.dumps(data))
            if action == "finish" and not result.get("repeated"):
                raise TimeoutError()
            return result
        with patch.object(receiver,"call",call), patch.object(receiver,"receive",return_value=("saved",4096)) as save:
            receiver.cycle(nas[7:], self.root)
            with self.assertRaises(TimeoutError):
                receiver.cycle(nas[7:], self.root)
            self.assertTrue((self.root/"receipt.json").is_file())
            receiver.cycle(nas[7:], self.root)
            self.assertFalse((self.root/"receipt.json").exists())
            self.assertEqual(1,save.call_count)
        self.assertEqual(1, self.lib.status()["counts"]["done"])

    def test_end_to_end(self):
        key, nas = self.pair("nas")
        self.queue()
        def call(action, data, token):
            return self.lib.worker("/agent/"+action, "Bearer "+token, json.dumps(data))
        def receive(item, **kwargs):
            return real_receive(item, self.root, **kwargs)
        real_receive = receiver.receive
        fake = io.BytesIO(b"ID3" + b"\0"*4000)
        fake.headers = {"Content-Length": "4003"}
        with patch.object(receiver.client,"open",return_value=fake), patch.object(receiver,"call",call), \
                patch.object(receiver,"receive",receive):
            receiver.cycle(nas[7:], self.root)
            self.assertTrue((self.root / "receipt.json").exists())
            receiver.cycle(nas[7:], self.root)
        saved = self.lib.status({"group":"done"})["items"]
        self.assertEqual(4003,saved[0]["size"])
        self.assertEqual(1,len(list(self.root.glob("*.mp3"))))
        self.assertEqual(("exists",4003),real_receive(self.lib.track(self.key),self.root))
        self.assertNotIn("extra",saved[0])
        self.assertEqual("https://p1.music.126.net/a.jpg", saved[0]["cover"])

    def test_duplicate_receiver_finish_never_replaces_winner(self):
        payload = io.BytesIO(b"ID3" + b"x" * 3000)
        payload.headers = {"Content-Length": "3003"}
        def winner(source, target):
            target.write_bytes(b"ID3" + b"a" * 4000)
            raise FileExistsError()
        with patch.object(receiver.client, "open", return_value=payload), patch.object(receiver.os, "link", side_effect=winner):
            self.assertEqual(("exists", 4003), receiver.receive(self.lib.track(self.key), self.root))
        self.assertEqual(1, len(list(self.root.glob("*.mp3"))))
        self.assertEqual([], list(self.root.glob("*.part")))

    def test_no_arbitrary_urls_or_truncated_files(self):
        with self.assertRaises(Problem):
            self.lib.find({"q":"http://localhost", "source":"mix"})
        c = Catalog()
        c.feed(CARD.replace("netease","local"))
        self.assertFalse(c.items)
        self.assertEqual(("invalid",0),receiver.receive(dict(self.song,source="local-file"),self.root))
        for raw in (b"ID3"+b"\0"*3000, b"<html>"+b"error "*300):
            r=io.BytesIO(raw)
            r.headers = {"Content-Length":"9999"}
            with patch.object(receiver.client,"open",return_value=r):
                self.assertEqual(("invalid",0),receiver.receive(self.lib.track(self.key),self.root))
        self.assertFalse(list(self.root.glob("*.part")))
        self.assertFalse(list(self.root.glob("*.mp3")))

    def test_favorites(self):
        self.lib.control({"op":"save","keys":[self.key]})
        self.assertEqual("Bach",self.lib.status({"group":"saved"})["items"][0]["name"])
        self.lib.control({"op":"forget","keys":[self.key]})
        self.assertEqual(0,self.lib.status()["counts"]["saved"])
