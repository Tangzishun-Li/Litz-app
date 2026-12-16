"""FreshRSS Google Reader adapter. Preview and inbox read stored entries, never the origin."""
from hashlib import sha256
from html import escape
from html.parser import HTMLParser
from http.client import HTTPException
import json
import re
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlencode, urljoin, urlsplit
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


def unavailable(reason, account=None):
    return {"feedUnavailable": True, "feeds": [], "categories": [], "capabilities": [],
            "services": [service(reason)], "account": account, "problems": [reason]}


def failure(error):
    if isinstance(error, HTTPError):
        if error.code in (401, 403):
            return "auth"
        if error.code == 404:
            return "api"
        if error.code == 429:
            return "limited"
        return "upstream"
    if isinstance(error, TimeoutError) or isinstance(getattr(error, "reason", None), TimeoutError):
        return "timeout"
    if isinstance(error, (URLError, OSError, HTTPException)):
        return "network"
    if isinstance(error, Problem) and error.code == "auth":
        return "auth"
    return "format"


class Excerpt(HTMLParser):
    """Extract bounded text only. Do not forward markup, media, links or hidden content."""
    ignore = {"script", "style", "head", "template", "svg", "iframe", "noscript", "object", "form"}
    void = {"br", "hr", "img", "meta", "link", "input", "source", "wbr", "track", "area",
            "base", "col", "embed", "param"}
    blocks = {"p", "div", "li", "br", "hr", "blockquote", "article", "tr", "h1", "h2", "h3"}

    def __init__(self):
        super().__init__()
        self.text = []
        self.hidden = []

    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        hide = (tag in self.ignore or "hidden" in a or a.get("aria-hidden") == "true"
                or re.search(r"(display\s*:\s*none|visibility\s*:\s*hidden)", a.get("style") or "", re.I))
        if self.hidden or hide:
            if tag not in self.void:
                self.hidden.append(tag)
        elif tag in self.blocks:
            self.text.append("\n")

    def handle_endtag(self, tag):
        if self.hidden:
            if self.hidden[-1] == tag:
                self.hidden.pop()
        elif tag in self.blocks:
            self.text.append("\n")

    def handle_data(self, data):
        if not self.hidden:
            self.text.append(re.sub(r"\s+", " ", data))


def plain(value, limit):
    parser = Excerpt()
    parser.feed(str(value or "")[:64000])
    parser.close()
    parts = (" ".join(p.split()) for p in "".join(parser.text).splitlines())
    text = "\n".join(p for p in parts if p)
    return text[:limit] + ("…" if len(text) > limit else "")


def image_reference(attrs, base):
    """Only reference a visible HTTPS image. Never fetch it or trust a page-supplied base."""
    if "hidden" in attrs or (attrs.get("aria-hidden") or "").lower() == "true":
        return None
    style = re.sub(r"\s+", "", attrs.get("style") or "").lower()
    if re.search(r"display:none|visibility:hidden|opacity:0(?:[;!]|$)|(?:height|width):[012]px", style):
        return None
    for key in ("width", "height"):
        if re.fullmatch(r"0*[012](?:px)?", (attrs.get(key) or "").strip(), re.I):
            return None
    raw = (attrs.get("data-src") or attrs.get("src") or "").strip()
    if not raw or raw.startswith("#") or len(raw) > 2048 or re.search(r"[\s\\\x00-\x1f\x7f]", raw):
        return None
    try:
        src = urljoin(base, raw)
        addr = urlsplit(src)
        host = (addr.hostname or "").lower().rstrip(".")
        if (addr.scheme != "https" or not host or "@" in addr.netloc or addr.port == 0 or len(src) > 2048
                or host == "localhost" or host.endswith((".localhost", ".local")) or "%" in host):
            return None
        if ":" in host or re.fullmatch(r"[0-9.]+", host) or host.startswith("0x"):
            return None
    except ValueError:
        return None
    alt = " ".join((attrs.get("alt") or "").split())[:160]
    return dict(src=src, alt=alt)


