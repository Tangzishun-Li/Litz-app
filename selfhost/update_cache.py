"""Manual import of a public Litz release. Serve only to authenticated phones.

Run 'python update_cache.py /data' to stage the current official Android build.
Add --previews to stage only the opt-in preview channels, leaving latest untouched.
There is no public upload interface or caller-controlled proxy URL.
"""
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import stat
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


INDEX = "Litz-release.json"
INDEX_LIMIT = 32 << 10
DOWNLOAD = "https://github.com/" + PROJECT + "/releases/download/"
DESKTOP = re.compile(rf"({PART}[.]{PART}[.]{PART})-preview[.]([1-9][0-9]{{0,4}})")
SERVICES = ["desktop-grants-v2", "sync-grants-v2"]
# OS floor is the Android API level or macOS major. Windows has no additional floor.
TARGETS = {"android": ("universal", 26), "windows": ("x64", 0), "macos": ("arm64", 14)}


def public_asset(obj, name, limit, *, legacy=False):
    asset, = [entry for entry in obj["assets"] if entry["name"] == name]
    url = DOWNLOAD + obj["tag_name"] + "/" + name
    if (asset.get("state", "uploaded" if legacy else None) != "uploaded"
            or type(asset["size"]) is not int or not 1 <= asset["size"] <= limit
            or asset["browser_download_url"] != url
            or not re.fullmatch("sha256:[0-9a-f]{64}", asset["digest"])):
        raise ValueError("Unexpected release asset")
    return asset


def package_name(tag, platform, version):
    if platform == "android" and version == tag[1:]:
        return f"Litz-{version}.apk"
    desktop = DESKTOP.fullmatch(version)
    if platform not in ("windows", "macos") or not desktop or desktop[1] != tag[1:].split("-")[0]:
        raise ValueError("Desktop preview does not match release")
    suffix = "Windows-x64" if platform == "windows" else "macOS-arm64"
    return f"Litz-Desktop-{version}-{suffix}.zip"


def package_entry(tag, platform, version, code, size, sha256):
    arch, floor = TARGETS[platform]
    android = platform == "android"
    if (type(code) is not int or not (1 <= code <= 2_100_000_000 if android else code == 0)
            or type(size) is not int or not 1 <= size <= (300 if android else 512) << 20
            or not re.fullmatch("[0-9a-f]{64}", sha256)):
        raise ValueError("Bad version code, package size or SHA-256")
    return dict(platform=platform, arch=arch, minOs=floor, version=version, versionCode=code,
                channel="stable" if android and STABLE.fullmatch(tag) else "preview",
                name=package_name(tag, platform, version), size=size, sha256=sha256)


def index_bytes(tag, packages):
    """The only v1 wire format. Rebuilding also rejects unknown/duplicate keys and JSON type coercion."""
    if not (PREVIEW.fullmatch(tag) or STABLE.fullmatch(tag)):
        raise ValueError("Unsupported release tag")
    rows = [package_entry(tag, p["platform"], p["version"], p["versionCode"], p["size"], p["sha256"])
            for p in packages]
    platforms = [p["platform"] for p in rows]
    if "android" not in platforms or len(set(platforms)) != len(rows):
        raise ValueError("Missing APK or duplicate platform")
    doc = dict(schema=1, repository=PROJECT, tag=tag, requiredServices=[],
               optionalServices=SERVICES, packages=rows)
    return json.dumps(doc, sort_keys=True, separators=(",", ":")).encode("ascii")


def index_asset(obj):
    tag = obj["tag_name"]
    if (obj.get("draft") is not False or obj.get("prerelease") is not bool(PREVIEW.fullmatch(tag))
            or not (STABLE.fullmatch(tag) or PREVIEW.fullmatch(tag))):
        raise ValueError("Not a public Litz release")
    return public_asset(obj, INDEX, INDEX_LIMIT)


def verify_index(obj, raw):
    """Check both the index AND every package against independent GitHub release metadata."""
    asset = index_asset(obj)
    if len(raw) != asset["size"] or "sha256:" + hashlib.sha256(raw).hexdigest() != asset["digest"]:
        raise ValueError("Release index checksum mismatch")
    packages = json.loads(raw)["packages"]
    if raw != index_bytes(obj["tag_name"], packages):
        raise ValueError("Unsupported or noncanonical release index")
    for row in packages:
        source = public_asset(obj, row["name"], 512 << 20)
        if (source["size"], source["digest"]) != (row["size"], "sha256:" + row["sha256"]):
            raise ValueError("Release index disagrees with GitHub")
    return packages


