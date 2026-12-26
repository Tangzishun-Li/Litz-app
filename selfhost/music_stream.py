"""Bounded single-range audio. The caller already checked the signed track path."""
from contextlib import ExitStack
import re
from urllib.error import HTTPError
from music_shelf import check, Problem

CAP=32 << 20

class AudioStream:
    def __init__(self, library, key, header=None, *, resolved=None, catalog=False):
        self.stack=ExitStack()
        try:
            self.prepare(library,key,header,resolved,catalog)
        except Exception:
            self.close()
            raise

    def prepare(self,library,key,header,resolved=None,catalog=False):
        first=0
        last=None
        if header is not None:
            match=re.fullmatch(r"bytes=([0-9]{1,10})-([0-9]{0,10})",header)
            check(match,416)
            first=int(match[1])
            last=int(match[2]) if match[2] else None
            check(first<CAP and (last is None or first<=last),416)
        try:
            if resolved is not None:
                from collection_service import SOURCES
                allowed = SOURCES if catalog else ("netease",)
                check(resolved["key"] == key and resolved["source"] in allowed, 403)
                source = library.preview_item(resolved, False, header)
            else:
                source = library.preview(key, False, header)
            feed = self.stack.enter_context(source)
        except HTTPError as e:
            if e.code==416:
                raise Problem(416) from None
            raise
        mime=feed.headers.get_content_type()
        check(mime.startswith("audio/") or mime in ("application/octet-stream","video/mp4"),502)
        self.feed=feed
        self.headers=[("Content-Type",mime)]
        length=feed.headers.get("Content-Length")
        status=getattr(feed,"status",200)
        check(status in (200,206),502)
        if status==206:
            m=re.fullmatch(r"bytes (\d{1,10})-(\d{1,10})/(\d{1,10})",feed.headers.get("Content-Range",""))
            check(header and m and int(m[1])==first,502)
            size=int(m[3])
            finish=int(m[2])
            check(first<=finish<size and (last is None or finish<=last),502)
            check(length is None or int(length)==finish-first+1,502)
        elif length is not None:
            size=int(length)
            check(0<size<=CAP,413)
            check(first<size,416)
            finish=size-1 if last is None else min(last,size-1)
            # Some upstreams ignore Range. Skip here instead of transferring the prefix again.
            skip=first
            while skip:
                buf=feed.read(min(skip,65536))
                check(buf,502)
                skip-=len(buf)
        else:
            # Chunked upstream of unknown size. 200 lets Media3 do its usual offset skip.
            self.code=200
            self.remaining=CAP
            return
        check(size<=CAP,413)
        self.code=206 if header else 200
        self.remaining=finish+1-first
        self.headers.extend([("Content-Length",str(self.remaining)),("Accept-Ranges","bytes")])
        if self.code==206:
            self.headers.append(("Content-Range",f"bytes {first}-{finish}/{size}"))

    def __iter__(self):
        try:
            while self.remaining>0:
                data=self.feed.read(min(65536,self.remaining))
                if not data:
                    return
                self.remaining-=len(data)
                yield data
        finally:
            self.close()

    def close(self):
        self.stack.close()
