"""Only runs on the hosted runner, against its own ephemeral local music server."""
import hashlib
import json
import os
from pathlib import Path
import secrets
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import build_opener, ProxyHandler, Request
import wave

assert os.environ.get("GITHUB_ACTIONS")=="true"
root=Path.cwd()
assert root.parent==Path(os.environ["RUNNER_TEMP"])
if sys.argv[1]=="fixture":
    for name in ("library","existing","player-data"):
        (root/name).mkdir()
    with wave.open(str(root/"library"/"Lake.wav"),"w") as wav:
        wav.setparams((1,2,16000,32000,"NONE","not compressed"))
        wav.writeframes(b"\0\0"*32000)
    sys.exit(0)

gate=(root/"relay/private/gate.env").read_text().split("=",1)[1].strip()
password=secrets.token_hex(24)
http=build_opener(ProxyHandler({}))

def call(path, body=None, relay=True, attrs=None):
    req=Request("http://127.0.0.1:"+("17845" if relay else "4533")+path,body,headers=attrs or {})
    with http.open(req, timeout=6) as res:
        return res.status,res.headers,res.read(1024*1024)

def ready(fn):
    last=None
    for _ in range(45):
        try:
            data=fn()
            if data:
                return data
        except (URLError,ConnectionError,TimeoutError,ValueError) as exc:
            last=type(exc).__name__
        time.sleep(1)
    raise RuntimeError("Timed out waiting for local fixture: "+str(last))

def api(name, relay=True, fields=None, offset=None, expected=None):
    salt=secrets.token_hex(16)
    args=dict(u="fixture",s=salt,t=hashlib.md5((password+salt).encode()).hexdigest(),c="Litz",f="json",v="1.16.1")
    args.update(fields or {})
    attrs={"Content-Type":"application/x-www-form-urlencoded"}
    if relay:
        attrs["X-Litz-Gate"]=gate
    if offset is not None:
        attrs["Range"]=f"bytes={offset}-"
    status,headers,data=call("/rest/"+name+".view",urlencode(args).encode(),relay,attrs)
    if offset is not None:
        original = (expected or (root/"library"/"Lake.wav")).read_bytes()
        assert status==206 and data==original[offset:]
        assert headers["Content-Range"].startswith(f"bytes {offset}-")
        return data
    payload=json.loads(data)["subsonic-response"]
    assert payload["status"]=="ok",payload.get("error",{}).get("code")
    return payload

ready(lambda: call("/ping",relay=False)[0]==200)
status,_,_=call("/auth/createAdmin",json.dumps(dict(username="fixture",password=password)).encode(),
    False,{"Content-Type":"application/json"})
assert status==200
api("ping",False)
print("Local music account ready")
ready(lambda:api("ping"))
print("Verified relay TLS and login")
for path,headers in [("/rest/ping.view",{}),("/app/",{"X-Litz-Gate":gate}),("/rest/createPlaylist.view",{"X-Litz-Gate":gate}),("/rest/star.view",{"X-Litz-Gate":gate}),("/rest/updatePlaylist.view",{"X-Litz-Gate":gate})]:
    try:
        call(path,b"name=unused",True,headers)
        raise AssertionError("relay policy")
    except HTTPError as exc:
        assert exc.code==404
songs=ready(lambda:api("search3",fields=dict(query="Lake")).get("searchResult3",{}).get("song"))
item=songs[0]["id"]
assert api("getSong",fields=dict(id=item))["song"]["id"]==item
api("star",False,dict(id=item))
assert any(t["id"]==item for t in api("getStarred2")["starred2"].get("song",[]))
api("unstar",False,dict(id=item))
api("stream",False,dict(id=item,format="raw"),offset=4096)
api("stream",True,dict(id=item,format="raw"),offset=4096)
api("getPlaylists")
api("getAlbumList2",fields=dict(type="newest",size=41))
print("Verified local and relayed byte range, search, playlists and albums")

# Add files only after search and streaming work. This proves the watcher,
# rather than startup indexing, made the new songs visible to the phone.
sources = sorted((root/"synthetic").iterdir())
assert len(sources)==6
for file in sources:
    os.link(file,root/"library"/file.name)
for file in sources:
    def indexed():
        found=api("search3",False,dict(query=file.stem)).get("searchResult3",{}).get("song",[])
        return [x for x in found if x["title"]==file.stem]
    song,=ready(indexed)
    labels=dict(id=song["id"],format="raw")
    original=file.read_bytes()
    split=len(original)//3
    beginning=api("stream",False,labels,offset=1,expected=file)
    tail=api("stream",True,labels,offset=split,expected=file)
    assert original[:1]+beginning[:split-1]+tail==original
    print("Indexed and resumed a synthetic recording",file.suffix)

# Exercise the same read-only inventory request that the mobile client uses.
def inventory(use_relay):
    seen=[]
    for start in (0,3,6):
        page=api("search3",use_relay,dict(query='""',artistCount=0,albumCount=0,songOffset=start,songCount=3))
        batch=page["searchResult3"]["song"]
        assert len(batch)==min(3,7-start)
        seen.extend(t["id"] for t in batch)
    assert len(set(seen))==7
    return seen

assert inventory(False)==inventory(True)
print("All seven recordings imported in three read-only pages, direct and via relay")
