"""Manual import of a public Litz release. Serve only to authenticated phones.

Run 'python update_cache.py /data' to stage the current official Android build.
Add --previews to stage only the opt-in preview channels, leaving latest untouched.
There is no public upload interface or caller-controlled proxy URL.
"""
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import tempfile
import urllib.request

PROJECT = "Tangzishun-Li/Litz-app"
RELEASES = "https://api.github.com/repos/" + PROJECT + "/releases"
LATEST = RELEASES + "/latest"
CHANNELS = ("music", "reader", "interests", "rss", "preview.1")
PART = r"(?:0|[1-9][0-9]{0,4})"
STABLE = re.compile(rf"v{PART}[.]{PART}(?:[.]{PART})?")
PREVIEW = re.compile(rf"v{PART}[.]{PART}[.]{PART}-({'|'.join(map(re.escape, CHANNELS))})")


def manifest(obj, *, preview=False):
    tag = obj["tag_name"]
    if preview:
        if obj.get("draft") is not False or obj.get("prerelease") is not True or not PREVIEW.fullmatch(tag):
            raise ValueError("Not a published module preview")
    elif obj.get("draft", False) is not False or obj.get("prerelease", False) is not False or not STABLE.fullmatch(tag):
        raise ValueError("Not a stable release")
    name = "Litz-" + tag[1:] + ".apk"
    asset, = [entry for entry in obj["assets"] if entry["name"] == name]
    url = "https://github.com/" + PROJECT + "/releases/download/" + tag + "/" + name
    if (asset.get("state", "uploaded") != "uploaded" or type(asset["size"]) is not int or
            asset["browser_download_url"] != url or not 1 <= asset["size"] <= 300 << 20 or
            not re.fullmatch("sha256:[0-9a-f]{64}", asset["digest"])):
        raise ValueError("Unexpected asset")
    row = {k: asset[k] for k in ("name", "size", "browser_download_url", "digest")}
    if isinstance(asset.get("id"), int) and asset["id"] > 0:
        row["id"] = asset["id"]
    result = {"tag_name": tag, "assets": [row]}
    if preview:
        result.update(draft=False, prerelease=True)
    return result


def store(root, value, source, *, preview=False):
    info = manifest(value, preview=preview)
    slot = "preview-" + info["tag_name"].split("-")[1] + ".json" if preview else "latest.json"
    asset = info["assets"][0]
    directory = root / "updates"
    directory.mkdir(exist_ok=True, mode=0o700)
    digest = hashlib.sha256()
    with tempfile.TemporaryDirectory(dir=directory) as name:
        tmp = Path(name)
        with (tmp / "package").open("wb") as out:
            while True:
                line = source.read(131072)
                if not line:
                    break
                if out.tell() + len(line) > asset["size"]:
                    raise ValueError("Unexpected length")
                out.write(line)
                digest.update(line)
            if out.tell() != asset["size"] or "sha256:" + digest.hexdigest() != asset["digest"]:
                raise ValueError("Invalid package")
        (tmp / "manifest").write_text(json.dumps(info), encoding="utf8")
        os.replace(tmp / "package", directory / (digest.hexdigest() + ".apk"))
        os.replace(tmp / "manifest", directory / slot)
    return info["tag_name"]


def _read(root, channel=None):
    if channel is not None and channel not in CHANNELS:
        return None
    try:
        directory = root / "updates"
        slot = f"preview-{channel}.json" if channel else "latest.json"
        with (directory / slot).open("rb") as stream:
            raw = stream.read(8193)
        if len(raw) > 8192:
            return None
        doc = manifest(json.loads(raw), preview=channel is not None)
        if channel and not doc["tag_name"].endswith("-"+channel):
            return None
        asset = doc["assets"][0]
        apk = directory / (asset["digest"][7:] + ".apk")
        return doc if apk.is_file() and not apk.is_symlink() and apk.stat().st_size == asset["size"] else None
    except (KeyError, ValueError, TypeError, OSError, IndexError):
        return None


