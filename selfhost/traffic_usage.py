"""Account quota lookup. Signed phone calls only. No URL storage, cookies or payload forwarding."""
import http.client
import ipaddress
import json
import os
import re
import socket
import ssl
import threading
import time
from urllib.parse import urljoin, urlsplit

LIMIT = threading.BoundedSemaphore(3)
AGENT = "clash.meta/Litz-5.0 (subscription usage)"
# No translated or embedded address routes, local subnets, or documentation networks.
EXCLUDED = tuple(ipaddress.ip_network(s) for s in (
    "0.0.0.0/8", "100.64.0.0/10", "192.0.0.0/24", "192.88.99.0/24", "198.18.0.0/15",
    "2001::/23", "2002::/16", "3fff::/20", "64:ff9b::/96", "64:ff9b:1::/48",
)) + tuple(ipaddress.ip_network(value.strip(), strict=False)
           for value in os.getenv("LITZ_BLOCK_NETWORKS","").split(",") if value.strip())
IPV6_UNICAST = ipaddress.ip_network("2000::/3")
HOST_LABEL = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
NUMBER = re.compile(r"[0-9]{1,19}")
FIELDS = {"upload", "download", "total", "expire"}


def parse(values):
    result = {}
    for text in values:
        if len(text) > 4096:
            continue
        for item in re.split("[;,]", text):
            key, _, value = item.partition("=")
            key = key.strip().lower()
            value = re.sub(r"[.]0+$", "", value.strip().strip('"'))
            if key not in FIELDS or not NUMBER.fullmatch(value):
                continue
            n = int(value)
            if n >= 2**63:
                continue
            if key == "expire":
                if n >= 10**12:
                    n //= 1000
                if n > 253402300799:
                    continue
            if key in result and result[key] != n:
                return {}
            result[key] = n
    return result


def destination(url):
    if (not isinstance(url, str) or not 9 <= len(url) <= 3000 or not url.isascii()
            or any(ord(c) <= 32 or ord(c) == 127 or c in "\\#\"" for c in url)):
        raise ValueError()
    split = urlsplit(url)
    host = split.hostname or ""
    port = split.port or 443
    if (split.scheme != "https" or not host or "@" in split.netloc or "%" in split.netloc
            or split.netloc.endswith(":") or split.port == 0 or port not in (443, 8443)
            or len(host) > 253 or host.endswith((".local", ".internal", ".home.arpa", ".localhost", ".lan"))):
        raise ValueError()
    if ":" in host:
        if not isinstance(ipaddress.ip_address(host), ipaddress.IPv6Address):
            raise ValueError()
    elif "." not in host or not all(HOST_LABEL.fullmatch(label) for label in host.split(".")):
        raise ValueError()
    path = split.path or "/"
    if split.query:
        path += "?" + split.query
    if path.startswith("//"):
        raise ValueError()
    return host, port, path


def resolve(host, port):
    answers = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    if not answers:
        raise OSError()
    allowed = []
    for family, kind, proto, _, target in answers:
        if family not in (socket.AF_INET, socket.AF_INET6) or "%" in target[0]:
            raise ValueError()
        addr = ipaddress.ip_address(target[0])
        if (not addr.is_global or addr.is_loopback or addr.is_link_local or addr.is_multicast
                or addr.is_reserved or addr.is_unspecified or addr.is_private
                or (addr.version == 6 and addr not in IPV6_UNICAST)
                or any(addr in net for net in EXCLUDED)):
            raise ValueError()
        # Reconstruct the numeric target to avoid a second DNS resolution or a scope ID.
        allowed.append((family, str(addr)))
    # Seoul may have only an IPv4 default route.
    return min(allowed, key=lambda x: x[0] != socket.AF_INET)


class ResolvedTLS(http.client.HTTPSConnection):
    def __init__(self, host, port, answer, timeout):
        super().__init__(host, port, timeout=timeout, context=ssl.create_default_context())
        self.answer = answer

    def connect(self):
        family, address = self.answer
        sock = socket.socket(family, socket.SOCK_STREAM)
        try:
            sock.settimeout(self.timeout)
            sock.connect((address, self.port))
            self.sock = self._context.wrap_socket(sock, server_hostname=self.host)
        except Exception:
            sock.close()
            raise


def lookup(url):
    deadline = time.monotonic() + 7.5
    host, port, path = destination(url)
    answer = resolve(host, port)
    for attempt in range(3):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError()
        conn = ResolvedTLS(host, port, answer, remaining)
        try:
            conn.request("GET", path, headers={"User-Agent": AGENT, "Accept": "*/*",
                                                "Connection": "close", "Accept-Encoding": "identity"})
            with conn.getresponse() as reply:
                if reply.status in (301, 302, 303, 307, 308):
                    location = reply.headers.get("Location", "")
                    if not location or attempt == 2:
                        return {"status": "redirect"}
                    url = urljoin(url, location)
                    h, p, path = destination(url)
                    if (host, port) != (h, p):
                        return {"status": "redirect"}
                    continue
                if reply.status == 429:
                    return {"status": "limited"}
                if reply.status in (401, 403, 404, 410):
                    return {"status": "denied"}
                if not 200 <= reply.status < 300:
                    return {"status": "unavailable"}
                # A subscription body may contain secrets. Never read or decode it.
                usage = parse(reply.headers.get_all("Subscription-Userinfo", []) +
                          reply.headers.get_all("Subscription-User-Info", []) +
                          reply.headers.get_all("X-Subscription-Userinfo", []))
                if not usage:
                    return {"status": "missing"}
                return {"status": "ok", "usage": usage}
        finally:
            conn.close()


def query(body):
    if not LIMIT.acquire(blocking=False):
        return {"status": "busy"}
    try:
        item = json.loads(body.decode("utf8"))
        if not isinstance(item, dict) or set(item) != {"url"}:
            return {"status": "unsupported"}
        return lookup(item["url"])
    except (TypeError, ValueError, RecursionError, UnicodeError):
        return {"status": "unsupported"}
    except Exception:
        # The exception may include request details. Nothing from it goes to logs or the caller.
        return {"status": "unavailable"}
    finally:
        LIMIT.release()