class ArticleBody(Excerpt):
    """Only emit structural tags. Optional image references are separate, never raw attributes."""
    marker = "<figure></figure>"
    allowed = {"p", "div", "li", "br", "hr", "blockquote", "ol", "ul", "h1", "h2", "h3", "h4",
               "h5", "h6", "strong", "b", "em", "i", "s", "del", "pre", "code", "table", "tr", "td", "th"}

    def __init__(self, image_base=None):
        super().__init__()
        self.image_base = image_base
        self.images = []

    def handle_starttag(self, tag, attrs):
        before = len(self.text)
        super().handle_starttag(tag, attrs)
        del self.text[before:]
        if not self.hidden and tag in self.allowed:
            self.text.append("<" + tag + ">")
        elif not self.hidden and tag == "img" and self.image_base is not None and len(self.images) < 16:
            ref = image_reference(dict(attrs), self.image_base)
            if ref:
                self.text.append(self.marker)
                self.images.append(ref)

    def handle_endtag(self, tag):
        if self.hidden:
            super().handle_endtag(tag)
        elif tag in self.allowed and tag not in self.void:
            self.text.append("</" + tag + ">")

    def handle_data(self, data):
        if not self.hidden:
            self.text.append(escape(data, quote=False))


def article_link(entry):
    for item in entry.get("alternate") or []:
        address = item.get("href") if isinstance(item, dict) else None
        if not isinstance(address, str) or len(address) > 2048 or re.search(r"[\s\\\x00-\x1f]", address):
            continue
        try:
            u = urlsplit(address)
            if u.scheme in ("http", "https") and u.hostname and "@" not in u.netloc:
                return address
        except ValueError:
            continue
    return ""


def reader_flags(api, request, rows, account):
    # Explicit target states are safe to replay after an interrupted acknowledgement.
    # Never use mark-all-as-read, or accept a URL, tag or stream from the phone.
    field, value, changes = request.get("field"), request.get("value"), request.get("items")
    check(field in ("read", "starred") and type(value) is bool)
    check(isinstance(changes, list) and 1 <= len(changes) <= 12)
    feeds = {row["id"] for row in rows}
    expected = {}
    for item in changes:
        check(isinstance(item, dict))
        key, feed = item.get("id"), item.get("feed")
        check(isinstance(key, str) and 0 < len(key) <= 1024 and key.isprintable()
              and key == key.strip() and key not in expected)
        check(type(feed) is int and feed in feeds, 404, "feed_missing")
        expected[key] = "feed/" + str(feed)
    ids = [("i", key) for key in expected]
    actual = json.loads(api("stream/items/contents?output=json", ids))["items"]
    check(len(actual) == len(expected), 404, "article_missing")
    verified = set()
    for entry in actual:
        key = entry.get("id")
        check(key in expected and key not in verified and
              entry.get("origin", {}).get("streamId") == expected[key], 404, "article_missing")
        verified.add(key)
    token = api("token").strip()
    form = ids + [("a" if value else "r", "user/-/state/com.google/" + field), ("T", token)]
    check(token and api("edit-tag", form).strip() == "OK", 502)
    return {"account": account, "accepted": list(expected)}