def latest(root):
    return _read(root)


def previews(root):
    return [row for channel in CHANNELS if (row := _read(root, channel)) is not None]


def package(root, path, requested):
    match = re.fullmatch(r"/updates/apk/([0-9a-f]{64})", path)
    if not match:
        return None
    digest = match[1]
    # An APK without a matching active manifest must remain inaccessible.
    asset = next((row["assets"][0] for key in (None, *CHANNELS)
                  if (row := _read(root, key)) and row["assets"][0]["digest"] == "sha256:" + digest), None)
    if not asset:
        return None
    total = asset["size"]
    valid = re.fullmatch(r"bytes=(\d{1,12})-", requested or "")
    if requested and (not valid or int(valid[1]) >= total):
        raise ValueError("Range unavailable")
    offset = int(valid[1]) if valid else 0
    headers = {"Content-Type": "application/vnd.android.package-archive",
               "Accept-Ranges": "bytes", "Content-Length": str(total - offset)}
    if valid:
        headers["Content-Range"] = f"bytes {offset}-{total - 1}/{total}"

    def chunks():
        with (root / "updates" / (digest + ".apk")).open("rb") as f:
            f.seek(offset)
            yield from iter(lambda: f.read(128 * 1024), b"")
    return (206 if valid else 200), headers, chunks()


class OfficialOnly(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        from urllib.parse import urlsplit
        target = urlsplit(newurl)
        if target.scheme != "https" or target.netloc not in {
                "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"}:
            raise ValueError("Unexpected download host")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def sync(root):
    http = urllib.request.build_opener(OfficialOnly)
    with http.open(urllib.request.Request(LATEST, headers={"User-Agent": "Litz-release-sync"}), timeout=18) as response:
        info = manifest(json.loads(response.read(1 << 20)))
    if info != latest(root):
        with http.open(info["assets"][0]["browser_download_url"], timeout=45) as response:
            store(root, info, response)
    return info["tag_name"]


def preview_catalog(rows):
    if not isinstance(rows, list):
        raise ValueError("Expected a GitHub release list")
    counts = {}
    candidates = {}
    for row in rows:
        try:
            info = manifest(row, preview=True)
        except (KeyError, TypeError, ValueError, IndexError):
            continue
        tag = info["tag_name"]
        counts[tag] = counts.get(tag, 0) + 1
        candidates[tag] = info
    best = {}
    for tag, info in candidates.items():
        if counts[tag] != 1:
            continue
        name, channel = tag[1:].split("-")
        number = tuple(map(int, name.split(".")))
        if channel not in best or number > best[channel][0]:
            best[channel] = (number, info)
    return {k: best[k][1] for k in CHANNELS if k in best}


def sync_previews(root):
    http = urllib.request.build_opener(OfficialOnly)
    request = urllib.request.Request(RELEASES + "?per_page=30", headers={"User-Agent": "Litz-preview-sync"})
    with http.open(request, timeout=18) as response:
        raw = response.read((2 << 20) + 1)
        if len(raw) > 2 << 20:
            raise ValueError("Preview list too large")
        catalog = preview_catalog(json.loads(raw))
    for channel, info in catalog.items():
        if info != _read(root, channel):
            with http.open(info["assets"][0]["browser_download_url"], timeout=45) as response:
                store(root, info, response, preview=True)
    # Withdraw stale listings only after a successful sync. Never delete unrelated files.
    for channel in set(CHANNELS) - catalog.keys():
        (root / "updates" / f"preview-{channel}.json").unlink(missing_ok=True)
    return [row["tag_name"] for row in catalog.values()]


if __name__ == "__main__":
    if len(sys.argv) not in (2, 3) or sys.argv[2:] not in ([], ["--previews"]):
        sys.exit("usage: python update_cache.py <data-directory> [--previews]")
    print((sync_previews if len(sys.argv) == 3 else sync)(Path(sys.argv[1])))
