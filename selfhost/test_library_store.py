"""No sockets, real books, known tokens or user paths."""
import hashlib
import json
from pathlib import Path
import secrets
import tempfile
import unittest
from unittest.mock import patch

import library_replica
import library_store as db


class LibraryTest(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.owner=Path(tmp.name)/"primary"
        self.mirror=Path(tmp.name)/"mirror"
        self.owner.mkdir()
        self.token=secrets.token_hex(32)
        (self.owner/"library-copy.sha256").write_text(hashlib.sha256(self.token.encode()).hexdigest())
        self.blocks=[]

    def put(self,data):
        name=hashlib.sha256(data).hexdigest()
        code,_=db.route(self.owner,"/library/begin","POST",db.encode(dict(id=name,size=len(data))))
        self.assertEqual(code,200)
        for pos in range(0,len(data),db.CHUNK):
            self.assertEqual(200,db.route(self.owner,"/library/put/"+name+"/"+str(pos//db.CHUNK),
                "POST",data[pos:pos+db.CHUNK])[0])
        return name

    def exchange(self,suffix,data=None):
        if suffix.startswith("get/"):
            self.blocks.append(suffix)
        code,value=db.route(self.owner,"/library/"+suffix,"GET" if data is None else "POST",
                             data or b"","Bearer "+self.token)
        self.assertEqual(200,code)
        return value if isinstance(value,bytes) else db.encode(value)

    def publish(self,base,head,other):
        code,value=db.route(self.owner,"/library/publish","POST",db.encode(dict(base=base,head=head,files=other)))
        self.assertEqual(code,200)
        return value

    def test_publication_is_atomic_local_and_unrelated_to_copy_ack(self):
        head = self.put(b"synthetic index")
        blob = self.put(b"synthetic original")
        root = self.owner / "library-v1"
        first = self.publish("", head, [blob])
        start = db.state(root)
        self.assertRegex(start["publication"], "^[a-f0-9]{32}$")
        self.assertNotIn("publication", first)
        self.assertEqual({"history": start["history"]}, json.loads(self.exchange("manifest")))
        self.assertNotIn("publication", start["history"][0])
        self.exchange("ack", db.encode({"head": head}))
        saved = db.state(root)
        self.assertEqual(start["publication"], saved["publication"])
        body = db.encode(dict(base=head, head=head, files=[blob]))
        with patch.object(db.os, "replace", side_effect=OSError("synthetic interruption")):
            self.assertEqual(503, db.route(self.owner, "/library/publish", "POST", body)[0])
        self.assertEqual(saved, db.state(root))
        self.publish(head, head, [blob])
        self.assertNotEqual(saved["publication"], db.state(root)["publication"])
        self.assertEqual(b"synthetic original", self.exchange("get/" + blob + "/0"))

    def test_resume_replication_and_metadata_only_updates(self):
        self.assertEqual(library_replica.copy(self.mirror,self.exchange),0)
        book=self.put(b"z"*db.CHUNK+b"body")
        head=self.put(b"encrypted notes")
        self.publish("",head,[book])
        def drop(path,data=None):
            if path.endswith("/1"):
                raise OSError("disconnect")
            return self.exchange(path,data)
        with self.assertRaises(OSError):
            library_replica.copy(self.mirror,drop)
        self.assertFalse((self.mirror/"editions.json").exists())
        self.assertEqual(library_replica.copy(self.mirror,self.exchange),1)
        self.assertEqual(self.blocks.count("get/"+book+"/0"),1)
        self.assertEqual(db.sha(self.mirror/(book+".blob")),book)
        self.assertEqual(library_replica.copy(self.mirror,self.exchange),0)
        for i in range(8):
            other=self.put(("revision "+str(i)).encode())
            summary=self.publish(head,other,[book])
            head=other
        self.assertEqual(5,len(summary["versions"]))
        self.assertEqual(library_replica.copy(self.mirror,self.exchange),5)
        self.assertEqual(self.blocks.count("get/"+book+"/0"),1)
        self.assertEqual(json.loads((self.mirror/"editions.json").read_bytes())["history"][0]["head"],head)
        self.assertEqual(db.route(self.owner,"/library/status")[1]["copies"],head)

    def test_disk_full_and_integrity_failures_preserve_last_edition(self):
        key=self.put(b"encrypted")
        self.publish("",key,[])
        library_replica.copy(self.mirror,self.exchange)
        prior=(self.mirror/"editions.json").read_bytes()
        self.publish(key,self.put(b"new revision"),[])
        def damage(path,data=None):
            raw=self.exchange(path,data)
            return b"x"*len(raw) if path.startswith("get/") else raw
        with self.assertRaises(ValueError):
            library_replica.copy(self.mirror,damage)
        self.assertEqual(prior,(self.mirror/"editions.json").read_bytes())
        with patch.object(db,"LIMIT",3):
            code,_=db.route(self.owner,"/library/begin","POST",db.encode(dict(id="a"*64,size=20)))
            self.assertEqual(code,507)
        self.assertEqual(1,library_replica.copy(self.mirror,self.exchange))
