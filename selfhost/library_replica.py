"""Optional, outbound-only mirror of a Litz encrypted library. No app or SSH key here."""
import hashlib
import json
import os
import re
import shutil
import sys
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import build_opener, HTTPRedirectHandler, Request

from library_store import CHUNK, MAX_ITEM, HISTORY, RESERVE, ID, atomic, sha, valid, encode, index


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def verify(condition):
    if not condition:
        raise ValueError("Invalid mirror data")


def source(config):
    link = config["server"].rstrip("/")
    token = config["token"]
    destination = urlsplit(link)
    verify(destination.scheme == "https" and destination.hostname and destination.username is None
           and destination.password is None and not destination.query and not destination.fragment and valid(token))
    opener = build_opener(NoRedirect)

    def exchange(path, data=None):
        req = Request(link+"/library/copy/"+path, data,
                      headers={"Authorization":"Bearer "+token,"Cache-Control":"no-store",
                               "Accept-Encoding":"identity"})
        with opener.open(req, timeout=35) as r:
            verify(r.status == 200)
            raw = r.read(2*1024**2+1)
            verify(len(raw)<=2*1024**2)
            return raw

    return exchange


def copy(root, exchange):
    """Resume on a whole block boundary. Publish only after all digest checks."""
    root.mkdir(mode=0o700,parents=True,exist_ok=True)
    records = json.loads(exchange("manifest"))["history"]
    verify(isinstance(records, list) and len(records) <= HISTORY)
    if not records:
        return 0
    for r in records:
        objects=r["objects"]
        verify(isinstance(objects,dict) and len(objects)<=4097 and
               valid(r["head"]) and r["head"] in objects)
        verify(all(valid(k) and type(v) is int and 0<v<=MAX_ITEM for k,v in objects.items()))
    current = root/"editions.json"
    previous = current.read_bytes() if current.is_file() else None
    data=encode({"history":records})
    known = index(records)
    verify(sum(known.values())<=8*1024**3)
    count=0
    for key, length in known.items():
        destination=root/(key+".blob")
        if destination.is_file() and destination.stat().st_size==length:
            continue
        verify(shutil.disk_usage(root).free > RESERVE+length)
        part=root/(key+".part")
        if part.exists() and (part.stat().st_size%CHUNK!=0 or part.stat().st_size>length):
            part.unlink()
        with part.open("ab") as stream:
            for pos in range(stream.tell(), length, CHUNK):
                block=exchange("get/"+key+"/"+str(pos//CHUNK))
                verify(len(block)==min(length-pos,CHUNK))
                stream.write(block)
                stream.flush()
            os.fsync(stream.fileno())
        if sha(part)!=key:
            part.unlink(missing_ok=True)
            raise ValueError("Invalid object digest")
        os.replace(part,destination)
        count+=1
    if data!=previous or count:
        atomic(current,data)
    # A failed acknowledgement must be retried without copying the body again.
    receipt=root/"receipt"
    head=records[0]["head"]
    if not receipt.exists() or receipt.read_text()!=head or count:
        verify(json.loads(exchange("ack",encode({"head":head})))["ok"] is True)
        atomic(receipt,head.encode())
    # Retain previous ciphertext through a grace period even on a changed head.
    import time
    for file in root.iterdir():
        if re.fullmatch(ID+r"\.(blob|part)",file.name) and file.stem not in known and file.stat().st_mtime < time.time()-7*86400:
            file.unlink()
    return count


if __name__=="__main__":
    try:
        path=Path(sys.argv[1])
        settings=json.loads(path.read_bytes())
        added=copy(Path(settings["data"]),source(settings))
        if added:
            print("Encrypted library updated",added)
    except Exception as failure:
        # Network errors may include private URLs. Do not log them.
        print("Library mirror will retry",type(failure).__name__,file=sys.stderr)
        sys.exit(1)
