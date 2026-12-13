"""Small FreshRSS Google Reader adapter. Does not store feed URLs or read article bodies."""
from hashlib import sha256
from http.client import HTTPException
import json
import re
from urllib.parse import quote, urlencode, urlsplit
from urllib.request import Request

from collection_service import check, Problem, decode
from sampler import http

AGENT = "Litz/5.0"
API = "/reader/api/0/"
NUM = r"[1-9][0-9]{0,12}"


def secure(address):
    url = urlsplit(address)
    check(url.scheme == "https" and url.hostname and not url.username and not url.password
          and not url.fragment and not url.query and not re.search(r"[\s\\]", address), 503)
    return address.rstrip("/")


def read(url, form=None, auth=None, limit=2097152):
    headers = {"User-Agent": AGENT}
    if auth:
        headers["Authorization"] = auth
    request = Request(url, headers=headers, data=None if form is None else urlencode(form).encode())
    with http.open(request, timeout=6) as resp:
        raw = resp.read(limit + 1)
        check(len(raw) <= limit, 502)
        return raw.decode("utf-8")


def youtube(handle):
    check(isinstance(handle, str) and re.fullmatch(r"[\w.·-]{1,64}", handle))
    html = read("https://www.youtube.com/@" + quote(handle, safe=""))
    ids = re.findall(r'<link rel="(?:canonical|alternate)"[^>]{0,240}?href="https://www\.youtube\.com/(?:channel/|feeds/videos\.xml\?channel_id=)(UC[\w-]{22})"', html, re.ASCII)
    check(len(set(ids)) == 1, 404)
    return ids[0]


def service(health):
    return dict(id="freshrss", status="running" if health=="healthy" else "unknown", health=health)


def unavailable(reason):
    return {"feedUnavailable": True, "feeds": [], "categories": [], "capabilities": [],
            "services": [service(reason)]}


def collect(items, counts, tags=()):
    rows, groups, seen = [], {}, set()
    def register(label):
        check(isinstance(label, str) and len(label) <= 1024, 502)
        key = int(sha256(label.encode()).hexdigest()[:10], 16) + 1
        check(groups.setdefault(key, label) == label, 502)
        return key
    for tag in tags:
        m = re.fullmatch(r"user/[^/]+/label/(.+)", tag.get("id", ""))
        if m and tag.get("type") in ("folder", None):
            register(m[1])
    for item in items:
        key = item["id"]
        if not re.fullmatch("feed/" + NUM, key) or key in seen:
            continue
        seen.add(key)
        cats = item.get("categories") or [{}]
        group = register(cats[0].get("label") or "Uncategorized")
        host = (urlsplit(item.get("url", "")).hostname or "").lower()
        kind = "youtube" if host in ("www.youtube.com", "youtube.com") else (
            "bili" if "/bilibili/user/video/" in item.get("url", "") else "rss")
        row = dict(id=int(key[5:]), title=str(item.get("title") or "未命名")[:256],
                   categoryId=group, kind=kind, period=0)
        if counts is not None:
            row["unread"] = max(0, int(counts.get(key, 0)))
        rows.append(row)
    if not groups:
        register("Uncategorized")
    return rows, groups


class Feeds:
    def __init__(self, root):
        self.config = root / "rss.json"

    def route(self, path, body):
        fetching = path == "/rss" and body is None
        if not self.config.is_file():
            if fetching:
                return 200, unavailable("unconfigured")
            raise Problem(503, "rss")
        try:
            cfg = json.loads(self.config.read_text("utf-8-sig"))
            return self.handle(cfg, path, body, fetching)
        except (HTTPException, OSError, ValueError, KeyError, IndexError, TypeError,
                AttributeError, RecursionError, Problem):
            if fetching:
                return 200, unavailable("unhealthy")
            raise

    def handle(self, cfg, path, body, fetching):
        check(fetching or body is not None, 405)
        base = secure(cfg["base"]) + "/api/greader.php"
        if path == "/rss/channel":
            return 200, {"id": youtube(decode(body).get("handle"))}
        login = read(base + "/accounts/ClientLogin",
                     {"Email": cfg["user"], "Passwd": cfg["password"]}, limit=8192)
        auth = next((line[5:] for line in login.splitlines() if line.startswith("Auth=")), "")
        check(auth and auth.isprintable(), 502)
        def api(action, form=None):
            return read(base + API + action, form, "GoogleLogin auth=" + auth)
        items = json.loads(api("subscription/list?output=json"))["subscriptions"]
        counts, tags = None, []
        try:
            tags = json.loads(api("tag/list?output=json")).get("tags", [])
        except (OSError, ValueError, HTTPException):
            pass  # Older instances may not expose empty folders.
        if fetching:
            try:
                data = json.loads(api("unread-count?output=json"))["unreadcounts"]
                counts = {r["id"]: r["count"] for r in data}
            except (OSError, ValueError, KeyError, HTTPException):
                pass
        rows, groups = collect(items, counts, tags)
        caps = ["youtube", "rename", "move"]
        if cfg.get("bili"):
            secure(cfg["bili"])
            caps.append("bili")
        if cfg.get("refresh"):
            secure(cfg["refresh"])
            caps.append("refresh")
        if fetching:
            return 200, {"capabilities": caps, "feeds": rows, "services": [service("healthy")],
                         "categories": [dict(id=k, title=v) for k, v in groups.items()]}
        if path == "/rss/refresh":
            check("refresh" in caps, 409)
            # Only a preconfigured endpoint can be called. Do not reflect the request body.
            secret = cfg.get("refreshToken")
            read(cfg["refresh"], {}, "Bearer " + secret if secret else None, limit=4096)
            return 202, {"ok": True}
        title = decode(body).get("title", "")
        check(isinstance(title, str) and len(title) <= 48 and
              (not title or title.isprintable()) and not re.search("[<>]", title))
        title = title.strip()
        if match := re.fullmatch(r"/rss/add/(youtube|bili)/([^/]+)/("+NUM+")", path):
            platform, identifier, group = match.groups()
            check(platform in caps and int(group) in groups)
            if platform == "youtube":
                check(re.fullmatch(r"UC[A-Za-z0-9_-]{22}", identifier))
                url = "https://www.youtube.com/feeds/videos.xml?channel_id=" + identifier
            else:
                check(re.fullmatch(r"[1-9][0-9]{0,18}", identifier))
                url = secure(cfg["bili"]) + "/" + identifier
            check(all(x.get("url") != url for x in items), 409, "duplicate")
            form = dict(ac="subscribe", s="feed/"+url, a="user/-/label/"+groups[int(group)], t=title)
        else:
            m = re.fullmatch("/rss/(rename|move)/("+NUM+")(?:/("+NUM+"))?", path)
            check(m and any(r["id"] == int(m[2]) for r in rows), 404)
            form = dict(ac="edit", s="feed/"+m[2])
            if m[1]=="rename":
                check(title and not m[3])
                form["t"] = title
            else:
                check(m[3] and int(m[3]) in groups)
                form["a"] = "user/-/label/" + groups[int(m[3])]
        form["T"] = api("token").strip()
        check(form["T"] and api("subscription/edit", form).strip() == "OK", 502)
        return 200, {"ok": True}