def published_packages(http, obj):
    if not any(a["name"] == INDEX for a in obj["assets"]):
        return None  # Pre-v1 release. Never take this path for a damaged published index.
    with http.open(index_asset(obj)["browser_download_url"], timeout=18) as response:
        return verify_index(obj, response.read(INDEX_LIMIT + 1))


def manifest(obj, *, preview=False):
    tag = obj["tag_name"]
    if preview:
        if obj.get("draft") is not False or obj.get("prerelease") is not True or not PREVIEW.fullmatch(tag):
            raise ValueError("Not a published module preview")
    elif obj.get("draft", False) is not False or obj.get("prerelease", False) is not False or not STABLE.fullmatch(tag):
        raise ValueError("Not a stable release")
    asset = public_asset(obj, "Litz-" + tag[1:] + ".apk", 300 << 20, legacy=True)
    row = {k: asset[k] for k in ("name", "size", "browser_download_url", "digest")}
    if type(asset.get("id")) is int and asset["id"] > 0:
        row["id"] = asset["id"]
    result = {"tag_name": tag, "assets": [row]}
    if preview:
        result.update(draft=False, prerelease=True)
    return result


@contextmanager
def _locked(directory):
    # CLI imports can run in separate processes. Never lock a file replaced by the commit.
    directory.mkdir(exist_ok=True, mode=0o700)
    fd = os.open(directory / ".refresh.lock", os.O_RDWR | os.O_CREAT, 0o600)
    try:
        if os.name == "nt":
            import msvcrt
            msvcrt.locking(fd, msvcrt.LK_LOCK, 1)
        else:
            import fcntl
            fcntl.flock(fd, fcntl.LOCK_EX)
        yield
    finally:
        os.close(fd)


def _unique(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Duplicate registration key")
    return result


def _registration(path, channel):
    # Only a missing record is empty. A malformed one must stop an import.
    try:
        mode = path.lstat().st_mode
    except FileNotFoundError:
        return None
    if not stat.S_ISREG(mode):
        raise ValueError("Invalid cache registration")
    with path.open("rb") as stream:
        raw = stream.read(8193)
    try:
        if len(raw) > 8192:
            raise ValueError()
        doc = json.loads(raw, object_pairs_hook=_unique)
        info = manifest(doc, preview=channel is not None)
        if doc != info or (channel and not info["tag_name"].endswith("-" + channel)):
            raise ValueError()
        return info
    except (AttributeError, IndexError, KeyError, TypeError, ValueError, RecursionError) as error:
        raise ValueError("Invalid cache registration") from error


def _number(info):
    parts = info["tag_name"][1:].split("-")[0].split(".")
    return tuple(map(int, parts + ["0"] * (3 - len(parts))))


def _check(info, highest):
    if not highest:
        return
    if _number(info) < _number(highest):
        raise ValueError("Refusing to roll back the update cache")
    if _number(info) == _number(highest):
        asset, previous = info["assets"][0], highest["assets"][0]
        if (asset["size"], asset["digest"]) != (previous["size"], previous["digest"]):
            raise ValueError("Different package for the same version")


def _slot(directory, channel):
    return directory / (f"preview-{channel}.json" if channel else "latest.json")


def _replace(path, data):
    with tempfile.TemporaryDirectory(dir=path.parent) as name:
        tmp = Path(name) / "record"
        tmp.write_bytes(data)
        os.replace(tmp, path)


def _records(slot, channel, *, migrate=False):
    active = _registration(slot, channel)
    history = slot.with_name("highest-" + slot.name)
    highest = _registration(history, channel)
    # Legacy caches have only the active record. Preserve it even if its APK is gone.
    if active and (not highest or _number(active) > _number(highest)):
        highest = active
        if migrate:
            _replace(history, json.dumps(highest).encode())
    elif active and _number(active) == _number(highest):
        _check(active, highest)
    return active, highest


def _available(directory, asset):
    apk = directory / (asset["digest"][7:] + ".apk")
    try:
        info = apk.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_size != asset["size"]:
            return False
        with apk.open("rb") as source:
            return "sha256:" + hashlib.file_digest(source, "sha256").hexdigest() == asset["digest"]
    except OSError:
        return False


def _generation_path(directory, preview):
    return directory / (".preview-generation" if preview else ".stable-generation")


def _begin(directory, preview):
    # Independent refreshes for /latest and the preview list. Even equal APKs may
    # have different asset IDs, and an old list must not undo a withdrawal.
    token = os.urandom(16)
    with _locked(directory):
        _replace(_generation_path(directory, preview), token)
    return token


def _require_current(directory, preview, token):
    with _generation_path(directory, preview).open("rb") as stream:
        if stream.read(17) != token:
            raise ValueError("Superseded cache refresh")


def store(root, value, source, *, preview=False, generation=None):
    info = manifest(value, preview=preview)
    channel = info["tag_name"].partition("-")[2] or None
    asset = info["assets"][0]
    directory = root / "updates"
    if generation is None:
        generation = _begin(directory, preview)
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
        # Re-read after the transfer. Another importer may have advanced this slot.
        with _locked(directory):
            slot = _slot(directory, channel)
            _, highest = _records(slot, channel)
            _check(info, highest)
            _require_current(directory, preview, generation)
            record = json.dumps(info).encode()
            os.replace(tmp / "package", directory / (digest.hexdigest() + ".apk"))
            _replace(slot.with_name("highest-" + slot.name), record)
            _replace(slot, record)
    return info["tag_name"]


def _read(root, channel=None, digest=None):
    if channel is not None and channel not in CHANNELS:
        return None
    try:
        directory = root / "updates"
        doc, highest = _records(_slot(directory, channel), channel)
        if not doc or doc != highest:
            return None
        asset = doc["assets"][0]
        if digest and asset["digest"] != "sha256:" + digest:
            return None
        return doc if _available(directory, asset) else None
    except (ValueError, OSError):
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
                  if (row := _read(root, key, digest))), None)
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
        if (req.host == "api.github.com" or target.scheme != "https" or target.fragment
                or target.netloc not in {"release-assets.githubusercontent.com", "objects.githubusercontent.com"}):
            raise ValueError("Unexpected download host")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def _refresh(http, root, release, *, generation, preview=False):
    info = manifest(release, preview=preview)
    published_packages(http, release)
    directory = root / "updates"
    channel = info["tag_name"].partition("-")[2] or None
    with _locked(directory):
        _require_current(directory, preview, generation)
        current, highest = _records(_slot(directory, channel), channel, migrate=True)
        _check(info, highest)
    asset = info["assets"][0]
    if info == current and _available(directory, asset):
        return
    with http.open(asset["browser_download_url"], timeout=45) as response:
        store(root, info, response, preview=preview, generation=generation)


