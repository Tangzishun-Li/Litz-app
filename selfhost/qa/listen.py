"""Only runs on the hosted runner, against its own ephemeral local music server."""
import hashlib
import json
import os
from pathlib import Path
import secrets
import struct
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import build_opener, ProxyHandler, Request
import wave
import zlib

assert os.environ.get("GITHUB_ACTIONS")=="true"
root=Path.cwd()
assert root.parent==Path(os.environ["RUNNER_TEMP"])
if sys.argv[1]=="fixture":
    for name in ("library","existing","player-data","sleeves"):
        (root/name).mkdir()
    # Keep source images outside the watched library. The second song will
    # have no accessible sidecar, so its picture must come from the MP3 tag.
    def chunk(kind, data):
        return struct.pack(">I",len(data))+kind+data+struct.pack(">I",zlib.crc32(kind+data))
    for title, rgb in (("Lagoon",b"\x10\x30\xec"), ("Orchard",b"\xee\x20\x08")):
        pixels=(b"\0"+rgb*256)*256
        png=(b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">IIBBBBB",256,256,8,2,0,0,0))+
             chunk(b"IDAT",zlib.compress(pixels))+chunk(b"IEND",b""))
        (root/"sleeves"/(title+".png")).write_bytes(png)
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
    if name=="getCoverArt":
        if "no-store" in headers.get("Cache-Control","") or not headers.get_content_type().startswith("image/"):
            return None
        assert status==200 and 0<len(data)<1024*1024
        return data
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
queued=root/"synthetic"/"Queued.mp3"
sources = sorted(path for path in (root/"synthetic").iterdir() if path!=queued)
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

# Real queue, receiver, file, scanner, both streaming paths and one deliberately
# lost acknowledgment. Provider discovery and audio are replaced by synthetic
# content. Route the private agent transport directly to this job's local service.
def queue_roundtrip():
    from io import BytesIO
    from unittest.mock import patch
    from urllib.parse import parse_qs, urlsplit
    sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
    from collection_service import Library, Catalog
    from fnos import receiver

    state=root/"agent-state"
    state.mkdir()
    lib=Library(root/"jobs.sqlite")
    listing=Catalog()
    listing.feed('<li class="song-card" data-id="1701" data-name="Night Ferry" data-artist="岸边乐队" '
                 'data-album="海岸录音室" data-duration="4" data-source="netease"></li>')
    lib.engine.query=lambda *_:list(listing.items.values())
    def phone(path,**fields):
        return lib.phone(path,json.dumps(fields) if fields else None)
    def post(action,data,token=None):
        result=lib.worker("/agent/"+action,"Bearer "+token if token else "",json.dumps(data))
        if action=="finish" and not result.get("repeated"):
            raise TimeoutError("lost first acknowledgement")
        return result
    def download(url,timeout):
        assert url.startswith(receiver.ENGINE+"download?") and timeout>0
        form=parse_qs(urlsplit(url).query)
        assert form["id"]==["1701"] and form["embed"]==["1"] and form["artist"]==["岸边乐队"]
        reply=BytesIO(queued.read_bytes())
        reply.headers={"Content-Length":str(queued.stat().st_size)}
        return reply

    ticket=phone("/links/pair",kind="nas",name="test")
    hit,=phone("/music/search",q="Night Ferry",source="mix")["items"]
    key=hit["key"]
    assert phone("/music/control",op="queue",keys=[key])["count"]==1
    assert phone("/music/control",op="queue",keys=[key])["count"]==0
    assert phone("/music/status")["counts"]["waiting"]==1
    receive=receiver.receive
    with patch.object(receiver,"call",post), patch.object(receiver.client,"open",side_effect=download) as source, \
         patch.object(receiver,"receive",side_effect=lambda item, **kwargs: receive(item,root/"library", **kwargs)):
        token=receiver.enroll("nas",state,ticket["code"])
        assert receiver.cycle(token,state)==1
        try:
            receiver.cycle(token,state)
            raise AssertionError("expected missing acknowledgement")
        except TimeoutError:
            assert (state/"receipt.json").is_file()
        assert receiver.cycle(token,state)>=10
        assert source.call_count==1 and not (state/"receipt.json").exists()
    final,=phone("/music/library",group="done",page=0)["items"]
    assert final["key"]==key and final["detail"]=="saved" and final["state"]=="done"
    assert final["size"]==queued.stat().st_size
    stored,=[p for p in (root/"library").iterdir() if key[:12] in p.name]
    assert stored.read_bytes()==queued.read_bytes()
    assert not list((root/"library").glob("*.part"))
    def candidates():
        return api("search3",True,dict(query=final["name"])).get("searchResult3",{}).get("song",[])
    indexed,=ready(candidates)
    assert indexed["title"]==final["name"] and indexed["artist"]==final["artist"]
    assert indexed["album"]==final["album"] and abs(indexed["duration"]-final["duration"])<=1
    assert indexed["size"]==final["size"]
    params=dict(id=indexed["id"],format="raw")
    assert api("stream",False,params,offset=128,expected=queued)==api("stream",True,params,offset=128,expected=queued)
    print("One queue item, one file, lost acknowledgement recovered, tags indexed, both streams identical")

queue_roundtrip()

# Exercise the same read-only inventory request that the mobile client uses.
def inventory(use_relay):
    seen=[]
    for start in (0,3,6):
        page=api("search3",use_relay,dict(query='""',artistCount=0,albumCount=0,songOffset=start,songCount=3))
        batch=page["searchResult3"]["song"]
        assert len(batch)==min(3,8-start)
        seen.extend(t["id"] for t in batch)
    assert len(set(seen))==8
    return seen

assert inventory(False)==inventory(True)
print("All eight recordings imported in three read-only pages, direct and via relay")

# Only now add the art fixtures, preserving all eight-song paging assertions above.
for title in ("Lagoon","Orchard"):
    directory=root/"existing"/title
    directory.mkdir()
    if title=="Lagoon":
        os.link(root/"sleeves"/"Lagoon.png", directory/"folder.png")
    os.link(root/"sleeves"/(title+".mp3"),directory/(title+".mp3"))

def artwork_ready(title):
    rows=api("search3",False,dict(query='""',artistCount=0,albumCount=0,songCount=120))["searchResult3"]["song"]
    song=next((s for s in rows if s["title"]==title),None)
    if not song or not song.get("albumId"):
        return None
    albums=api("getAlbumList2",True,dict(type="newest",size=41))["albumList2"]["album"]
    album=next((a for a in albums if a["id"]==song["albumId"]),None)
    if not album or not album.get("coverArt"):
        return None
    group=api("getAlbum",True,dict(id=album["id"]))["album"]
    assert song["id"] in [s["id"] for s in group["song"]]
    # The two routes can see different phases of the initial artwork scan.
    # Wait for real image bodies, including the raw album-ID fallback.
    refs=(song.get("coverArt") or song["albumId"],album["coverArt"],song["albumId"])
    result=[]
    for ref,size in zip(refs,(164,560,164)):
        fields=dict(id=ref,size=size)
        direct=api("getCoverArt",False,fields)
        relayed=api("getCoverArt",True,fields)
        if not direct or not relayed:
            return None
        assert direct==relayed
        result.append(direct)
    return result

for title in ("Lagoon","Orchard"):
    for i,data in enumerate(ready(lambda:artwork_ready(title))):
        (root/"sleeves"/(title+str(i)+".response")).write_bytes(data)
print("Verified song and album artwork bytes for both routes")
