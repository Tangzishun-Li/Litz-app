"""Synthetic audio headers only. A temporary SQLite DB stands in for the Seoul edge."""
import io
import json
from pathlib import Path
import tempfile
import unittest
from urllib.error import HTTPError
from unittest.mock import patch

from collection_service import Library, Problem
from fnos import inventory


def id3():
    def field(key, value):
        payload = b"\x03" + value.encode()
        return key + len(payload).to_bytes(4, "big") + b"\0\0" + payload
    fields = field(b"TIT2", "海湾") + field(b"TPE1", "两岸") + field(b"TALB", "日落")
    assert len(fields) < 128
    return b"ID3\x03\0\0\0\0\0" + bytes([len(fields)]) + fields


def flac():
    tags = ["TITLE=湖水", "ARTIST=青石", "ALBUM=六月"]
    body = bytes(4) + len(tags).to_bytes(4, "little")
    for tag in tags:
        x = tag.encode()
        body += len(x).to_bytes(4, "little") + x
    return b"fLaC" + bytes([132]) + len(body).to_bytes(3, "big") + body


class ShelfTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.files = self.root / "private-address-should-stay-local"
        self.files.mkdir()
        self.lib = Library(self.root / "shelf.sqlite")
        self.nas_id, self.nas = self.pair("nas")
        self.node_id, self.node = self.pair("node")
        self.call("claim", {"catalog": True}, self.nas)

    def pair(self, kind):
        result = self.lib.pair(dict(name=kind, kind=kind))
        auth = self.lib.worker("/agent/join", "", json.dumps(dict(kind=kind, code=result["code"])))
        return result["id"], auth["token"]

    def call(self, action, data, token):
        body = json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode()
        self.assertLessEqual(len(body), 4096)
        self.assertNotIn(self.files.name.encode(), body)
        return self.lib.worker("/agent/" + action, "Bearer " + token, body)

    def cat(self, **data):
        return self.lib.phone("/music/catalog", json.dumps(data))

    def lists(self, **data):
        return self.lib.phone("/music/playlists", json.dumps(data))

    def begin(self):
        self.assertEqual(self.cat(op="scan")["state"], "pending")
        return self.call("claim", {"catalog": True}, self.nas)

    def test_opt_in_and_auth(self):
        self.assertNotIn("scan", self.call("claim", {"catalog": True}, self.nas))
        with self.assertRaises(Problem):
            self.call("catalog", {"scan": "a"*32, "offset": 0, "end": True}, self.nas)
        self.call("claim", {}, self.nas)
        with self.assertRaises(Problem):
            self.cat(op="scan")
        self.call("claim", {"catalog": True}, self.nas)
        ticket = self.begin()["scan"]
        with self.assertRaises(Problem):
            self.call("catalog", {"scan": ticket, "offset": 0, "end": True}, self.node)
        with self.assertRaises(Problem):
            self.cat(op="scan")
        with self.assertRaises(Problem):
            self.call("catalog", {"scan": ticket, "offset": 0, "items": [["bad","","","exe",32]]}, self.nas)
        self.assertEqual("idle", self.cat(op="cancel")["state"])
        with self.assertRaises(Problem):
            self.call("catalog", {"scan": ticket, "offset": 0, "end": True}, self.nas)

    def test_inventory_tags_search_and_clear(self):
        (self.files / "irrelevant.mp3").write_bytes(id3())
        (self.files / "irrelevant.flac").write_bytes(flac())
        (self.files / "A - 茶 [deadbeef0123].m4a").write_bytes(b"synthetic")
        (self.files / "metadata.txt").write_bytes(b"not audio")
        (self.files / ".hidden.flac").write_bytes(flac())
        (self.files / "empty.mp3").touch()
        try:
            (self.files / "symlink.mp3").symlink_to(self.files / "irrelevant.mp3")
        except (OSError, NotImplementedError):
            pass
        self.assertEqual(3, inventory.publish(self.begin(), self.nas, self.call, [self.files]))
        r = self.cat()
        self.assertEqual((3, 1, "idle"), (r["count"], r["skipped"], r["state"]))
        self.assertEqual(self.cat(q="两岸")["items"][0]["name"], "海湾")
        self.assertEqual(self.cat(q="湖水")["items"][0]["album"], "六月")
        self.assertEqual(self.cat(q="m4a")["items"][0]["name"], "茶")
        self.assertEqual(self.cat(q="private")["matches"], 0)
        self.assertEqual(self.cat(q="%", sort="album")["matches"], 0)
        self.assertEqual(self.cat(op="clear")["count"], 0)
        self.assertTrue((self.files / "irrelevant.flac").exists())

    def test_pages_integrity_and_expiry(self):
        for i in range(131):
            (self.files / ("%03d"%i + "月"*40 + ".mp3")).write_bytes(b"untagged")
        inventory.publish(self.begin(), self.nas, self.call, [self.files])
        self.assertEqual(len(self.cat(page=2)["items"]), 11)
        self.assertTrue(self.cat(page=1)["more"])
        scan = self.begin()["scan"]
        self.call("catalog", {"scan":scan,"offset":0,"items":[["new","","","wav",1024]]}, self.nas)
        r = self.cat()
        self.assertEqual((131,1,"scanning"),(r["count"],r["received"],r["state"]))
        with self.assertRaises(Problem):
            self.call("catalog", {"scan":scan,"offset":0,"end":True}, self.nas)
        with self.lib.connect() as c:
            c.execute("UPDATE nas_progress SET deadline=1")
        self.assertEqual(self.cat()["detail"], "timeout")
        self.assertEqual(self.cat()["count"], 131)
        scan = self.begin()["scan"]
        self.call("catalog", {"scan":scan,"offset":0,"end":True}, self.nas)
        self.assertEqual((131,"empty"), (self.cat()["count"], self.cat()["detail"]))
        self.lib.manage("remove", {"id":self.nas_id})
        self.assertEqual(0, self.cat()["count"])
        with self.assertRaises(Problem):
            self.call("claim", {"catalog":True}, self.nas)

    def test_source_failure_and_cancelled_receiver(self):
        def cancelled(*_):
            raise HTTPError("x",409,"cancel",{},None)
        first = self.begin()
        self.assertIsNone(inventory.publish(first, self.nas, self.call, [self.files / "missing"]))
        self.assertEqual(self.cat()["detail"], "source")
        self.assertIsNone(inventory.publish(self.begin(), self.nas, cancelled, [self.files]))
        self.cat(op="cancel")
        self.assertEqual({}, inventory.tags(io.BytesIO(b"ID3")))
        self.assertEqual({}, inventory.tags(io.BytesIO(b"fLaC\x84\xff\xff\xff")))

    def test_order_compact_and_conflict(self):
        import base64
        def order(*indices):
            return base64.b64encode(b"".join(i.to_bytes(2, "big") for i in indices)).decode()
        keys = [f"{i:024x}" for i in range(1000)]
        songs = [dict(key=k, name="Track", source="qq", kind="song") for k in keys]
        with patch.object(self.lib.engine, "query", return_value=songs):
            self.lib.find(dict(q="title", source="mix"))
        r = self.lists(op="create", title="雨夜", keys=keys[:100])
        key = r["selected"]
        for i in range(100, 1000, 100):
            r = self.lists(op="add", list=key, keys=keys[i:i+100])
        base = r["revision"]
        req = dict(op="revise", list=key, base=base, order=order(*reversed(range(1000))))
        self.assertLess(len(json.dumps(req)), 4096)
        r = self.lists(**req)
        self.assertEqual(keys[-1],r["items"][0]["key"])
        with self.assertRaises(Problem) as err:
            self.lists(**req)
        self.assertEqual("list_conflict",err.exception.code)
        for bad in (order(0, 0), order(1000), "AA==", "#", None):
            with self.assertRaises(Problem):
                self.lists(op="revise", list=key, base=r["revision"], order=bad)
        self.assertEqual(r["revision"],self.lists(list=key)["revision"])
        result = self.lists(op="revise",list=key,base=r["revision"],order=order(2, 0))
        self.assertEqual([keys[-3], keys[-1]], [t["key"] for t in result["items"]])
        with self.assertRaises(Problem):
            self.lists(op="delete", list=key, base=r["revision"])
        self.assertEqual(2,self.lists(list=key)["lists"][0]["count"])

    def test_lists(self):
        keys = [f"{i:024x}" for i in range(3)]
        songs = [dict(key=key, name="Title", source="qq", kind="song", extra=dict(hash="hidden")) for key in keys]
        with patch.object(self.lib.engine, "query", return_value=songs):
            self.lib.find(dict(q="Title",source="mix"))
        r = self.lists(op="create", title="通勤", keys=keys[:2])
        k = r["selected"]
        self.assertEqual(2,r["added"])
        self.assertNotIn("extra",r["items"][0])
        self.assertEqual(1,self.lists(op="add",list=k,keys=keys)["added"])
        self.assertEqual(keys[-1], self.lists(op="first",list=k,keys=keys[-1:])["items"][0]["key"])
        self.assertEqual(2,self.lists(op="drop",list=k,keys=keys[:1])["lists"][0]["count"])
        with self.assertRaises(Problem):
            self.lists(op="create",title="通勤")
        with self.assertRaises(Problem):
            self.lists(op="create",title="回滚",keys=[keys[1],"f"*24])
        self.assertEqual(1,len(self.lists()["lists"]))
        self.assertEqual("测试",self.lists(op="rename",title="测试",list=k)["lists"][0]["title"])
        self.assertEqual(1,self.lib.control(dict(op="queue",keys=[keys[-1]]))["count"])
        self.assertFalse(self.lists(op="delete",list=k)["lists"])
        self.assertEqual(1,self.lib.status()["counts"]["waiting"])


if __name__ == "__main__":
    unittest.main()
