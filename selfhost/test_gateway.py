"""All examples are local fixtures. No real external accounts or URLs."""
from pathlib import Path
from unittest.mock import patch
from wsgiref.util import setup_testing_defaults
from cryptography.hazmat.primitives.asymmetric import ec
import io
import json
import tempfile
import unittest
import zipfile
import time
import feeds
import gateway
import manage
import monitor_node
from test_device_access import signed

SAMPLE = dict(cpu=15,memory=39,memory_gb=4,cores=2,disk=40,disk_gb=120,rx=1,tx=2,uptime=350)


class ServerTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.app = gateway.Gateway(self.root, monitor=False)
        self.key = ec.generate_private_key(ec.SECP256R1())

    def send(self, suffix, method="GET", body=b"", headers=None):
        env = {}
        setup_testing_defaults(env)
        env.update({"PATH_INFO":suffix, "REQUEST_METHOD":method, "CONTENT_LENGTH":str(len(body)),
                    "wsgi.input":io.BytesIO(body)})
        for k, v in (headers or {}).items():
            if k.lower() != "content-length":
                env["HTTP_"+k.upper().replace("-", "_")] = v
        response = []
        data = b"".join(self.app(env, lambda status, headers: response.extend([status, dict(headers)])))
        self.assertEqual("no-store", response[1]["Cache-Control"])
        self.assertEqual(len(data), int(response[1]["Content-Length"]))
        return int(response[0][:3]), data

    def api(self, path, body=None, hub=False, key=None):
        if isinstance(body,dict):
            body = json.dumps(body).encode()
        h = signed(key or self.key,path,body,audience="hub" if hub else "seoul")
        return self.send(("/pulse" if hub else "/pulse-edge")+path,h.command,body or b"",h.headers)

    def activate(self):
        code = manage.pair(self.root)
        self.assertEqual((204,b""), self.api("/device/activate",code.encode(),True))
        self.assertEqual((204,b""), self.api("/device/check"))
        return code

    def test_existing_phone_recovers_only_allowlisted_fields(self):
        root = self.root / "device-profile.json"
        self.activate()
        path = "/device/profile"
        self.assertEqual((404,b""), self.api(path))
        root.write_text(json.dumps(dict(version=1,hub="https://monitor.example/pulse",
            edge="https://svc.example/pulse-edge",secret="never-send",
            labels=dict(linux="office", token="never-send", windows="x"*300),
            defaults=dict(blog="https://user@example.org",key="never-send",pc="desktop"))))
        for hub in (True,False):
            self.assertEqual((401,b""),self.api(path,hub=hub,key=ec.generate_private_key(ec.SECP256R1())))
        self.assertEqual((401,b""),self.send("/pulse/device/profile"))
        self.assertEqual({"version":1,"edge":"https://svc.example/pulse-edge"},json.loads(self.api(path,hub=True)[1]))
        self.assertEqual(dict(version=1,hub="https://monitor.example/pulse",labels={"linux":"office"},
                              defaults={"pc":"desktop"}),json.loads(self.api(path)[1]))
        self.app.accept(SAMPLE)
        self.assertEqual({"linux":"office"},json.loads(self.api("/node")[1])["labels"])
        for bad in ("x"*8193,"null","{","[]",'{"version":1,"edge":"http://bad.example"}'):
            root.write_text(bad)
            self.assertEqual(404,self.api(path,hub=True)[0])
            self.assertEqual(200,self.api("/node")[0])

    def test_binding_rotation_and_replay(self):
        self.assertEqual((204,b""), self.send("/healthz"))
        self.assertEqual((401,b""), self.api("/nodes",hub=True))
        code = self.activate()
        old = self.key
        second = ec.generate_private_key(ec.SECP256R1())
        self.assertEqual((401,b""), self.api("/device/activate",code.encode(),key=second))
        with self.assertRaises(ValueError):
            manage.pair(self.root)
        proof = signed(old)
        self.assertEqual(204, self.send("/pulse/device/check",headers=proof.headers)[0])
        self.assertEqual((401,b""), self.send("/pulse/device/check",headers=proof.headers))
        code = manage.pair(self.root,replace=True)
        self.assertEqual((401,b""), self.api("/device/check"))
        self.assertEqual(204, self.api("/device/activate",code.encode(),key=second)[0])
        manage.revoke(self.root)
        self.assertEqual((401,b""), self.api("/device/check",hub=True,key=second))

    def test_authenticated_package_cache(self):
        import hashlib
        import update_cache
        apk = b"example-android-package"
        digest = hashlib.sha256(apk).hexdigest()
        asset = {"name":"Litz-8.4.apk","digest":"sha256:"+digest,"size":len(apk),"id":123,
                 "browser_download_url":"https://github.com/Tangzishun-Li/Litz-app/releases/download/v8.4/Litz-8.4.apk"}
        data = {"tag_name":"v8.4","assets":[asset]}
        path = "/updates/apk/"+digest
        self.activate()
        self.assertEqual(404,self.api(path)[0])
        self.assertRaises(ValueError,update_cache.store,self.root,data,io.BytesIO(b"different"))
        self.assertEqual("v8.4",update_cache.store(self.root,data,io.BytesIO(apk)))
        self.assertEqual((401,b""),self.send("/pulse-edge"+path))
        self.assertEqual(404,self.api(path,hub=True)[0])
        self.assertEqual(data,json.loads(self.api("/updates/latest")[1]))
        self.assertEqual((200,apk),self.api(path))
        for selection,expected in [("bytes=8-",(206,apk[8:])),("bytes=0-11",(416,b"")),("bytes=1024-",(416,b""))]:
            h=signed(self.key,path,audience="seoul")
            self.assertEqual(expected,self.send("/pulse-edge"+path,headers=dict(dict(h.headers),Range=selection)))
        self.assertEqual(404,self.api(path[:-1]+"z")[0])
        self.assertRaises(ValueError,update_cache.manifest,dict(data,prerelease=True))
        asset["browser_download_url"]="https://example.org/different"
        self.assertRaises(ValueError,update_cache.manifest,data)

    def test_node_lifecycle(self):
        self.activate()
        self.app.accept(SAMPLE)
        self.assertEqual(15,json.loads(self.api("/node")[1])["cpu"])
        invite = json.loads(self.api("/links/pair",dict(name="Example",kind="node"))[1])
        payload = json.dumps({"kind":"node","code":invite["code"]}).encode()
        def agent(path, data, headers=None):
            return self.send("/pulse-edge/agent/"+path,"POST",data,headers)
        answer = agent("join",payload)
        self.assertEqual(200,answer[0])
        hdr = {"Authorization":"Bearer "+json.loads(answer[1])["token"]}
        self.assertEqual(401,agent("join",payload)[0])
        self.assertEqual(401,agent("claim",b"{}",hdr)[0])
        data = json.dumps(SAMPLE).encode()
        self.assertEqual(200,agent("report",data,hdr)[0])
        self.assertEqual(401,self.send("/pulse/nodes",headers=hdr)[0])
        status,summary = self.api("/nodes",hub=True)
        self.assertEqual(200,status)
        self.assertEqual(39,json.loads(summary)["nodes"][invite["id"]]["memory"])
        self.assertNotIn(invite["code"].encode(),summary)
        self.assertNotIn(hdr["Authorization"][7:].encode(),summary)
        self.assertEqual(200,self.api("/links/remove",dict(id=invite["id"]))[0])
        self.assertEqual(401,agent("report",data,hdr)[0])
        self.assertEqual("https://server.invalid/pulse-edge/agent/",monitor_node.endpoint("https://server.invalid/"))
        with self.assertRaises(ValueError):
            monitor_node.endpoint("http://demo.invalid/")

    def test_separate_backup_scope(self):
        path="/backup/Litz-backup.zip"
        hdr={"Authorization":"Bearer "+manage.backup_token(self.root)}
        self.assertEqual((401,b""),self.send(path))
        self.assertEqual(404,self.send(path,headers=hdr)[0])
        buf=io.BytesIO()
        with zipfile.ZipFile(buf,"w") as z:
            z.writestr("litz-v1.enc", b"LITZBAK1"+b"x"*512)
        data=buf.getvalue()
        self.assertEqual(201,self.send(path,"PUT",data,hdr)[0])
        self.assertEqual(412,self.send(path,"PUT",data,{**hdr,"If-None-Match":"*"})[0])
        self.assertEqual(400,self.send(path,"PUT",b"x"*150,hdr)[0])
        self.assertEqual((200,data),self.send(path,headers=hdr))
        self.assertEqual(401,self.send("/pulse/nodes",headers=hdr)[0])
        manage.backup_token(self.root)
        self.assertEqual(401,self.send(path,headers=hdr)[0])

    def test_quota_filters(self):
        self.activate()
        self.assertEqual(503,self.api("/codex")[0])
        value=dict(id="codex-local",measuredAt=int(time.time()),windows=[
            dict(label="5h",remaining=70,resetsAt=int(time.time())+3200,hidden="private")])
        (self.root/"codex.json").write_text(json.dumps(dict(subscriptions=[value],other="private")))
        status,data=self.api("/codex")
        self.assertEqual(200,status)
        self.assertNotIn(b"private",data)
        self.assertEqual(70,json.loads(data)["windows"][0]["remaining"])
        self.assertEqual(404,self.api("/quota/unknown",b"foo")[0])

    def test_noninteractive_configuration(self):
        good = dict(base="https://rss.example.org/",user="fixture",password="fixture-only")
        manage.import_config(self.root, "rss", json.dumps(good).encode())
        path = self.root/"rss.json"
        first = path.read_bytes()
        self.assertEqual("https://rss.example.org", json.loads(first)["base"])
        for obj in (dict(good,base="http://rss.example.org"),dict(good,extra=1),
                    dict(good,refreshToken="withoutHook"),dict(good,user="bad\n"),{}):
            with self.assertRaises(ValueError):
                manage.import_config(self.root, "rss", json.dumps(obj).encode())
            self.assertEqual(first,path.read_bytes())
        row = dict(id="codex-local",measuredAt=int(time.time()),windows=[
            dict(label="5h",remaining=60,other="private")],private="private")
        manage.import_config(self.root, "codex", json.dumps(dict(subscriptions=[row])).encode())
        self.assertNotIn(b"private",(self.root/"codex.json").read_bytes())
        row["measuredAt"] -= 10000
        with self.assertRaises(ValueError):
            manage.import_config(self.root, "codex", json.dumps(dict(subscriptions=[row])).encode())
        self.assertEqual(60, gateway.codex(self.root)["windows"][0]["remaining"])

    def test_fresh_rss(self):
        self.activate()
        self.assertTrue(json.loads(self.api("/rss")[1])["feedUnavailable"])
        config = dict(base="https://rss.example.org",user="test",password="fake-fixture")
        path=self.root/"rss.json"
        path.write_text(json.dumps(config))
        edits=[]
        def fixture(url,form=None,auth=None,limit=0):
            if url.endswith("ClientLogin"):
                self.assertEqual("fake-fixture",form["Passwd"])
                return "SID=discard\nAuth=abc=x\n"
            if url.startswith("https://www.youtube.com/"):
                return '<link rel="canonical" href="https://www.youtube.com/channel/UCABCDEFGHIJKLMNOPQRSTUV">'
            self.assertEqual("GoogleLogin auth=abc=x",auth)
            if "subscription/list" in url:
                return json.dumps({"subscriptions":[dict(id="feed/41",title="样例",url="https://rss.invalid/?secret",
                                                          categories=[dict(label="示例")])]})
            if "tag/list" in url:
                return json.dumps({"tags":[dict(id="user/-/label/空分类", type="folder")]})
            if "unread-count" in url:
                return json.dumps({"unreadcounts":[dict(id="feed/41",count=14)]})
            if url.endswith("token"):
                return "protected"
            if url.endswith("subscription/edit"):
                edits.append(form)
                return "OK"
            self.fail("unexpected API")
        with patch.object(feeds,"read",fixture):
            status,raw=self.api("/rss")
            self.assertEqual(200,status)
            self.assertNotIn(b"secret",raw)
            report=json.loads(raw)
            self.assertNotIn("refresh",report["capabilities"])
            self.assertEqual(14,report["feeds"][0]["unread"])
            self.assertEqual(2,len(report["categories"]))
            dest=str(report["categories"][0]["id"])
            self.assertEqual(200,self.api("/rss/rename/41",dict(title="改名"))[0])
            self.assertEqual("改名",edits[-1]["t"])
            self.assertEqual(200,self.api("/rss/move/41/"+dest,{})[0])
            self.assertEqual("user/-/label/空分类",edits[-1]["a"])
            channel=json.loads(self.api("/rss/channel",dict(handle="test"))[1])["id"]
            self.assertEqual(200,self.api("/rss/add/youtube/"+channel+"/"+dest,b"")[0])
            self.assertEqual("subscribe",edits[-1]["ac"])
            self.assertTrue(edits[-1]["s"].endswith(channel))
            self.assertEqual(400,self.api("/rss/add/bili/88/"+dest,{})[0])
            self.assertEqual(409,self.api("/rss/refresh",b"")[0])
            self.assertEqual(404,self.api("/rss/rename/42",dict(title="test"))[0])
        with patch.object(feeds,"read",side_effect=OSError("secret")):
            status,data=self.api("/rss")
            self.assertNotIn(b"secret",data)
            self.assertTrue(json.loads(data)["feedUnavailable"])
