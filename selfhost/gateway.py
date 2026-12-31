"""Litz single-owner gateway. WSGI behind HTTPS. No shell or Docker control interface."""
from email.message import Message
from http import HTTPStatus
from http.client import HTTPException
from types import SimpleNamespace
from urllib.error import HTTPError
from urllib.request import Request
import hmac
import ipaddress
import json
import math
import os
import re
import sqlite3
import tempfile
import threading
import time
import zipfile
from pathlib import Path

from collection_service import Library, ORIGIN, Problem, check
from nas_delivery import Delivery
from device_access import DeviceAccess
from device_profile import profile
import desktop
import desktop_grants
import desktop_qr
import desktop_books
import desktop_music
import gateway_status
import gateway_delivery
import gateway_panels
import update_cache
import library_store
import ops
import radar_feedback
from music_stream import AudioStream
from manage import state_dir, digest
from sampler import samples, http
from traffic_usage import query
from feeds import Feeds

URLS = {
    "deepseek": "https://api.deepseek.com/user/balance",
    "opencode-go": "https://opencode.ai/inference/go/v1/usage",
    "glm": "https://open.bigmodel.cn/api/monitor/usage/quota/limit",
    "mimo": "https://token-plan-cn.xiaomimimo.com/v1/platform/token_plan",
    "minimax": "https://www.minimaxi.com/v1/token_plan/remains",
}
WORKER = {"/agent/join", "/agent/report", "/agent/process", "/agent/claim", "/agent/finish", "/agent/catalog"}
BACKUP_LIMIT = 4 * 1024**3
NO_CACHE = [("Cache-Control", "no-store"), ("X-Content-Type-Options", "nosniff")]
LOCAL_NETWORKS = tuple(map(ipaddress.ip_network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7")))


def result(start, status, obj=None, mime="application/json"):
    raw = b"" if obj is None else obj if isinstance(obj,bytes) else json.dumps(obj, ensure_ascii=False).encode()
    start(str(status)+" "+HTTPStatus(status).phrase, NO_CACHE+[("Content-Type", mime), ("Content-Length",str(len(raw)))])
    return [raw]


def headers(env):
    out = Message()
    for key,value in env.items():
        if key.startswith("HTTP_"):
            out[key[5:].replace("_","-")] = value
    if env.get("CONTENT_LENGTH"):
        out["Content-Length"] = env["CONTENT_LENGTH"]
    return out


def secure_entry(env):
    # Compose exposes only loopback. Its Caddy (or an equivalent local proxy) must
    # overwrite X-Forwarded-Proto, never pass a client-provided value through.
    scheme = env.get("HTTP_X_FORWARDED_PROTO")
    if scheme is None:
        return env.get("wsgi.url_scheme") == "https"
    try:
        peer = ipaddress.ip_address(env.get("REMOTE_ADDR", ""))
        return scheme == "https" and (peer.is_loopback or any(peer in net for net in LOCAL_NETWORKS))
    except ValueError:
        return False


def qr_size(env, *, signed):
    check(secure_entry(env) and env["REQUEST_METHOD"] == "POST"
          and not env.get("HTTP_AUTHORIZATION") and not env.get("HTTP_PROXY_AUTHORIZATION")
          and (signed or not any(k.startswith("HTTP_X_PULSE_") for k in env)), 401)
    length = env.get("CONTENT_LENGTH", "")
    media = env.get("CONTENT_TYPE", "")
    # Signed PhoneIdentity byte bodies can omit the media type.
    check(not env.get("QUERY_STRING") and not env.get("HTTP_TRANSFER_ENCODING")
          and not env.get("HTTP_CONTENT_ENCODING")
          and isinstance(length, str) and re.fullmatch("[1-9][0-9]{0,3}", length)
          and int(length) <= desktop_qr.MAX_BODY
          and ((signed and not media) or re.fullmatch(
              r'application/json(?:[ \t]*;[ \t]*charset=(?:utf-8|"utf-8"))?', media, re.I)), 400)
    return int(length)


def quota(provider, body):
    check(provider in URLS, 404)
    token = body.decode("ascii")
    check(re.fullmatch("[!-~]{1,4096}",token))
    auth = token if provider == "glm" else "Bearer "+token
    request = Request(URLS[provider], headers={"User-Agent":"Litz/5.0", "Authorization":auth,
                      "Accept":"application/json","Content-Type":"application/json"})
    with http.open(request,timeout=7) as res:
        doc = res.read(262145)
        check(len(doc)<=262144,502)
        return json.loads(doc)


def codex(root):
    # Never serve a whole Codex profile, CLI output or arbitrary JSON.
    source = root/"codex.json"
    check(source.is_file() and source.stat().st_size<=65536, 503)
    return codex_record(json.loads(source.read_bytes()))


def codex_record(value):
    row = next((s for s in value["subscriptions"] if s.get("id")=="codex-local"),None)
    check(row and row.get("windows") and time.time()-120*60 <= row["measuredAt"] <= time.time()+60,503)
    windows=[]
    for window in row["windows"][:6]:
        label=window["label"]
        left=float(window["remaining"])
        check((re.fullmatch(r"\d{1,6}(?:min|h|d|w)",label) or label in ("主周期","次周期")) and math.isfinite(left) and 0<=left<=100,503)
        out={"label":label,"remaining":left}
        if isinstance(window.get("resetsAt"),int):
            out["resetsAt"]=window["resetsAt"]
        windows.append(out)
    return {"id":"codex-local","name":"Codex","measuredAt":int(row["measuredAt"]),"windows":windows}


def read_blocks(stream,size):
    while size>0:
        block=stream.read(min(size,128*1024))
        if not block:
            raise OSError("short body")
        size-=len(block)
        yield block


class Gateway:
    def __init__(self, root, monitor=True):
        self.root=Path(root)
        self.reading=None
        self.db=Library(self.root/"collection.sqlite3")
        self.delivery = gateway_delivery.Delivery()
        self.phone={k:DeviceAccess(self.root,self.root,k) for k in ("hub","seoul")}
        self.feeds=Feeds(self.root)
        self.desktop_count = desktop.UnreadCount(lambda: self.feeds.settings()[0])
        self.upload=threading.Lock()
        self.ops=ops.Ops(self.root)
        self.ops.start()
        if monitor:
            threading.Thread(target=self.monitor,daemon=True).start()

    def monitor(self):
        while True:
            try:
                for sample in samples():
                    self.accept(sample)
            except (ValueError, OSError, RuntimeError, Problem, ArithmeticError):
                time.sleep(15)

    def accept(self,sample):
        prior=json.dumps(self.reading) if self.reading else None
        self.reading=json.loads(self.db.telemetry(sample,prior,int(time.time())))

    def desktop_view(self, env, start):
        auth = env.get("HTTP_AUTHORIZATION", "")
        principal = desktop_grants.authenticate(self.root, auth)
        check(secure_entry(env) and principal is not None, 401)
        check(env["REQUEST_METHOD"] == "GET", 405)
        check(not env.get("QUERY_STRING") and not env.get("HTTP_TRANSFER_ENCODING")
              and env.get("CONTENT_LENGTH", "") in ("", "0"), 400)
        monitor = principal.legacy or principal.allows("monitor")
        usage_allowed = principal.legacy or principal.allows("usage")
        unread_allowed = principal.legacy or principal.allows("unread")
        nodes = {}
        if monitor:
            if self.reading:
                labels = (profile(self.root, "seoul") or {}).get("labels", {})
                nodes["seoul"] = {"name": labels.get("seoul"), "sample": self.reading}
            nodes.update(self.db.nodes())
        usage = None
        if usage_allowed:
            try:
                usage = codex(self.root)
            except (Problem, OSError, KeyError, ValueError, TypeError, AttributeError, ArithmeticError, RecursionError):
                usage = None
        unread = self.desktop_count.get(auth) if unread_allowed else None
        data = desktop.snapshot(nodes, usage, unread)
        if not principal.legacy:
            if not monitor:
                data.pop("nodes", None)
            else:
                desktop.include_monitor(data, nodes, principal)
            if not usage_allowed:
                data.pop("subscriptions", None)
            if not unread_allowed:
                data.pop("rssUnread", None)
            data["device"] = principal.device
            data["grants"] = list(principal.grants)
            if principal.allows("nas"):
                data["gatewayDelivery"] = True
        # A token could have been rotated while the optional RSS service was busy.
        check(desktop_grants.authenticate(self.root, auth) == principal, 401)
        return result(start, 200, data)

    def desktop_insights(self, env, start, path):
        auth = env.get("HTTP_AUTHORIZATION", "")
        principal = desktop_grants.authenticate(self.root, auth)
        check(secure_entry(env) and principal is not None, 401)
        check(env["REQUEST_METHOD"] == "GET", 405)
        check(not env.get("QUERY_STRING") and not env.get("HTTP_TRANSFER_ENCODING")
              and env.get("CONTENT_LENGTH", "") in ("", "0"), 400)
        check(not principal.legacy, 403)
        if path == "nas":
            check(principal.allows("nas"), 403)
            body = gateway_status.read()
        elif match := re.fullmatch(r"processes/(seoul|n[a-f0-9]{16})", path):
            check(principal.allows("monitor") and principal.allows("processes"), 403)
            # Same opt-in collector and per-host cache as on the phone.
            body = self.db.phone("/processes/" + match[1])
        else:
            check(principal.allows("ops"), 403)
            check(ops.Ops.enabled(), 404)
            if path == "summary":
                data = self.ops.summary()
            elif path.startswith("history/") and path[8:] in ops.HOSTS:
                data = self.ops.history(path[8:])
            elif (m := re.fullmatch(r"events/([0-9]{1,19})", path)) and int(m[1]) <= ops.MAX_INT:
                data = self.ops.events(int(m[1]))
            else:
                raise Problem(404)
            body = ops.encode(data)
        check(desktop_grants.authenticate(self.root, auth) == principal, 401)
        return result(start, 200, body)

    def desktop_pair(self, env, start):
        # Manual desktop pairing. No phone activation, bearer fallback or query parameters.
        length = env.get("CONTENT_LENGTH", "")
        check(secure_entry(env) and env["REQUEST_METHOD"] == "POST"
              and not env.get("QUERY_STRING") and not env.get("HTTP_TRANSFER_ENCODING")
              and not env.get("HTTP_AUTHORIZATION") and isinstance(length, str) and re.fullmatch("[1-9][0-9]{0,2}", length)
              and int(length) <= desktop.PAIR_BYTES, 401)
        try:
            body = env["wsgi.input"].read(int(length))
        except (OSError, HTTPException, ValueError):
            return result(start, 401)
        check(isinstance(body, bytes) and len(body) == int(length), 401)
        if desktop_grants.is_v2_body(body):
            desktop_music.sync_scope(self.root, self.db)
        status, reply = desktop.pair(self.root, body)
        return result(start, status, reply)

    def qr_desktop(self, env, start):
        length = qr_size(env, signed=False)
        try:
            body = env["wsgi.input"].read(length)
        except (OSError, HTTPException, ValueError):
            return result(start, 400)
        check(isinstance(body, bytes) and len(body) == length, 400)
        status, reply = desktop_qr.handle_desktop(
            self.root, body, access=self.phone["seoul"],
            scope=lambda: desktop_music.sync_scope(self.root, self.db, defer=True))
        return result(start, status, reply)

    def backup(self,env,start):
        path=self.root/"Litz-backup.zip"
        secret=self.root/"backup.sha256"
        given=env.get("HTTP_AUTHORIZATION","")
        check(secret.is_file() and re.fullmatch(r"Bearer [a-zA-Z0-9_-]{48}",given) and
              hmac.compare_digest(secret.read_text("ascii"),digest(given[7:])),401)
        if env["REQUEST_METHOD"]=="GET":
            check(path.is_file(),404)
            stream=path.open("rb")
            size=os.fstat(stream.fileno()).st_size
            start("200 OK",NO_CACHE+[("Content-Type","application/zip"),("Content-Length",str(size))])
            def send():
                with stream:
                    yield from read_blocks(stream,size)
            return send()
        check(env["REQUEST_METHOD"]=="PUT",405)
        size=int(env.get("CONTENT_LENGTH") or 0)
        check(128<=size<=BACKUP_LIMIT,413)
        check(self.upload.acquire(False),409)
        temp=None
        try:
            check(not(path.exists() and env.get("HTTP_IF_NONE_MATCH")=="*"),412)
            with tempfile.NamedTemporaryFile(dir=self.root,delete=False) as stream:
                temp=Path(stream.name)
                for block in read_blocks(env["wsgi.input"],size):
                    stream.write(block)
                stream.flush()
                os.fsync(stream.fileno())
            try:
                with zipfile.ZipFile(temp) as z:
                    check(z.namelist()==["litz-v1.enc"],400)
                    with z.open("litz-v1.enc") as content:
                        check(content.read(8)==b"LITZBAK1",400)
            except (zipfile.BadZipFile,RuntimeError):
                raise Problem(400)
            os.replace(temp,path)
            return result(start,201,{"ok":True})
        finally:
            if temp is not None:
                temp.unlink(missing_ok=True)
            self.upload.release()

    def __call__(self,env,start):
        try:
            return self.route(env,start)
        except Problem as e:
            return result(start,e.status,None if e.status in (401,403) else {"code":e.code})
        except HTTPError as e:
            return result(start,e.code if e.code in (400,403,429) else 502)
        except (ValueError,KeyError,TypeError,IndexError,AttributeError,OSError,HTTPException,sqlite3.Error,RecursionError,ArithmeticError):
            return result(start,502,{"code":"unavailable"})

    def route(self,env,start):
        method=env["REQUEST_METHOD"]
        uri=env["PATH_INFO"]
        if uri.startswith("/pulse-edge/desktop/insights/"):
            return self.desktop_insights(env, start, uri[len("/pulse-edge/desktop/insights/"):])
        if uri.startswith(desktop_books.PREFIX):
            check(secure_entry(env), 401)
            data = desktop_books.receive(self.root, env)
            return result(start, 200, data, "application/octet-stream" if isinstance(data, bytes) else "application/json")
        if uri == "/pulse-edge/desktop/netease":
            auth = env.get("HTTP_AUTHORIZATION", "")
            check(secure_entry(env) and desktop_grants.authenticate(self.root, auth) is not None, 401)
            check(method == "POST", 405)
            check(not env.get("QUERY_STRING") and not env.get("HTTP_TRANSFER_ENCODING"))
            length = env.get("CONTENT_LENGTH", "")
            check(re.fullmatch("[1-9][0-9]{0,3}", length) and int(length) <= desktop_music.SELECTION_LIMIT)
            body = env["wsgi.input"].read(int(length))
            check(isinstance(body, bytes) and len(body) == int(length))
            status, data = desktop_music.handle(
                self.root, self.db, auth, body, playback=env.get("HTTP_X_LITZ_PLAYBACK") == "1")
            if isinstance(data, AudioStream):
                try:
                    start("200 OK", NO_CACHE + data.headers)
                    return data
                except BaseException:
                    data.close()
                    raise
            return result(start, status, data)
        if uri == "/pulse-edge/desktop":
            return self.desktop_view(env, start)
        if uri == "/pulse-edge/desktop/pair":
            return self.desktop_pair(env, start)
        if uri == "/pulse-edge/desktop/qr":
            return self.qr_desktop(env, start)
        check(not env.get("QUERY_STRING") and not env.get("HTTP_TRANSFER_ENCODING"),400)
        if uri=="/healthz" and method=="GET":
            return result(start,204)
        if uri=="/backup/Litz-backup.zip":
            return self.backup(env,start)
        check(method in ("POST","GET"),405)
        prefix,slash,suffix=uri[1:].partition("/")
        check(slash and prefix in ("pulse","pulse-edge") and len(suffix)<=260,404)
        audience="hub" if prefix=="pulse" else "seoul"
        path="/"+suffix
        handler=SimpleNamespace(headers=headers(env),command=method,path=path,rfile=env["wsgi.input"])
        if path.startswith("/gateway/panels/"):
            check(audience == "seoul", 404)
            data = gateway_panels.authorized(env, handler, self.root, self.phone[audience], secure_entry(env))
            return result(start, 200, data)
        if audience == "seoul" and path == "/gateway/delivery":
            body = self.delivery.authorized(env, handler, self.root, self.phone[audience], secure_entry(env))
            return result(start, 204 if body is None else 200, body)
        if audience=="seoul" and path.startswith("/ops/"):
            return self.ops_route(env,start,handler,path,method)
        if audience=="seoul" and (path in WORKER or path == "/agent/audio") and method=="POST":
            size=int(env.get("CONTENT_LENGTH") or 0)
            check(0<size<=4096,413)
            body=handler.rfile.read(size)
            check(len(body)==size)
            if path == "/agent/audio":
                stream = Delivery(self.db, ORIGIN, handler.headers.get("Authorization", ""), body)
                try:
                    start("200 OK", NO_CACHE + stream.headers)
                    return stream
                except BaseException:
                    stream.close()
                    raise
            return result(start,200,self.db.worker(path,handler.headers.get("Authorization",""),body))
        if audience=="seoul" and path.startswith("/library/copy/"):
            size=int(env.get("CONTENT_LENGTH") or 0)
            check(0<=size<=128 and (method=="POST" or not size),413)
            code,data=library_store.route(self.root,path.replace("/copy/","/",1),method,
                handler.rfile.read(size),handler.headers.get("Authorization",""))
            return result(start,code,data,"application/octet-stream" if isinstance(data,bytes) else "application/json")
        if audience == "seoul" and path == desktop_books.PHONE:
            check(secure_entry(env), 401)
            return result(start, 200, desktop_books.phone(self.root, self.phone[audience], handler))
        if audience == "seoul" and path == "/desktop/qr/confirm":
            qr_size(env, signed=True)
            access = self.phone[audience]
            check(access.verify(handler), 401)
            binding = getattr(handler, "verified_binding", None)
            check(binding is not None, 401)
            status, reply = desktop_qr.handle_phone(
                self.root, handler.verified_body, phone=(access, binding),
                scope=lambda: desktop_music.sync_scope(self.root, self.db, defer=True))
            return result(start, status, reply)
        check(self.phone[audience].verify(handler),401)
        if audience == "seoul" and path == "/gateway/status":
            check(method == "GET", 405)
            check(not env.get("HTTP_AUTHORIZATION"), 400)
            return result(start, 200, gateway_status.read())
        if audience == "seoul" and path == "/desktop/link":
            check(secure_entry(env) and method == "POST", 401)
            binding = getattr(handler, "verified_binding", None)
            check(binding is not None, 401)
            scope = None
            if desktop_grants.is_v2_body(handler.verified_body):
                scope = desktop_music.sync_scope(self.root, self.db, defer=True)
            status, reply = desktop.link(self.root, handler.verified_body,
                                         phone=(self.phone[audience], binding), netease_scope=scope)
            return result(start, status, reply)
        if audience=="seoul" and path.startswith("/library/"):
            code,data=library_store.route(self.root,path,method,handler.verified_body)
            return result(start,code,data,"application/octet-stream" if isinstance(data,bytes) else "application/json")
        if (method,path) in (("GET","/device/check"),("POST","/device/activate")):
            return result(start,204)
        if method=="GET" and path=="/device/profile":
            data=profile(self.root,audience)
            return result(start,200 if data else 404,data)
        body=handler.verified_body if method=="POST" else None
        if audience=="hub":
            if method=="GET" and path=="/nodes":
                links=self.db.nodes()
                nodes={key:item.pop("sample") for key,item in links.items()}
                nodes["seoul"]=self.reading
                return result(start,200,dict(now=int(time.time()),nodes=nodes,linked=links))
            if path.startswith("/pc/"):
                return result(start,409,{"code":"monitor_unconfigured"})
            raise Problem(404)
        if path=="/updates/latest" and method=="GET":
            data=update_cache.latest(self.root)
            return result(start,200 if data else 404,data)
        if path=="/updates/previews" and method=="GET":
            return result(start,200,update_cache.previews(self.root))
        if path.startswith("/updates/apk/") and method=="GET":
            try:
                package=update_cache.package(self.root,path,handler.headers.get("Range"))
            except ValueError:
                return result(start,416)
            if not package:
                return result(start,404)
            code,fields,chunks=package
            start(str(code)+" "+HTTPStatus(code).phrase,NO_CACHE+list(fields.items()))
            return chunks
        if path=="/node" and method=="GET":
            check(self.reading,503)
            return result(start,200,dict(self.reading,linked=self.db.nodes(),labels=(profile(self.root,"seoul") or {}).get("labels",{})))
        if path=="/traffic/query" and body is not None:
            return result(start,200,query(body))
        if path=="/codex" and method=="GET":
            return result(start,200,codex(self.root))
        if path.startswith("/quota/") and body is not None:
            return result(start,200,quota(path[7:],body))
        if path == "/rss/radar":
            check(method == "POST", 405)
            def current():
                return self.feeds.settings()[1]
            try:
                owner = current()
            except (OSError, ValueError, KeyError, TypeError, AttributeError, RecursionError, Problem):
                return result(start, 404, {"code": "radar_unavailable"})
            status, reply = radar_feedback.handle(self.root / "radar", owner, body, current=current)
            return result(start, status, reply)
        if path=="/rss" or path.startswith("/rss/"):
            status,reply=self.feeds.route(path,body)
            return result(start,status,reply)
        if method=="GET" and (m:=re.fullmatch(r"/music/(preview|lyric)/([a-f0-9]{24})",path)):
            if m[1]=="lyric":
                with self.db.preview(m[2],True) as feed:
                    return result(start,200,{"lyric":feed.read(60000).decode("utf8","replace")})
            audio=AudioStream(self.db,m[2],handler.headers.get("Range"))
            try:
                start(str(audio.code)+" "+HTTPStatus(audio.code).phrase,NO_CACHE+audio.headers)
                return audio
            except BaseException:
                audio.close()
                raise
        return result(start,200,self.db.phone(path,body))

    def ops_route(self,env,start,handler,path,method):
        if not ops.Ops.enabled():
            raise Problem(404)
        check(secure_entry(env),403)
        self.ops.start()
        if path == "/ops/v1/report":
            check(method == "POST",405)
            length=env.get("CONTENT_LENGTH","")
            check(isinstance(length,str) and re.fullmatch(r"[0-9]{1,64}",length),400)
            size=int(length)
            check(size <= ops.MAX_REPORT,413)
            body=handler.rfile.read(size) if size else b""
            check(len(body) == size,400)
            self.ops.report(handler.headers,body,env.get("CONTENT_TYPE",""))
            return result(start,204)
        check(method == "GET",405)
        check(self.phone["seoul"].verify(handler),401)
        if path == "/ops/v1/summary":
            data=self.ops.summary()
        elif path.startswith("/ops/v1/history/"):
            host=path[len("/ops/v1/history/"):]
            check(host in ops.HOSTS,404,"not_found")
            data=self.ops.history(host)
        elif path.startswith("/ops/v1/events/"):
            after=path[len("/ops/v1/events/"):]
            check(re.fullmatch(r"[0-9]{1,19}",after) is not None,400)
            check(int(after) <= ops.MAX_INT,400)
            data=self.ops.events(int(after))
        else:
            raise Problem(404)
        return result(start,200,ops.encode(data))


def create():
    os.umask(0o077)
    return Gateway(state_dir())
