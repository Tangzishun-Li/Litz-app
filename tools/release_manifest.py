"""Create or check a Litz release index from the reviewed final files. Never upload or sign."""
import argparse
import hashlib
import json
from pathlib import Path
import plistlib
import struct
import sys
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "selfhost"))
import update_cache as release


def inspect_archive(path, platform, version):
    """Check the layout and native architecture without extracting or launching code."""
    with zipfile.ZipFile(path) as z:
        names = z.namelist()
        if (len(names) != len(set(names)) or sum(item.file_size for item in z.infolist()) > 1 << 30
                or any("\\" in n or n.startswith("/") or ".." in n.split("/") for n in names)
                or z.testzip() is not None):
            raise ValueError("Unexpected or damaged archive")
        if platform == "android":
            if not {"AndroidManifest.xml", "classes.dex"}.issubset(names):
                raise ValueError("Expected an APK")
            return
        root = "Litz Desktop/"
        if not all(n.startswith(root) for n in names):
            raise ValueError("Wrong desktop package")
        if platform == "windows":
            with z.open(root + "Litz.exe") as binary:
                header = binary.read(64)
                if len(header) != 64 or header[:2] != b"MZ":
                    raise ValueError("Expected a Windows binary")
                binary.seek(struct.unpack_from("<I", header, 60)[0])
                if binary.read(6) != b"PE\0\0\x64\x86":
                    raise ValueError("Expected Windows x64")
        else:
            app = root + "Litz Desktop.app/Contents/"
            with z.open(app + "MacOS/Litz") as binary:
                if binary.read(8) != struct.pack("<II", 0xFEEDFACF, 0x0100000C):
                    raise ValueError("Expected macOS arm64")
            info = plistlib.loads(z.read(app + "Info.plist"))
            if (not isinstance(info, dict) or info.get("CFBundleIdentifier") != "site.litzs.desktop.preview"
                    or info.get("LSMinimumSystemVersion") != "14.0"):
                raise ValueError("Unexpected macOS application")
            preview = release.DESKTOP.fullmatch(version)
            if (not preview or info.get("CFBundleShortVersionString") != preview[1]
                    or info.get("CFBundleVersion") != preview[2]):
                raise ValueError("Unexpected macOS preview version")


def build(stage, tag, android_code, desktop_version=None):
    if not (release.STABLE.fullmatch(tag) or release.PREVIEW.fullmatch(tag)):
        raise ValueError("Invalid release tag")
    entries = []
    for platform in release.TARGETS:
        if platform != "android" and desktop_version is None:
            continue
        version = tag[1:] if platform == "android" else desktop_version
        path = stage / release.package_name(tag, platform, version)
        if path.is_symlink() or not path.is_file() or not 1 <= path.stat().st_size <= 512 << 20:
            raise ValueError("Expected a regular release package")
        inspect_archive(path, platform, version)
        with path.open("rb") as f:
            digest = hashlib.file_digest(f, "sha256").hexdigest()
        entries.append(release.package_entry(tag, platform, version, android_code if platform == "android" else 0,
                                             path.stat().st_size, digest))
    return release.index_bytes(tag, entries)


def published(tag):
    if not (release.STABLE.fullmatch(tag) or release.PREVIEW.fullmatch(tag)):
        raise ValueError("Invalid release tag")
    http = urllib.request.build_opener(release.OfficialOnly)
    request = urllib.request.Request(release.RELEASES + "/tags/" + tag, headers={"User-Agent": "Litz-release-check"})
    with http.open(request, timeout=18) as response:
        raw = response.read((1 << 20) + 1)
    if len(raw) > 1 << 20:
        raise ValueError("Oversized release metadata")
    row = json.loads(raw)
    if row["tag_name"] != tag:
        raise ValueError("Wrong release")
    return release.published_packages(http, row)


def verify_published(tag, expected):
    packages = published(tag)
    if not packages or release.index_bytes(tag, packages) != expected:
        raise ValueError("Published index differs from reviewed artifacts")