def preview(api, request, rows, account, *, inbox=False):
    # Only a subscribed numeric feed ID can select a stream. No caller-supplied URL or API path.
    feed = request.get("feed")
    allowed = {"feed/" + str(row["id"]): row["id"] for row in rows}
    check((inbox and feed is None) or (type(feed) is int and "feed/" + str(feed) in allowed),
          404, "feed_missing")
    limit = request.get("limit", 12)
    cursor = request.get("cursor", "")
    view = request.get("view", "recent")
    check(type(limit) is int and 1 <= limit <= 12 and view in ("recent", "unread", "starred"))
    check(isinstance(cursor, str) and re.fullmatch(r"[0-9]{0,64}", cursor))
    query = dict(output="json", n=limit)
    if cursor:
        query["c"] = cursor
    if view == "unread":
        query["xt"] = "user/-/state/com.google/read"
    elif view == "starred":
        query["it"] = "user/-/state/com.google/starred"
    stream = "feed/" + str(feed) if feed is not None else "user/-/state/com.google/reading-list"
    data = json.loads(api("stream/contents/" + stream + "?" + urlencode(query)))
    items, seen = [], set()
    for entry in data["items"][:limit]:
        source = entry.get("origin", {}).get("streamId")
        if source not in allowed or (feed is not None and source != stream):
            continue
        key = entry.get("id")
        if (not isinstance(key, str) or not key or len(key) > 1024 or key in seen or
                not key.isprintable() or key != key.strip()):
            continue
        seen.add(key)
        states = entry.get("categories", [])
        unread = not any(s.endswith("/state/com.google/read") for s in states)
        starred = any(s.endswith("/state/com.google/starred") for s in states)
        if (view == "unread" and not unread) or (view == "starred" and not starred):
            continue
        content = entry.get("summary") or entry.get("content") or {}
        published = entry.get("published")
        raw = content.get("content")
        row = dict(id=key, feed=allowed[source], title=plain(entry.get("title"), 240) or "无标题",
                   published=published if type(published) is int and 0 < published < 253402300800 else 0,
                   unread=unread, starred=starred, summary=plain(raw, 480 if inbox else 4000))
        if inbox:
            link = article_link(entry)
            inline = request.get("inlineImages") is True
            parser = ArticleBody(link if inline else None)
            body = str(raw or "")
            parser.feed(body[:96000])
            parser.close()
            safe = "".join(parser.text)
            row.update(content=safe[:48000], link=link,
                       truncated=len(body) > 96000 or len(safe) > 48000)
            if inline:
                row["images"] = parser.images[:row["content"].count(ArticleBody.marker)]
            if request.get("includeAuthor") is True and isinstance(entry.get("author"), str):
                author = plain(entry["author"], 120)
                if author and "@" not in author and "://" not in author:
                    row["author"] = author[:120]
        items.append(row)
    after = data.get("continuation")
    if not isinstance(after, str) or not re.fullmatch(r"[0-9]{1,64}", after) or after == cursor:
        after = None
    return {"account": account, "feed": feed, "items": items, "next": after}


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
        if counts is not None and key in counts:
            # Missing is distinct from an explicit zero. Keep valid rows on a partial response.
            value = str(counts[key].get("count"))
            if re.fullmatch(r"[0-9]{1,10}", value) and int(value) <= 2147483647:
                row["unread"] = int(value)
            newest = str(counts[key].get("newestItemTimestampUsec"))
            if re.fullmatch(r"[0-9]{1,18}", newest) and 0 < int(newest) // 1000000 < 253402300800:
                row["newest"] = int(newest) // 1000000
        rows.append(row)
    if not groups:
        register("Uncategorized")
    return rows, groups


