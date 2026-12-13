"""Manual import of a public Litz release. Serve only to authenticated phones.

Run 'python update_cache.py /data' to stage the current official Android build.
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
LATEST = "https://api.github.com/repos/" + PROJECT + "/releases/latest"


def manifest(obj):
    tag = obj["tag_name"]
    if obj.get("draft") or obj.get("prerelease") or not re.fullmatch(r"v\d{1,5}(?:\.\d{1,5}){1,2}", tag):
        raise ValueError("Not a stable release")
    name = "Litz-" + tag[1:] + ".apk"
    asset, = [entry for entry in obj["assets"] if entry["name"] == name]
    url = "https://github.com/" + PROJECT + "/releases/download/" + tag + "/" + name
    if (asset["browser_download_url"] != url or not 1 <= asset["size"] <= 300 << 20 or
            not re.fullmatch("sha256:[0-9a-f]{64}", asset["digest"])):
        raise ValueError("Unexpected asset")
    row = {k: asset[k] for k in ("name", "size", "browser_download_url", "digest")}
    if isinstance(asset.get("id"), int) and asset["id"] > 0:
        row["id"] = asset["id"]
    return {"tag_name": tag, "assets": [row]}


def store(root, value, source):
    info = manifest(value)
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
        os.replace(tmp / "manifest", directory / "latest.json")
    return info["tag_name"]


def latest(root):
    try:
        directory = root / "updates"
        raw = (directory / "latest.json").read_bytes()
        if len(raw) > 8192:
            return None
        doc = manifest(json.loads(raw))
        asset = doc["assets"][0]
        apk = directory / (asset["digest"][7:] + ".apk")
        return doc if apk.is_file() and not apk.is_symlink() and apk.stat().st_size == asset["size"] else None
    except (KeyError, ValueError, TypeError, OSError, IndexError):
        return None


def package(root, path, requested):
    info = latest(root)
    if not info:
        return None
    asset = info["assets"][0]
    digest = asset["digest"][7:]
    if path != "/updates/apk/" + digest:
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


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("usage: python update_cache.py <data-directory>")
    print(sync(Path(sys.argv[1])))
