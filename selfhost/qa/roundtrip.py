"""One ephemeral test gateway for an offline Android emulator. No external accounts."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import tempfile
import time
from wsgiref.simple_server import make_server, WSGIRequestHandler

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import gateway
import update_cache
from test_device_access import setup
from test_gateway import SAMPLE


class LocalLog(WSGIRequestHandler):
    def log_message(self, fmt, *args):
        pass


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("package", type=Path)
    pkg=parser.parse_args().package.resolve()
    name=pkg.name
    m=re.fullmatch(r"Litz-([0-9.]+(?:-[a-z]+)?)\.apk",name)
    if not m or pkg.stat().st_size < 4 << 20:
        parser.error("Pass a signed official Litz APK newer than version 4.0")
    tag="v"+m[1]
    url=f"https://github.com/{update_cache.PROJECT}/releases/download/{tag}/{name}"
    with tempfile.TemporaryDirectory() as temp:
        root=Path(temp)
        setup(root)
        app=gateway.Gateway(root,monitor=False)
        app.accept(SAMPLE)
        profile=dict(version=1,hub="https://test.invalid/pulse",edge="https://test.invalid/pulse-edge",
                     labels={"seoul":"云港"},defaults={"private":"omit"})
        (root/"device-profile.json").write_text(json.dumps(profile),encoding="utf-8")
        row=dict(id="codex-local",measuredAt=int(time.time()),windows=[dict(label="7d",remaining=63)])
        (root/"codex.json").write_text(json.dumps(dict(subscriptions=[row])),encoding="utf-8")
        sha=hashlib.sha256()
        with pkg.open("rb") as source:
            for chunk in iter(lambda: source.read(131072),b""):
                sha.update(chunk)
            source.seek(0)
            asset=dict(name=name,size=pkg.stat().st_size,digest="sha256:"+sha.hexdigest(),browser_download_url=url)
            preview=bool(update_cache.PREVIEW.fullmatch(tag))
            info=dict(tag_name=tag,assets=[asset],prerelease=preview,draft=False)
            update_cache.store(root,info,source,preview=preview)
        finished=False
        def dispatch(env,start):
            nonlocal finished
            if env.get("PATH_INFO")=="/fixture/finished":
                finished=True
                start("204 No Content",[("Content-Length","0")])
                return []
            return app(env,start)
        with make_server("127.0.0.1",19838,dispatch,handler_class=LocalLog) as httpd:
            httpd.timeout=55
            print("offline fixture ready",flush=True)
            while not finished:
                now=time.monotonic()
                httpd.handle_request()
                if time.monotonic()-now>=55:
                    raise RuntimeError("Android round trip timed out")
        library=root/"library-v1"
        assert len(json.loads((library/"editions.json").read_bytes())["history"])==5
        for obj in library.glob("*.blob"):
            assert b"reader.example" not in obj.read_bytes()
            assert b"fixture-handoff" not in obj.read_bytes()


if __name__=="__main__":
    main()