def sync(root):
    generation = _begin(root / "updates", False)
    http = urllib.request.build_opener(OfficialOnly)
    with http.open(urllib.request.Request(LATEST, headers={"User-Agent": "Litz-release-sync"}), timeout=18) as response:
        raw = response.read((1 << 20) + 1)
        if len(raw) > 1 << 20:
            raise ValueError("Release metadata too large")
        release = json.loads(raw)
    _refresh(http, root, release, generation=generation)
    return release["tag_name"]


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
    directory = root / "updates"
    generation = _begin(directory, True)
    http = urllib.request.build_opener(OfficialOnly)
    request = urllib.request.Request(RELEASES + "?per_page=30", headers={"User-Agent": "Litz-preview-sync"})
    with http.open(request, timeout=18) as response:
        raw = response.read((2 << 20) + 1)
        if len(raw) > 2 << 20:
            raise ValueError("Preview list too large")
        rows = json.loads(raw)
        catalog = preview_catalog(rows)
    for channel, info in catalog.items():
        release, = [r for r in rows if isinstance(r, dict) and r.get("tag_name") == info["tag_name"]]
        _refresh(http, root, release, preview=True, generation=generation)
    # Withdraw stale listings only after a successful sync. Never delete unrelated files.
    with _locked(directory):
        _require_current(directory, True, generation)
        withdrawn = set(CHANNELS) - catalog.keys()
        for channel in withdrawn:
            _records(_slot(directory, channel), channel, migrate=True)
        for channel in withdrawn:
            _slot(directory, channel).unlink(missing_ok=True)
    return [row["tag_name"] for row in catalog.values()]


if __name__ == "__main__":
    if len(sys.argv) not in (2, 3) or sys.argv[2:] not in ([], ["--previews"]):
        sys.exit("usage: python update_cache.py <data-directory> [--previews]")
    print((sync_previews if len(sys.argv) == 3 else sync)(Path(sys.argv[1])))
