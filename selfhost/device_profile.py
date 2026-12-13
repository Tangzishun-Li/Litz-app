"""Optional non-secret routes for a phone which still holds its original signing key.

Call only after DeviceAccess.verify. A monitor never returns names or desktop
settings. Fields outside the allowlist (including any keys or tokens) are ignored.
"""
import json
from urllib.parse import urlsplit


def _text(value, bound=1024):
    if (isinstance(value, str) and 0 < len(value) <= bound
            and all(c.isprintable() and c not in "\u202e\u202d" for c in value)):
        return value.strip()
    return ""


def _url(value, schemes=("https",)):
    value = _text(value)
    url = urlsplit(value)
    if (url.scheme not in schemes or not url.hostname or "\\" in value or "@" in url.netloc
            or any(c.isspace() for c in value) or "?" in value or "#" in value
            or url.port == 0):
        return ""
    return value.rstrip("/")


def profile(root, audience):
    try:
        with (root / "device-profile.json").open("rb") as source:
            raw = source.read(8193)
        if len(raw) > 8192:
            return None
        data = json.loads(raw)
        if not isinstance(data, dict) or data.get("version") != 1:
            return None
        if audience == "hub":
            edge = _url(data.get("edge"))
            return {"version": 1, "edge": edge} if edge else None
        hub = _url(data.get("hub"))
        if audience != "seoul" or not hub:
            return None
        out = {"version": 1, "hub": hub, "labels": {}, "defaults": {}}
        labels = data.get("labels")
        if isinstance(labels, dict):
            for key in ("linux", "windows", "pc", "seoul"):
                label = _text(labels.get(key), 48)
                if label:
                    out["labels"][key] = label
        defaults = data.get("defaults")
        if isinstance(defaults, dict):
            for key, value in (("blog", _url(defaults.get("blog"))),
                               ("pc", _text(defaults.get("pc"), 64)),
                               ("relay", _url(defaults.get("relay"), ("ws", "wss")))):
                if value:
                    out["defaults"][key] = value
        return out
    except (OSError, ValueError, RecursionError):
        return None