def select(packages, platform, arch, current, *, os_major=None, code=None, previews=False):
    """Read-only publisher diagnostic for one verified public release; no package fetch."""
    if not packages:
        raise ValueError("No v1 index. Older Android clients can still check the signed APK.")
    package = next((p for p in packages if p["platform"] == platform), None)
    if not package or package["arch"] != arch:
        raise ValueError("Unsupported platform or architecture")
    if package["minOs"] and (os_major is None or os_major < package["minOs"]):
        raise ValueError("System version too old or unknown")
    if package["channel"] == "preview" and not previews:
        raise ValueError("Preview requires explicit selection")

    def train(name):
        parts = name.split("-")[0].split(".")
        return tuple(map(int, parts + ["0"] * (3 - len(parts))))

    target = package["version"]
    stable = release.STABLE.fullmatch("v" + current)
    if platform == "android":
        previous = release.PREVIEW.fullmatch("v" + current)
        if not (stable or previous) or type(code) is not int or code < 1:
            raise ValueError("Unknown Android client version or versionCode")
        upcoming = release.PREVIEW.fullmatch("v" + target)
        sibling = (previous and upcoming and "preview.1" not in (previous[1], upcoming[1])
                   and train(current) == train(target) and current != target)
        if sibling and code == package["versionCode"]:
            return package
        newer = (train(current) < train(target) or
                 train(current) == train(target) and previous and not upcoming)
        if not newer or code >= package["versionCode"]:
            raise ValueError("Not an Android upgrade")
    else:
        old = release.DESKTOP.fullmatch(current)
        if not (old or stable and current.count(".") == 2):
            raise ValueError("Unknown desktop client version")
        if (train(target), int(release.DESKTOP.fullmatch(target)[2])) <= (
                train(current), int(old[2]) if old else 100_000):
            raise ValueError("Not a desktop upgrade")
    return package


def selection(argv):
    parser = argparse.ArgumentParser(description="Check an update path against the public Litz release index")
    parser.add_argument("--tag", required=True)
    parser.add_argument("--platform", required=True, choices=tuple(release.TARGETS))
    parser.add_argument("--arch", required=True)
    parser.add_argument("--current", required=True)
    parser.add_argument("--os-major", type=int, help="Android API level or macOS major version")
    parser.add_argument("--code", type=int, help="Installed Android versionCode")
    parser.add_argument("--preview", action="store_true", help="Explicitly include preview packages")
    args = parser.parse_args(argv)
    try:
        item = select(published(args.tag), args.platform, args.arch, args.current,
                      os_major=args.os_major, code=args.code, previews=args.preview)
    except (ValueError, KeyError, TypeError, OSError) as error:
        parser.error(str(error) if type(error) is ValueError else "Could not verify published release")
    print(item["channel"], item["version"], item["size"], item["sha256"])
    print(release.DOWNLOAD + args.tag + "/" + item["name"])


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--stage", type=Path, required=True, help="Reviewed packages outside the repository")
    parser.add_argument("--tag", required=True)
    parser.add_argument("--android-code", type=int, required=True, help="Verified versionCode of the signed APK")
    parser.add_argument("--desktop-version", help="Exact preview version of both optional Rust desktop archives")
    parser.add_argument("--verify", action="store_true", help="Read the public GitHub release and compare with stage")
    args = parser.parse_args(argv)
    stage = args.stage.resolve()
    if stage.is_relative_to(ROOT):
        parser.error("Keep final packages outside the repository")
    raw = build(stage, args.tag, args.android_code, args.desktop_version)
    target = stage / release.INDEX
    if args.verify:
        if target.is_symlink() or target.read_bytes() != raw:
            parser.error("Staged index differs from the final packages")
        verify_published(args.tag, raw)
    else:
        with target.open("xb") as output:
            output.write(raw)
    print(hashlib.sha256(raw).hexdigest(), release.INDEX)
