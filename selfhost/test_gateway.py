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

    def test_gateway_status_requires_an_activated_phone_and_signed_edge_get(self):
        path = "/gateway/status"
        with patch.object(gateway.gateway_status, "read", return_value=b'{"now":1}') as read:
            self.assertEqual((401, b""), self.send("/pulse-edge" + path))
            self.assertEqual((401, b""), self.api(path))
            self.activate()
            self.assertEqual(404, self.api(path, hub=True)[0])
            self.assertEqual(405, self.api(path, body={})[0])
            self.assertEqual((401, b""), self.api(path, key=ec.generate_private_key(ec.SECP256R1())))
            req = signed(self.key, path, None, audience="seoul")
            req.headers["Authorization"] = "Bearer synthetic"
            self.assertEqual(400, self.send("/pulse-edge" + path, headers=req.headers)[0])
            read.assert_not_called()
            req = signed(self.key, path, None, audience="seoul")
            self.assertEqual((200, b'{"now":1}'), self.send("/pulse-edge" + path, headers=req.headers))
            self.assertEqual((401, b""), self.send("/pulse-edge" + path, headers=req.headers))
            read.assert_called_once_with()
        with patch.dict("os.environ", {"LITZ_GATEWAY_URL": "", "LITZ_GATEWAY_TOKEN_FILE": ""}):
            self.assertEqual(404, self.api(path)[0])
            self.assertEqual((204, b""), self.api("/device/check"))

    def test_authenticated_audio_range_and_upstream_fallback(self):
        from contextlib import contextmanager
        from email.message import Message
        path="/music/preview/"+"d"*24
        self.assertEqual(401,self.send("/pulse-edge"+path)[0])
        self.activate()
        mode=[200]
        released=[]
        @contextmanager
        def feed(key,lyric,request):
            self.assertEqual(key,"d"*24)
            self.assertFalse(lyric)
            raw=io.BytesIO(b"456" if mode[0]==206 else b"0123456789")
            raw.status=mode[0]
            raw.headers=Message()
            raw.headers["Content-Type"]="audio/mpeg"
            raw.headers["Content-Length"]=str(len(raw.getvalue()))
            if raw.status==206:
                raw.headers["Content-Range"]="bytes 4-6/10"
            try:
                yield raw
            finally:
                released.append(True)
        def ask(r):
            h=signed(self.key,path,None,audience="seoul")
            h.headers["Range"]=r
            return self.send("/pulse-edge"+path,h.command,b"",h.headers)
        with patch.object(self.app.db,"preview",feed):
            self.assertEqual((200,b"0123456789"),self.api(path))
            self.assertEqual((206,b"456789"),ask("bytes=4-"))
            self.assertEqual((206,b"456"),ask("bytes=4-6"))
            self.assertEqual(416,ask("bytes=10-")[0])
            self.assertEqual(416,ask("bytes=4-8,9-12")[0])
            mode[0]=206
            self.assertEqual((206,b"456"),ask("bytes=4-6"))
            self.assertEqual(502,ask("bytes=2-6")[0])
            self.assertEqual(6,len(released))

    def test_music_session_requires_the_signed_edge_post_and_explicit_opt_in(self):
        path = "/music/netease"
        body = b'{"op":"status"}'
        self.assertEqual(401, self.send("/pulse-edge" + path, "POST", body)[0])
        self.activate()
        with patch.dict("os.environ", {"LITZ_NETEASE_ADMIN_FILE": ""}):
            self.assertEqual(404, self.api(path, body, hub=True)[0])
            self.assertEqual(404, self.api(path)[0])
            self.assertEqual(401, self.api(path, b"x" * 4097)[0])
            signed_request = signed(self.key, path, body, audience="seoul")
            reply = self.send("/pulse-edge" + path, "POST", body, signed_request.headers)
            self.assertEqual((200, {"version": 1, "enabled": False}), (reply[0], json.loads(reply[1])))
            self.assertEqual(401, self.send("/pulse-edge" + path, "POST", body, signed_request.headers)[0])
            self.assertEqual(400, self.api(path, b'{"op":"bind","op":"status"}')[0])
            self.assertEqual(400, self.api(path, {"op":"status","source":"other"})[0])
            self.assertEqual(400, self.api(path, {"op":"setup"})[0])
            self.assertEqual(404, self.api("/music/cookies", {})[0])
            self.assertEqual(404, self.api("/music/login", {})[0])
            self.assertEqual(401, self.api(path, body, key=ec.generate_private_key(ec.SECP256R1()))[0])

    def test_library_requires_phone_and_seals_only_complete_revisions(self):
        import hashlib
        import secrets
        self.activate()
        self.assertEqual(401,self.send("/pulse-edge/library/status")[0])
        self.assertEqual(404,self.api("/library/status",hub=True)[0])
        self.assertEqual(401,self.api("/device/activate",b"x"*4097)[0])
        self.assertEqual(401,self.api("/library/put/bad/0",b"x"*4097)[0])
        self.assertEqual(401,self.api("/library/publish",b"x"*524289)[0])
        def put(data):
            key=hashlib.sha256(data).hexdigest()
            meta=dict(id=key,size=len(data))
            self.assertEqual(0,json.loads(self.api("/library/begin",meta)[1])["offset"])
            self.assertEqual(404,self.api("/library/get/"+key+"/0")[0])
            for i in range(0,len(data),524288):
                self.assertEqual(i,json.loads(self.api("/library/begin",meta)[1])["offset"])
                code,out=self.api("/library/put/"+key+"/"+str(i//524288),data[i:i+524288])
                self.assertEqual(200,code)
                self.assertEqual(min(len(data),i+524288),json.loads(out)["offset"])
            self.assertTrue(json.loads(self.api("/library/begin",meta)[1])["complete"])
            return key
        content=b"a"*524288+b"complete"
        book=put(content)
        head=put(b"protected index")
        self.assertEqual(404,self.api("/library/get/"+head+"/0")[0])
        self.assertEqual(409,self.api("/library/publish",dict(base="",head=head,files=["f"*64]))[0])
        revision=dict(base="",head=head,files=[book])
        self.assertEqual(200,self.api("/library/publish",revision)[0])
        self.assertEqual(409,self.api("/library/publish",revision)[0])
        self.assertEqual((200,b"complete"),self.api("/library/get/"+book+"/1"))
        self.assertEqual(404,self.api("/library/get/"+book+"/2")[0])
        self.assertEqual(400,self.api("/library/begin",dict(id="../bad",size=1))[0])
        self.assertEqual(200,self.api("/library/begin",dict(id="e"*64,size=3))[0])
        self.assertEqual(422,self.api("/library/put/"+"e"*64+"/0",b"bad")[0])
        self.assertEqual(401,self.send("/pulse-edge/library/copy/manifest")[0])
        secret=secrets.token_hex(32)
        (self.root/"library-copy.sha256").write_text(hashlib.sha256(secret.encode()).hexdigest())
        h={"Authorization":"Bearer "+secret}
        prefix="/pulse-edge/library/copy/"
        self.assertEqual(200,self.send(prefix+"manifest",headers=h)[0])
        self.assertEqual(404,self.send(prefix+"publish","POST",b"{}",h)[0])
        self.assertEqual(401,self.send("/pulse-edge/library/status",headers=h)[0])
        self.assertEqual((200,b"complete"),self.send(prefix+"get/"+book+"/1",headers=h))
        self.assertEqual(200,self.send(prefix+"ack","POST",json.dumps(dict(head=head)).encode(),h)[0])
        self.assertEqual(head,json.loads(self.api("/library/status")[1])["copies"])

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

    def test_previews_need_a_bound_device_and_cannot_replace_latest(self):
        import hashlib
        import update_cache
        def row(version, preview=True):
            apk = version.encode()
            tag, name = "v"+version, f"Litz-{version}.apk"
            asset = dict(name=name, digest="sha256:"+hashlib.sha256(apk).hexdigest(), size=len(apk),
                         browser_download_url=f"https://github.com/{update_cache.PROJECT}/releases/download/{tag}/{name}")
            data = dict(tag_name=tag, assets=[asset])
            if preview:
                data.update(prerelease=True, draft=False)
            return data
        stable = row("5.2.3", False)
        early = row("5.2.4-reader")
        latest = row("5.2.10-reader")
        music = row("5.2.4-music")
        bad = [stable, dict(music, draft=True), dict(early, prerelease=False),
               dict(early, prerelease="true"), row("5.2.4-internal"), "invalid", None]
        self.assertEqual({}, update_cache.preview_catalog(bad))
        self.assertEqual({"music":music, "reader":latest},
                         update_cache.preview_catalog([latest, early, music, *bad]))
        self.assertEqual({}, update_cache.preview_catalog([music,music]))
        self.assertRaises(ValueError, update_cache.manifest, music)
        self.assertRaises(ValueError, update_cache.manifest, stable, preview=True)
        self.assertRaises(ValueError, update_cache.manifest, dict(early, assets=early["assets"]*2), preview=True)
        self.activate()
        path = "/updates/previews"
        self.assertEqual((401,b""), self.send("/pulse-edge"+path))
        self.assertEqual(404, self.api(path,hub=True)[0])
        self.assertEqual((200,b"[]"), self.api(path))
        update_cache.store(self.root, stable, io.BytesIO(b"5.2.3"))
        def save(data):
            update_cache.store(self.root,data,io.BytesIO(data["tag_name"][1:].encode()),preview=True)
        save(early)
        save(music)
        self.assertEqual([music,early], json.loads(self.api(path)[1]))
        target = "/updates/apk/" + early["assets"][0]["digest"][7:]
        self.assertEqual((401,b""), self.send("/pulse-edge"+target))
        self.assertEqual((200,b"5.2.4-reader"), self.api(target))
        self.assertRaises(ValueError, update_cache.store, self.root, latest, io.BytesIO(b"bad"), preview=True)
        self.assertEqual([music,early], json.loads(self.api(path)[1]))
        save(latest)
        self.assertEqual(404, self.api(target)[0])
        self.assertEqual([music,latest], json.loads(self.api(path)[1]))
        (self.root/"updates"/"preview-reader.json").write_text(json.dumps(music))
        self.assertEqual([music], json.loads(self.api(path)[1]))
        self.assertEqual(stable, json.loads(self.api("/updates/latest")[1]))

    def test_process_costs_are_read_only_after_binding_and_agent_consent(self):
        path="/processes/seoul"
        self.assertEqual(401,self.send("/pulse-edge"+path)[0])
        self.activate()
        self.assertEqual(200,self.api(path)[0])
        self.assertTrue(json.loads(self.api(path)[1])["cached"])
        self.assertEqual(404,self.api("/processes/pc")[0])
        self.assertEqual(404,self.api(path,dict(cmd="ignored"))[0])
        invite=json.loads(self.api("/links/pair",dict(name="Lab",kind="node"))[1])
        p="/processes/"+invite["id"]
        edge="/pulse-edge/agent/"
        data=json.dumps(dict(kind="node",code=invite["code"])).encode()
        token=json.loads(self.send(edge+"join","POST",data)[1])["token"]
        hdr={"Authorization":"Bearer "+token}
        def post(action,obj):
            return self.send(edge+action,"POST",json.dumps(obj).encode(),hdr)
        self.assertEqual(200,post("report",SAMPLE)[0])
        self.assertEqual(409,self.api(p)[0])
        self.assertEqual(403,post("process",{})[0])
        def advance():
            with self.app.db.connect() as c:
                c.execute("UPDATE clients SET seen=0")
        advance()
        payload=dict(SAMPLE,manualProcesses=True)
        self.assertNotIn("processRequest",json.loads(post("report",payload)[1]))
        self.assertTrue(json.loads(self.api(p)[1])["waiting"])
        advance()
        request=json.loads(post("report",payload)[1])["processRequest"]
        row=dict(name="Index",cpu=7.5,count=3,ram=4096)
        job=dict(request=request,report=dict(rows=[row],total=1,ms=350,skipped=0))
        self.assertEqual(200,post("process",job)[0])
        self.assertEqual(409,post("process",job)[0])
        self.assertEqual([row],json.loads(self.api(p)[1])["rows"])
        self.assertNotIn(b"Index",self.api("/nodes",hub=True)[1])
        self.assertEqual(200,self.api("/links/remove",dict(id=invite["id"]))[0])
        self.assertEqual(404,self.api(p)[0])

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
            self.assertEqual(["network"], json.loads(data)["problems"])

    def test_rss_missing_or_invalid_counts_are_not_read_as_zero(self):
        self.activate()
        (self.root / "rss.json").write_text(json.dumps(
            dict(base="https://rss.invalid", user="fixture", password="fixture")))
        def fixture(url, form=None, auth=None, limit=0):
            if url.endswith("ClientLogin"):
                return "Auth=fixture"
            if "subscription/list" in url:
                return json.dumps({"subscriptions": [{"id": "feed/" + str(n)} for n in range(1, 6)]})
            if "tag/list" in url:
                return '{"tags":[]}'
            if "unread-count" in url:
                return json.dumps({"unreadcounts": [
                    dict(id="feed/1", count=0), dict(id="feed/2", count="9", newestItemTimestampUsec="1760000123456789"),
                    dict(id="feed/3", count=-1), dict(id="feed/4", count=True)]})
            self.fail("unexpected request")
        with patch.object(feeds, "read", fixture):
            status, raw = self.api("/rss")
        self.assertEqual(200, status)
        state = json.loads(raw)
        self.assertEqual(["counts"], state["problems"])
        self.assertEqual([0, 9, None, None, None], [row.get("unread") for row in state["feeds"]])
        self.assertEqual(1760000123, state["feeds"][1]["newest"])
        self.assertNotIn("checked", state["feeds"][1])
        self.assertEqual("Uncategorized", state["categories"][0]["title"])

    def test_rss_preview_is_signed_scoped_paginated_and_read_only(self):
        path = self.root / "rss.json"
        config = dict(base="https://rss.invalid", user="first", password="fixture")
        path.write_text(json.dumps(config))
        self.assertEqual(401, self.send("/pulse-edge/rss/preview", "POST", b"{}")[0])
        self.activate()
        streams = []
        switch = False
        def fixture(url, form=None, auth=None, limit=0):
            if url.endswith("ClientLogin"):
                return "Auth=fake"
            self.assertIsNone(form)
            if "subscription/list" in url:
                return json.dumps({"subscriptions": [dict(id="feed/41", title="一周观察")]})
            if "tag/list" in url or "unread-count" in url:
                raise TimeoutError("private")
            self.assertIn("/stream/contents/feed/41?", url)
            streams.append(url)
            if switch:
                path.write_text(json.dumps(dict(config, user="second")))
            row = dict(id="tag:article/00001", title="甲 &amp; 乙", published=123456,
                       origin={"streamId": "feed/41", "feedUrl": "private"},
                       categories=["user/-/state/com.google/starred"],
                       summary={"content": '<p>第一段</p><script>private</script><span hidden>private</span>'
                                '<p style="display: none">private</p><img src="private"><p>第二段</p>'})
            return json.dumps({"items": [row, row, dict(row, id="other", origin={"streamId": "feed/42"}),
                                         dict(row, id="read", categories=["user/-/state/com.google/read"])],
                               "continuation": "00099"})
        with patch.object(feeds, "read", fixture):
            state = json.loads(self.api("/rss")[1])
            self.assertFalse(streams)
            self.assertIn("preview", state["capabilities"])
            self.assertEqual(["folders", "counts"], state["problems"])
            self.assertNotIn("unread", state["feeds"][0])
            body = dict(feed=41, account=state["account"], view="unread")
            url = "/rss/preview"
            self.assertEqual(405, self.api(url)[0])
            self.assertEqual(409, self.api(url, {"feed": 41})[0])
            self.assertEqual(404, self.api(url, dict(body, feed=42))[0])
            for invalid in [dict(limit=13), dict(limit=True), dict(view="delete"), dict(cursor="../1")]:
                self.assertEqual(400, self.api(url, dict(body, **invalid))[0])
            self.assertFalse(streams)
            status, raw = self.api(url, body)
            self.assertEqual(200, status)
            self.assertNotIn(b"private", raw)
            batch = json.loads(raw)
            self.assertEqual(body["account"], batch["account"])
            self.assertEqual(["tag:article/00001"], [item["id"] for item in batch["items"]])
            self.assertEqual("第一段\n第二段", batch["items"][0]["summary"])
            self.assertEqual("甲 & 乙", batch["items"][0]["title"])
            self.assertEqual("00099", batch["next"])
            self.assertIn("xt=user%2F-%2Fstate%2Fcom.google%2Fread", streams[0])
            second = json.loads(self.api(url, dict(body, cursor=batch["next"], view="starred"))[1])
            self.assertIsNone(second["next"])
            self.assertIn("c=00099", streams[1])
            self.assertIn("it=user%2F-%2Fstate%2Fcom.google%2Fstarred", streams[1])
            self.assertEqual(2, len(streams))
            switch = True
            status, raw = self.api(url, body)
            self.assertEqual(409, status)
            self.assertNotIn(b"tag:article", raw)
            self.assertEqual(409, self.api(url, body)[0])
            self.assertEqual(409, self.api("/rss/rename/41", dict(body, title="旧请求"))[0])
            self.assertNotEqual(state["account"], json.loads(self.api("/rss")[1])["account"])
            self.assertEqual(3, len(streams))

    def test_rss_inbox_requires_active_account_and_returns_only_subscribed_text(self):
        path = self.root / "rss.json"
        config = dict(base="https://rss.invalid", user="first", password="fixture")
        path.write_text(json.dumps(config))
        self.assertEqual(401, self.send("/pulse-edge/rss/inbox", "POST", b"{}")[0])
        self.activate()
        streams = []
        switch = False

        def fixture(url, form=None, auth=None, limit=0):
            if url.endswith("ClientLogin"):
                return "Auth=fixture"
            self.assertIsNone(form)
            if "subscription/list" in url:
                return json.dumps({"subscriptions": [
                    {"id": "feed/41", "iconUrl": "/f.php?h=1abc23da&t=1700000000",
                     "url": "https://feeds.invalid/private?token=private"},
                    {"id": "feed/42", "iconUrl": "https://icon.invalid/icon?token=private",
                     "htmlUrl": "https://web.invalid/private?token=private"}]})
            if "tag/list" in url or "unread-count" in url:
                raise TimeoutError()
            self.assertIn("/stream/contents/", url)
            streams.append(url)
            self.assertEqual(8 * 1024 * 1024, limit)
            if "c=019" in url:
                return json.dumps({"items": [
                    dict(id="featured", title="沿海", origin={"streamId": "feed/41"},
                         summary={"content": "短摘要"}, content={"content": '<p>一条漫长的沿海公路</p>'
                         '<img data-original="https://images.invalid/sea.jpg?w=800&amp;utm_source=private">'
                         '<img src="https://images.invalid/pixel.gif"><img src="https://images.invalid/a?key=private">'
                         '<img src="https://local.lan/b"><img src="https://images.invalid:8080/c">'
                         '<img style="width: 1px;" src="https://images.invalid/d">'
                         '<img srcset="https://images.invalid/high.jpg 2x, https://images.invalid/low.jpg 1x">'}),
                    dict(id="enclosed", origin={"streamId": "feed/42"}, summary={"content": "林间"},
                         alternate=[{"href": "https://web.invalid/notes/view"}],
                         enclosure=[{"type": "audio/mpeg", "href": "/private"},
                                    {"type": "image/jpeg", "href": "cover.jpg"}]),
                    dict(id="secondary", origin={"streamId": "feed/42"},
                         summary={"content": '<img src="https://images.invalid/summary.jpg">短摘要'},
                         content={"content": "<p>这是没有插图的较长正文</p>"}),
                    dict(id="foreign", origin={"streamId": "feed/43"}, thumbnail="https://other.invalid/private")]})
            if "c=018" in url:
                body = ('<base href="https://wrong.invalid/"><p>晨光</p><figure></figure>'
                        '<img src="lake.jpg" alt="  湖 面 " onerror="private">'
                        '<img src="https://private@image.invalid/a"><img src="http://image.invalid/b">'
                        '<img src="data:image/gif,private"><img hidden src="private">'
                        '<img style="opacity: 0" src="private"><img width="1" src="private">'
                        '<img src="https://127.0.0.1/private"><img src="https://[::1]/private">'
                        '<div hidden><img src="private"></div><img src="https://bad.invalid:99999/a">'
                        '<p>日暮</p><img data-src="//images.invalid/c" src="private">')
                return json.dumps({"items": [dict(id="p", author="<b>合成编辑</b>", origin={"streamId": "feed/41"},
                    alternate=[{"href": "https://article.invalid/walk/start"}], summary={"content": body})]})
            if "c=009" in url:
                long = dict(id="long", origin={"streamId": "feed/41"}, categories=[],
                            summary={"content": "<h1>标题</h1><p>" + "正文" * 50000 + "</p>"})
                return json.dumps({"items": [long], "continuation": "010"})
            if switch:
                path.write_text(json.dumps(dict(config, user="second")))
            row = dict(id="tag:article/001", title="序章", origin={"streamId": "feed/41"},
                       alternate=[{"href": "javascript:private"}, {"href": "https://example.org/post"}],
                       categories=["user/-/state/com.google/starred"], summary={"content":
                           '<h2 class="private">湿地</h2><p>鹭鸟与<b>落日</b></p><script>private</script>'
                           '<p hidden>private</p><img src="private"><pre>1\n2</pre>'})
            return json.dumps({"items": [row, row, dict(row, id="other", origin={"streamId": "feed/99"}),
                                          dict(row, id="tag:article/002", origin={"streamId": "feed/42"},
                                               alternate=[{"href": "https://private@example.org/"}])],
                               "continuation": "003"})

        with patch.object(feeds, "read", fixture):
            state = json.loads(self.api("/rss")[1])
            self.assertIn("inbox", state["capabilities"])
            self.assertIn("articleFlags", state["capabilities"])
            self.assertFalse(streams)
            body = dict(account=state["account"])
            self.assertEqual(409, self.api("/rss/inbox", {})[0])
            self.assertEqual(404, self.api("/rss/inbox", dict(body, feed=99))[0])
            self.assertEqual(400, self.api("/rss/inbox", dict(body, limit=13))[0])
            self.assertFalse(streams)
            status, raw = self.api("/rss/inbox", body)
            self.assertEqual(200, status)
            self.assertNotIn(b"private", raw)
            self.assertIn("user/-/state/com.google/reading-list?", streams[0])
            page = json.loads(raw)
            self.assertEqual([41, 42], [x["feed"] for x in page["items"]])
            self.assertEqual("https://example.org/post", page["items"][0]["link"])
            self.assertEqual("", page["items"][1]["link"])
            self.assertEqual("<h2>湿地</h2><p>鹭鸟与<b>落日</b></p><pre>1\n2</pre>", page["items"][0]["content"])
            self.assertNotIn("images", page["items"][0])
            plain = json.loads(self.api("/rss/inbox", dict(body, cursor="018", inlineImages="true"))[1])
            self.assertEqual("<p>晨光</p><p>日暮</p>", plain["items"][0]["content"])
            self.assertNotIn("images", plain["items"][0])
            self.assertNotIn("author", plain["items"][0])
            pictures = json.loads(self.api("/rss/inbox", dict(body, cursor="018", inlineImages=True, includeAuthor=True))[1])
            picture = pictures["items"][0]
            self.assertEqual("合成编辑", picture["author"])
            self.assertEqual("<p>晨光</p><figure></figure><p>日暮</p><figure></figure>", picture["content"])
            self.assertEqual([{"src": "https://article.invalid/walk/lake.jpg", "alt": "湖 面"},
                              {"src": "https://images.invalid/c", "alt": ""}], picture["images"])
            self.assertNotIn("private", str(pictures))
            self.assertNotIn("sourceIcon", picture)
            self.assertNotIn("thumbnail", picture)
            old = json.loads(self.api("/rss/inbox", dict(body, cursor="019", includeMedia="true"))[1])
            self.assertEqual("短摘要", old["items"][0]["content"])
            self.assertNotIn("thumbnail", old["items"][1])
            richer = json.loads(self.api("/rss/inbox", dict(body, cursor="019", inlineImages=True,
                                                           includeMedia=True))[1])
            self.assertEqual(richer, json.loads(self.api("/rss/inbox", dict(
                body, cursor="019", inlineImages=True, includeMedia=True, includePrivateImages=True))[1]))
            self.assertNotIn("private", str(richer))
            self.assertEqual(["featured", "enclosed", "secondary"], [row["id"] for row in richer["items"]])
            sky, forest, article = richer["items"]
            self.assertEqual("https://rss.invalid/f.php?h=1abc23da&t=1700000000", sky["sourceIcon"])
            favicon = "https://rss.invalid/f.php?"
            for ok in ("1abc23da", "h=1abc23da", "h=1abc23da&t=1700000000",
                       "h=q2-Yx7_xo4s", "h=q2-Yx7_xo4s&t=1700000000"):
                self.assertEqual(favicon + ok, feeds.media_url(favicon + ok))
            for bad in ("h=test", "h=12345", "h=abc123&t=", "h=abc123&t=1.5", "h=abc123&t=-1",
                        "h=abc123&t=1234567890123", "h=abc123&h=abc123", "t=10&h=abc123", "h=abc123&w=128",
                        "h=abc123&utm_source=demo", "w=100", "abcdef&t=5", "h=%61bc123", "h=abc123&t=0&key=test",
                        "q2-Yx7_xo4s", "h=q2-Yx7_xo4", "h=q2-Yx7_xo4ss", "h=q2-Yx7_xo4s=", "h=q2-Yx7_xo4s&t=1&w=2"):
                self.assertIsNone(feeds.media_url(favicon + bad))
            self.assertIsNone(feeds.media_url("https://rss.invalid/f.php/extra?h=abc123"))
            self.assertEqual("一条漫长的沿海公路", sky["summary"])
            self.assertEqual("https://images.invalid/sea.jpg?w=800", sky["thumbnail"])
            self.assertEqual([sky["thumbnail"], "https://images.invalid/high.jpg"],
                             [image["src"] for image in sky["images"]])
            self.assertEqual("https://web.invalid/favicon.ico", forest["sourceIcon"])
            self.assertEqual("https://web.invalid/notes/cover.jpg", forest["thumbnail"])
            self.assertEqual("https://images.invalid/summary.jpg", article["thumbnail"])
            self.assertEqual([], article["images"])
            self.assertEqual("<p>这是没有插图的较长正文</p>", article["content"])
            only = json.loads(self.api("/rss/inbox", dict(body, cursor="019", includeMedia=True))[1])["items"][0]
            self.assertEqual(sky["thumbnail"], only["thumbnail"])
            self.assertNotIn("images", only)
            self.assertNotIn("<figure>", only["content"])
            resized = "https://images.invalid/cover.jpg@672w_378h_1c.webp"
            self.assertEqual(resized, feeds.media_url(resized))
            self.assertIsNone(feeds.media_url("https://images.invalid/user@site.invalid/file.png"))
            for url in ["https://127.1/x", "https://0x7f000001/x", "https://localhost/x",
                        "https://news.invalid/token/private", "https://images.invalid/t?%74oken=private",
                        "https://images.invalid/open.gif", "https://images.invalid/1x1.png",
                        "https://images.invalid/banner?h=1", "https://images.invalid/%2574oken/private",
                        "https://images.invalid/x?width=2&signature=private", "https://[::1]/x"]:
                self.assertIsNone(feeds.media_url(url))
            parser = feeds.ArticleBody("https://example.invalid/")
            parser.feed('<img src="pic">' * 20)
            parser.close()
            self.assertEqual(16, len(parser.images))
            self.assertEqual(16, parser.text.count(parser.marker))
            single = json.loads(self.api("/rss/inbox", dict(body, feed=42, cursor="003"))[1])
            self.assertEqual([42], [x["feed"] for x in single["items"]])
            self.assertIsNone(single["next"])
            long = json.loads(self.api("/rss/inbox", dict(body, cursor="009", view="unread"))[1])
            self.assertTrue(long["items"][0]["truncated"])
            self.assertEqual(48000, len(long["items"][0]["content"]))
            self.assertEqual("010", long["next"])
            self.assertIn("xt=", streams[-1])
            switch = True
            self.assertEqual(409, self.api("/rss/inbox", body)[0])

    def test_rss_digest_inline_images_opt_in_only_preserves_headings_and_last_item(self):
        sections, n = [], 0
        for heading, count in (("🔥 最近在升温", 5), ("值得早发现", 8), ("中国大陆实用项目", 2), ("往年精选", 2)):
            sections.append(f"<h2>{heading}</h2>")
            for _ in range(count):
                n += 1
                sections.append(f'<p><strong><a href="https://github.com/example/demo-{n}">example/demo-{n}</a>'
                                f' · 标题 {n}</strong><br>简介 {n}<br><img src="https://images.invalid/{n}.jpg"'
                                f' alt="图注 {n}"><br><em>图注 {n}</em><br>场景<br>说明<br>结尾 {n}</p>')
        raw = "".join(sections)

        def inbox(body, summary="短摘要", **options):
            entry = dict(id="digest", origin={"streamId": "feed/41"}, summary={"content": summary},
                         content={"content": body})
            page = feeds.preview(lambda _: json.dumps({"items": [entry]}), dict(includeMedia=True, **options),
                                 [{"id": 41}], "a" * 64, inbox=True)
            return page["items"][0]

        self.assertNotIn("images", inbox(raw, inlineImageLimit=32))
        for option in ({}, {"inlineImageLimit": "32"}, {"inlineImageLimit": 32.0}, {"inlineImageLimit": True},
                       {"inlineImageLimit": 999}):
            legacy = inbox(raw, inlineImages=True, **option)
            self.assertEqual(16, len(legacy["images"]))
            self.assertEqual(16, legacy["content"].count(feeds.ArticleBody.marker))
            self.assertIn("结尾 17", legacy["content"])
        current = inbox(raw, inlineImages=True, inlineImageLimit=32)
        self.assertFalse(current["truncated"])
        self.assertEqual(4, current["content"].count("<h2>"))
        self.assertEqual(17, current["content"].count(feeds.ArticleBody.marker))
        self.assertEqual([f"图注 {i}" for i in range(1, 18)], [ref["alt"] for ref in current["images"]])
        without_images = raw.replace("<img ", "<hr ")
        for original, summary in ((raw, without_images), (without_images, raw)):
            matched = inbox(original, summary, inlineImages=True, inlineImageLimit=32)
            self.assertEqual(current["images"], matched["images"])
            self.assertEqual(current["content"], matched["content"])
        self.assertIn("<strong>example/demo-17 · 标题 17</strong><br>简介 17<br><figure></figure>"
                      "<br><em>图注 17</em><br>场景<br>说明<br>结尾 17</p>", current["content"])
        capped = inbox(raw + '<img src="https://images.invalid/safe.jpg">' * 17, inlineImages=True, inlineImageLimit=32)
        self.assertEqual(32, len(capped["images"]))
        self.assertEqual(32, capped["content"].count(feeds.ArticleBody.marker))
        nearly_full = '<img src="https://images.invalid/safe.jpg">' * 32 + '文' * 47600 + "结尾"
        fitted = inbox(nearly_full, inlineImages=True, inlineImageLimit=32)
        self.assertFalse(fitted["truncated"])
        self.assertTrue(fitted["content"].endswith("结尾"))
        self.assertTrue(17 <= len(fitted["images"]) < 32)
        self.assertEqual(len(fitted["images"]), fitted["content"].count(feeds.ArticleBody.marker))

    def test_rss_expanded_image_budget_keeps_large_batches_within_phone_response_limit(self):
        # Worst-case UTF-8 image paths can exceed the phone's 3 MiB budget with only twelve entries.
        gallery = "".join(f'<img src="https://images.invalid/{i}/{"图" * 1400}.jpg" alt="图注 {i}">'
                          for i in range(32))
        content = gallery + "<p>" + "文" * 46000 + "结尾</p>"
        entries = [dict(id=f"row-{i}", origin={"streamId": "feed/41"}, content={"content": content})
                   for i in range(12)]
        wire = json.dumps({"items": entries}, ensure_ascii=False).encode()
        self.assertLess(len(wire), 8 * 1024 * 1024)
        page = feeds.preview(lambda _: wire, dict(inlineImages=True, inlineImageLimit=32),
                             [{"id": 41}], "a" * 64, inbox=True)
        self.assertLessEqual(len(json.dumps(page, ensure_ascii=False).encode()), 3 * 1024 * 1024)
        self.assertEqual(12, len(page["items"]))
        for row in page["items"]:
            self.assertTrue(row["content"].endswith("结尾</p>"))
            self.assertFalse(row["truncated"])
            kept = len(row["images"])
            self.assertTrue(17 <= kept < 32)
            self.assertEqual(kept, row["content"].count(feeds.ArticleBody.marker))
            self.assertEqual([f"图注 {i}" for i in range(kept)], [ref["alt"] for ref in row["images"]])

        # A control character uses six bytes in the serialized JSON even with UTF-8 enabled.
        for entry in entries:
            entry["content"]["content"] = "\x01" * 48000
        escaped = feeds.preview(lambda _: json.dumps({"items": entries}), dict(inlineImages=True, inlineImageLimit=32),
                                [{"id": 41}], "a" * 64, inbox=True)
        self.assertEqual(12, len(escaped["items"]))
        self.assertTrue(all(row["truncated"] and row["content"] for row in escaped["items"]))
        self.assertLessEqual(len(json.dumps(escaped, ensure_ascii=False).encode()), 3 * 1024 * 1024)

    def test_rss_flags_verify_every_origin_and_set_only_the_requested_field(self):
        path = self.root / "rss.json"
        config = dict(base="https://rss.invalid", user="first", password="fixture")
        path.write_text(json.dumps(config))
        self.assertEqual(401, self.send("/pulse-edge/rss/flags", "POST", b"{}")[0])
        self.activate()
        writes = []
        switch = False
        ids = ["tag:google.com,2005:reader/item/000000000000000a", "tag:article/002"]

        def fixture(url, form=None, auth=None, limit=0):
            if url.endswith("ClientLogin"):
                return "Auth=fixture"
            if "subscription/list" in url:
                return json.dumps({"subscriptions": [{"id": "feed/41"}, {"id": "feed/42"}]})
            if "tag/list" in url or "unread-count" in url:
                raise TimeoutError()
            if "stream/items/contents" in url:
                return json.dumps({"items": [dict(id=k, origin={"streamId": "feed/41"})
                                             for key, k in form if key == "i" and k in ids]})
            if url.endswith("/token"):
                if switch:
                    path.write_text(json.dumps(dict(config, user="second")))
                return "fixture-token"
            self.assertTrue(url.endswith("/edit-tag"))
            writes.append(form)
            return "OK"

        with patch.object(feeds, "read", fixture):
            account = json.loads(self.api("/rss")[1])["account"]
            body = dict(account=account, items=[dict(feed=41, id=k) for k in ids], field="read", value=True)
            def update(**opts):
                return self.api("/rss/flags", dict(body, **opts))
            self.assertEqual(409, update(account="a"*64)[0])
            for bad in (dict(field="label"), dict(value=1), dict(items=[]), dict(items=body["items"]*2),
                        dict(items=[dict(id=1, feed=41)]), dict(items=body["items"]*7)):
                self.assertEqual(400, update(**bad)[0])
            for bad in (dict(feed=42, id=ids[1]), dict(feed=41, id="missing"), dict(feed=43, id=ids[1])):
                self.assertEqual(404, update(items=[body["items"][0], bad])[0])
            self.assertFalse(writes)
            self.assertEqual(ids, json.loads(update()[1])["accepted"])
            self.assertEqual(200, update()[0])
            self.assertEqual(writes[0], writes[1])
            self.assertEqual([("i", k) for k in ids] + [("a", "user/-/state/com.google/read"),
                              ("T", "fixture-token")], writes[0])
            self.assertEqual(200, update(field="starred", value=False)[0])
            self.assertIn(("r", "user/-/state/com.google/starred"), writes[2])
            switch = True
            self.assertEqual(409, update()[0])
            self.assertEqual(3, len(writes))

    def test_rss_star_writeback_is_visible_to_another_client(self):
        path = self.root / "rss.json"
        config = dict(base="https://rss.invalid", user="first", password="fixture")
        path.write_text(json.dumps(config))
        self.activate()
        key = "tag:article/star"
        state = {key: {"feed": "feed/41", "starred": False, "read": False}}
        writes = []

        def fixture(url, form=None, auth=None, limit=0):
            if url.endswith("ClientLogin"):
                return "Auth=fixture"
            if "subscription/list" in url:
                return json.dumps({"subscriptions": [{"id": "feed/41", "title": "合成"}]})
            if "tag/list" in url or "unread-count" in url:
                raise TimeoutError()
            if "stream/items/contents" in url:
                keys = [value for name, value in form if name == "i"]
                return json.dumps({"items": [dict(id=item, origin={"streamId": state[item]["feed"]})
                                             for item in keys if item in state]})
            if url.endswith("/token"):
                return "fixture-token"
            if url.endswith("/edit-tag"):
                writes.append(form)
                items = [value for name, value in form if name == "i"]
                added = {value for name, value in form if name == "a"}
                removed = {value for name, value in form if name == "r"}
                for item in items:
                    if item not in state:
                        continue
                    if "user/-/state/com.google/read" in added:
                        state[item]["read"] = True
                    if "user/-/state/com.google/read" in removed:
                        state[item]["read"] = False
                    if "user/-/state/com.google/starred" in added:
                        state[item]["starred"] = True
                    if "user/-/state/com.google/starred" in removed:
                        state[item]["starred"] = False
                return "OK"
            if "stream/contents/" in url:
                view = ("starred" if "it=user%2F-%2Fstate%2Fcom.google%2Fstarred" in url else
                        "unread" if "xt=user%2F-%2Fstate%2Fcom.google%2Fread" in url else "recent")
                items = []
                for item, row in state.items():
                    if view == "starred" and not row["starred"] or view == "unread" and row["read"]:
                        continue
                    cats = (["user/-/state/com.google/read"] if row["read"] else []) + (
                        ["user/-/state/com.google/starred"] if row["starred"] else [])
                    items.append(dict(id=item, origin={"streamId": row["feed"]}, title="合成",
                                      published=1700000000, categories=cats,
                                      alternate=[{"href": "https://article.invalid/star"}],
                                      summary={"content": "<p>正文</p>"}))
                return json.dumps({"items": items})
            self.fail("unexpected API " + url)

        with patch.object(feeds, "read", fixture):
            account = json.loads(self.api("/rss")[1])["account"]
            body = dict(account=account, items=[dict(feed=41, id=key)], field="starred", value=True)
            self.assertEqual([], json.loads(self.api("/rss/inbox", dict(account=account, view="starred"))[1])["items"])
            self.assertEqual([key], json.loads(self.api("/rss/flags", body)[1])["accepted"])
            self.assertIn(("a", "user/-/state/com.google/starred"), writes[-1])
            starred = json.loads(self.api("/rss/inbox", dict(account=account, view="starred"))[1])["items"]
            self.assertEqual([key], [item["id"] for item in starred])
            self.assertTrue(starred[0]["starred"])
            # Replaying an interrupted acknowledgement stays idempotent.
            self.assertEqual([key], json.loads(self.api("/rss/flags", body)[1])["accepted"])
            self.assertTrue(state[key]["starred"])
            # A manual reverse removes the FreshRSS star and another reader observes it.
            body["value"] = False
            self.assertEqual([key], json.loads(self.api("/rss/flags", body)[1])["accepted"])
            self.assertIn(("r", "user/-/state/com.google/starred"), writes[-1])
            self.assertEqual([], json.loads(self.api("/rss/inbox", dict(account=account, view="starred"))[1])["items"])
            recent = json.loads(self.api("/rss/inbox", dict(account=account))[1])["items"]
            self.assertFalse(recent[0]["starred"])
            # A stale account write is rejected before edit-tag.
            path.write_text(json.dumps(dict(config, user="second")))
            self.assertEqual(409, self.api("/rss/flags", body)[0])
            self.assertEqual(3, len(writes))

    def test_rss_media_allowlist_and_solidot_cleanup_keep_source_paragraphs(self):
        gcores_thumb = ("https://image.gcores.com/b82a05556ecda314944d85d86f22ce87-1920-1080.jpg?"
                        "x-oss-process=image/resize,limit_1,m_fill,w_626,h_292/quality,q_90")
        gcores_body = ("https://image.gcores.com/778f1638df1df285a0f8581bd1729812-1920-1080.jpg?"
                       "x-oss-process=image/resize,limit_1,m_lfit,w_700,h_2000/quality,q_90/"
                       "watermark,image_d2F0ZXJtYXJrLnBuZw,g_se,x_10,y_10")
        sspai_body = ("https://cdnfile.sspai.com/2026/11/30/7bb4cd6dbac561dd0ad89b94f590f5be.png?"
                      "imageView2/2/w/1120/q/90/interlace/1/ignore-error/1")
        sspai_cover = ("https://cdnfile.sspai.com/2026/12/08/675a4e4259d127a2126f7bae72f93113.png?"
                       "imageMogr2/auto-orient/thumbnail/!1374x/gravity/center/crop/1374x/ignore-error/1")
        sspai_avatar = ("https://cdnfile.sspai.com/2026/11/30/efea39a1f11e271d7c02fc8f7c8c0440.png?"
                        "imageMogr2/auto-orient/thumbnail/!72x72r/gravity/center/crop/72x72/ignore-error/1")
        for url in (gcores_thumb, gcores_body, sspai_body, sspai_cover, sspai_avatar):
            self.assertEqual(url, feeds.media_url(url))
        self.assertEqual("https://cdnfile.sspai.com/2026/11/30/7bb4cd6dbac561dd0ad89b94f590f5be.png",
                         feeds.media_url("https://cdnfile.sspai.com/2026/11/30/7bb4cd6dbac561dd0ad89b94f590f5be.png"))
        gcores_encoded = ("https://image.gcores.com/778f1638df1df285a0f8581bd1729812-1920-1080.jpg?"
                          "x-oss-process=image%2Fresize%2Climit_1%2Cm_lfit%2Cw_700%2Ch_2000%2Fquality%2Cq_90%2F"
                          "watermark%2Cimage_d2F0ZXJtYXJrLnBuZw%2Cg_se%2Cx_10%2Cy_10")
        self.assertEqual(gcores_encoded, feeds.media_url(gcores_encoded))
        self.assertEqual(gcores_encoded, feeds.media_url(gcores_encoded + "&utm_source=demo"))
        # Ordinary hosts retain only the baseline generic transform grammar.
        for normal in ("https://static.invalid/a.jpg?x-oss-process=image/resize,w_100",
                       "https://static.invalid/a.jpg?imageview2=2/w/640/q/90"):
            self.assertIsNotNone(feeds.media_url(normal), normal)
        for bad in (
                "https://image.gcores.com/a.jpg?token=private",
                "https://image.gcores.com/a.jpg?x-oss-process=image/resize&next=private",
                "https://image.gcores.com/a.jpg?x-oss-process=image/resize&x-oss-process=image/resize",
                "https://image.gcores.com/a.jpg?x-oss-process=image/resize%2F..%2Fprivate",
                "https://image.gcores.com/a.jpg?x-oss-process=image/resize,w_1/quality,q_90",
                "https://image.gcores.com/a.jpg?x-oss-process=javascript:alert(1)",
                gcores_encoded.replace("%2F", "%252F", 1),
                "https://evil.invalid/a.jpg?imageView2/2/w/1120/q/90/interlace/1/ignore-error/1",
                "https://static.invalid/a.jpg?x-oss-process=image/resize,w_1/quality,q_90",
                "https://static.invalid/a.jpg?x-oss-process=image%2Fresize%2F..%2Fprivate",
                "https://static.invalid/a.jpg?x-oss-process=image/resize&x-oss-process=image/resize",
                "https://static.invalid/a.jpg?x-oss-process=" + "a" * 120,
                "https://static.invalid/a.jpg?imageMogr2/auto-orient/thumbnail/!72x72r",
                "https://cdnfile.sspai.com/a.png?imageView2/2/w/1120/q/90&token=private",
                "https://cdnfile.sspai.com/a.png?imageView2/2/w/1120/q/90%2Fignore-error/1",
                "https://cdnfile.sspai.com/a.png?imageView2/../private",
                "https://cdnfile.sspai.com/a.png?imageView2/2/w/1/q/90",
                "https://cdnfile.sspai.com/a.png?imageMogr2/auto-orient/thumbnail/!1x/gravity/center",
                "https://cdnfile.sspai.com/a.png?" + "imageMogr2/" + "a" * 200,
                "https://icon.zhiding.cn/beian/icon.png",
                "https://icon.solidot.org/images/btn/php.gif",
                "https://icon.solidot.org/images%2Fbtn%2Fphp.gif",
                "https://icon.solidot.org/images%2Fa7c7.png",
                "https://static.invalid/site/beian/icon.png",
                "https://static.invalid/site%2Fbeian%2Ficon.png",
                "https://static.invalid/be%69an/icon.png"):
            self.assertIsNone(feeds.media_url(bad), bad)
        self.assertEqual("https://cdn-static.sspai.com/favicon/sspai.ico",
                         feeds.source_icon({"htmlUrl": "https://sspai.com/post/1"}, "https://rss.invalid/api/greader.php"))
        self.assertEqual("https://cdn-static.sspai.com/favicon/sspai.ico",
                         feeds.source_icon({"iconUrl": "https://sspai.com/favicon.ico"},
                                           "https://rss.invalid/api/greader.php"))
        body = "第一段正文，保留原段落。"
        page = ('<div id="main"><div class="combined_log">关注我们 首页 登录</div>'
                '<div class="ct_tittle"><img src="https://icon.solidot.org/images/topics/topicGreat%20Wall.png?123"></div>'
                '<div class="p_mainnew"><p>' + body + '</p>'
                '<img src="https://images.invalid/real.jpg" alt="配图">'
                '<p>第二段正文。</p><p></p></div>'
                '<div class="e_reply">回复</div><div id="footer"><div class="btmnav">首页 至顶网</div>'
                '<p>京ICP备15039648号-15</p><img src="//icon.zhiding.cn/beian/icon.png">'
                '<img src="https://icon.solidot.org/images/btn/php.gif"></div></div>')
        cleaned = ('<p>' + body + '</p><img src="https://images.invalid/real.jpg" alt="配图">'
                   '<p>第二段正文。</p><p></p>')
        self.assertEqual(cleaned, feeds.solidot_body(page))
        fallback = feeds.solidot_body(
            '<div id="main"><div class="combined_log">关注我们 首页 登录</div>'
            '<div class="articles"><p>' + body + '</p></div>'
            '<div id="footer"><div class="btmnav">首页 至顶网</div>'
            '<p>京ICP备15039648号-15</p><img src="//icon.zhiding.cn/beian/icon.png"></div></div>')
        self.assertIn(body, fallback)
        self.assertNotIn("京ICP", fallback)
        self.assertNotIn("combined_log", fallback)
        self.assertNotIn("btmnav", fallback)
        self.assertNotIn("beian", fallback)
        structured = "<h2>摘要</h2><p>这里是一段有实际内容的摘要。</p><h2>正文</h2><p>实际正文</p>"
        translated = ("<h2>摘要</h2><p>实际摘要</p><h2>中文译文</h2><p>实际译文</p>"
                      "<h2>原文</h2><p>未改动英文</p>")
        self.assertEqual(structured, feeds.solidot_body(structured))
        self.assertEqual(translated, feeds.solidot_body(translated))
        self.assertTrue(feeds.structured_source(structured))
        self.assertTrue(feeds.structured_source(translated))
        self.assertTrue(feeds.structured_source("<h2>摘要</h2><p>只有摘要块的正文</p>"))
        self.assertTrue(feeds.structured_source("<p>摘要：上游摘要块</p><p>后面的正文段落</p>"))
        self.assertFalse(feeds.structured_source("<p>摘要 / 正文</p><p>不是真实结构</p>"))
        self.assertFalse(feeds.structured_source("<h2>正文</h2><p>只有正文</p>"))
        path = self.root / "rss.json"
        path.write_text(json.dumps(dict(base="https://rss.invalid", user="fixture", password="fixture")))
        self.activate()
        entries = [
            dict(id="solidot-1", origin={"streamId": "feed/41"}, title="合成",
                 alternate=[{"href": "https://www.solidot.org/story?sid=1"}], summary={"content": page}),
            dict(id="solidot-2", origin={"streamId": "feed/41"}, title="合成译文",
                 alternate=[{"href": "https://www.solidot.org/story?sid=2"}], summary={"content": translated}),
            dict(id="solidot-3", origin={"streamId": "feed/41"}, title="纯文字",
                 alternate=[{"href": "https://www.solidot.org/story?sid=3"}],
                 summary={"content": "<p>完整纯文字正文，无配图。</p>"}),
        ]

        def fixture(url, form=None, auth=None, limit=0):
            if url.endswith("ClientLogin"):
                return "Auth=fixture"
            if "subscription/list" in url:
                return json.dumps({"subscriptions": [{"id": "feed/41", "title": "Solidot",
                                                      "htmlUrl": "https://www.solidot.org"}]})
            if "tag/list" in url or "unread-count" in url:
                raise TimeoutError()
            if "stream/contents/" in url:
                return json.dumps({"items": entries})
            self.fail("unexpected API " + url)

        with patch.object(feeds, "read", fixture):
            account = json.loads(self.api("/rss")[1])["account"]
            raw = self.api("/rss/inbox", dict(account=account, inlineImages=True, includeMedia=True))[1]
            self.assertNotIn(b"beian", raw)
            self.assertNotIn("京ICP".encode(), raw)
            self.assertNotIn(b"combined_log", raw)
            first, second, third = json.loads(raw)["items"]
            self.assertEqual("<p>" + body + "</p><figure></figure><p>第二段正文。</p><p></p>", first["content"])
            self.assertEqual([{"src": "https://images.invalid/real.jpg", "alt": "配图"}], first["images"])
            self.assertEqual("https://images.invalid/real.jpg", first["thumbnail"])
            self.assertEqual("https://www.solidot.org/favicon.ico", first["sourceIcon"])
            self.assertTrue(first["summary"].startswith(body))
            self.assertEqual(translated, second["content"])
            self.assertEqual(1, second["content"].count("<h2>摘要</h2>"))
            self.assertTrue(second["summary"].startswith("摘要"))
            self.assertEqual([], second["images"])
            self.assertEqual("<p>完整纯文字正文，无配图。</p>", third["content"])
            self.assertEqual("完整纯文字正文，无配图。", third["summary"])
            self.assertEqual([], third["images"])
            self.assertNotIn("thumbnail", third)
            self.assertNotIn("beian", raw.decode("utf-8"))

    def test_rss_only_renames_confirmed_folders_and_never_expands_a_refresh(self):
        self.activate()
        config = dict(base="https://rss.invalid", user="fixture", password="test",
                      refresh="https://refresh.invalid/all")
        (self.root / "rss.json").write_text(json.dumps(config))
        changes = []
        def fixture(url, form=None, auth=None, limit=0):
            if url.endswith("ClientLogin"):
                return "Auth=fake"
            if "subscription/list" in url:
                return json.dumps({"subscriptions": [dict(id="feed/41", categories=[dict(label="周报")])]})
            if "tag/list" in url:
                return json.dumps({"tags": [{"id": "user/-/label/周报", "type": "folder"},
                                             {"id": "user/-/label/旧标签"},
                                             {"id": "user/-/label/文章标签", "type": "tag"}]})
            if "unread-count" in url:
                return '{"unreadcounts":[]}'
            if url.endswith("token"):
                return "form-token"
            if url.endswith("rename-tag") or url == config["refresh"]:
                changes.append((url, form))
                return "OK"
            self.fail("unexpected write")
        with patch.object(feeds, "read", fixture):
            state = json.loads(self.api("/rss")[1])
            self.assertNotIn("single", state["capabilities"])
            self.assertIn("renameCategory", state["capabilities"])
            current, label = state["categories"]
            self.assertTrue(current["canRename"])
            self.assertFalse(label["canRename"])
            prefix = "/rss/rename-category/"
            route = prefix + str(current["id"])
            body = dict(account=state["account"], title="每周观察")
            self.assertEqual(404, self.api(prefix + str(label["id"]), body)[0])
            self.assertEqual(409, self.api(route, dict(body, title="旧标签"))[0])
            self.assertEqual(409, self.api(route, dict(body, title="文章标签"))[0])
            self.assertEqual(400, self.api(route, dict(body, title="  "))[0])
            self.assertEqual(404, self.api("/rss/refresh/41", {})[0])
            self.assertFalse(changes)
            self.assertEqual(200, self.api(route, body)[0])
            self.assertEqual({"s": "user/-/label/周报", "dest": "user/-/label/每周观察",
                              "T": "form-token"}, changes[0][1])
            self.assertEqual(202, self.api("/rss/refresh", {"account": state["account"]})[0])
            self.assertEqual((config["refresh"], {}), changes[1])
            self.assertEqual(2, len(changes))
        for error, expected in [(TimeoutError(), "timeout"), (ValueError(), "format")]:
            with patch.object(feeds, "read", side_effect=error):
                self.assertEqual([expected], json.loads(self.api("/rss")[1])["problems"])
        with patch.object(feeds, "read", return_value="Error=BadAuthentication"):
            self.assertEqual(["auth"], json.loads(self.api("/rss")[1])["problems"])