class Feeds:
    def __init__(self, root):
        self.config = root / "rss.json"

    def settings(self):
        cfg = json.loads(self.config.read_text("utf-8-sig"))
        # Namespace, not authentication. Password rotation keeps the same account.
        owner = secure(cfg["base"]) + "\0" + cfg["user"]
        return cfg, sha256(owner.encode()).hexdigest()

    def route(self, path, body):
        fetching = path == "/rss" and body is None
        if not self.config.is_file():
            if fetching:
                return 200, unavailable("unconfigured")
            raise Problem(503, "rss")
        account = None
        try:
            cfg, account = self.settings()
            response = self.handle(cfg, path, body, fetching, account)
            if fetching or path in ("/rss/preview", "/rss/inbox", "/rss/flags"):
                # A config import while waiting for FreshRSS must not return a previous owner's data.
                check(self.settings()[1] == account, 409, "rss_account")
            return response
        except (HTTPException, OSError, ValueError, KeyError, IndexError, TypeError,
                AttributeError, RecursionError, Problem) as error:
            if fetching:
                if isinstance(error, Problem) and error.code == "rss_account":
                    return 200, unavailable("account")
                return 200, unavailable(failure(error) if account else "config", account)
            raise

    def handle(self, cfg, path, body, fetching, account):
        check(fetching or body is not None, 405)
        base = secure(cfg["base"]) + "/api/greader.php"
        request = decode(body) if not fetching else {}
        if ("account" in request or path in ("/rss/preview", "/rss/inbox", "/rss/flags")
                or path.startswith("/rss/rename-category/")):
            check(request.get("account") == account, 409, "rss_account")
        if path == "/rss/channel":
            return 200, {"id": youtube(request.get("handle"))}
        login = read(base + "/accounts/ClientLogin",
                     {"Email": cfg["user"], "Passwd": cfg["password"]}, limit=8192)
        auth = next((line[5:] for line in login.splitlines() if line.startswith("Auth=")), "")
        check(auth and auth.isprintable(), 502, "auth")
        def api(action, form=None):
            if form is not None:
                check(self.settings()[1] == account, 409, "rss_account")
            # Full HTML is larger than a feed directory. Keep a hard page limit
            # before parsing, then return only each article's bounded safe body.
            if action.startswith("stream/") and path in ("/rss/inbox", "/rss/flags"):
                return read(base + API + action, form, "GoogleLogin auth=" + auth, limit=8 * 1024 * 1024)
            return read(base + API + action, form, "GoogleLogin auth=" + auth)
        items = json.loads(api("subscription/list?output=json"))["subscriptions"]
        if path in ("/rss/preview", "/rss/inbox"):
            return 200, preview(api, request, collect(items, None)[0], account, inbox=path == "/rss/inbox")
        if path == "/rss/flags":
            return 200, reader_flags(api, request, collect(items, None)[0], account)
        counts, tags, problems = None, [], []
        try:
            tags = json.loads(api("tag/list?output=json")).get("tags", [])
            if not isinstance(tags, list) or any(
                    not isinstance(t, dict) or not isinstance(t.get("id"), str) for t in tags):
                raise ValueError
        except (OSError, ValueError, HTTPException, AttributeError, Problem):
            tags = []
            problems.append("folders")
        if fetching:
            try:
                data = json.loads(api("unread-count?output=json"))["unreadcounts"]
                if not isinstance(data, list):
                    raise ValueError
                counts = {r["id"]: r for r in data if isinstance(r, dict) and isinstance(r.get("id"), str)}
            except (OSError, ValueError, KeyError, TypeError, HTTPException, Problem):
                problems.append("counts")
        rows, groups = collect(items, counts, tags)
        if fetching and counts is not None and any("unread" not in row for row in rows):
            problems.append("counts")
        caps = ["youtube", "rename", "move", "preview", "inbox", "articleFlags"]
        # A legacy tag with no explicit type could be an article label. Never rename it.
        folders = {t["id"].split("/", 3)[-1] for t in tags if t.get("type") == "folder"
                   and re.fullmatch(r"user/[^/]+/label/.+", t.get("id", ""))}
        if folders:
            caps.append("renameCategory")
        if cfg.get("bili"):
            secure(cfg["bili"])
            caps.append("bili")
        if cfg.get("refresh"):
            secure(cfg["refresh"])
            caps.append("refresh")
        if fetching:
            return 200, {"capabilities": caps, "feeds": rows, "services": [service("healthy")],
                         "account": account, "problems": problems,
                         "categories": [dict(id=k, title=v, canRename=v in folders) for k, v in groups.items()]}
        if path == "/rss/refresh":
            check("refresh" in caps, 409)
            check(self.settings()[1] == account, 409, "rss_account")
            # Only a preconfigured endpoint can be called. Do not reflect the request body.
            secret = cfg.get("refreshToken")
            read(cfg["refresh"], {}, "Bearer " + secret if secret else None, limit=4096)
            return 202, {"ok": True}
        title = request.get("title", "")
        check(isinstance(title, str) and len(title) <= 48 and
              (not title or title.isprintable()) and not re.search("[<>]", title))
        title = title.strip()
        if match := re.fullmatch(r"/rss/rename-category/(" + NUM + ")", path):
            current = groups.get(int(match[1]))
            check(current in folders, 404, "folder_missing")
            check(title and "/" not in title and title != "Uncategorized")
            labels = {t["id"].split("/", 3)[-1].casefold() for t in tags if "/label/" in t["id"]}
            check(title.casefold() not in labels and
                  title.casefold() not in {name.casefold() for name in groups.values()}, 409, "folder_exists")
            form = dict(s="user/-/label/" + current, dest="user/-/label/" + title, T=api("token").strip())
            check(form["T"] and api("rename-tag", form).strip() == "OK", 502)
            return 200, {"ok": True}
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
