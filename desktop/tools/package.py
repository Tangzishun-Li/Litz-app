"""Build and exercise the native preview on its target OS, without personal data."""
import argparse
import hashlib
import os
from pathlib import Path
import platform
import plistlib
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import time
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PROJECT = ROOT.parent
PAGES = "home library settings books music feeds interests blog devices ai nodes tools ledger sync music-wall music-playlist home search".split()
PLATFORMS = {
    "x86_64-pc-windows-msvc": "Windows-x64",
    "x86_64-pc-windows-gnu": "Windows-x64",
    "aarch64-apple-darwin": "macOS-arm64",
}


def require(test, message):
    if not test:
        raise RuntimeError(message)


def run(*argv, **kwargs):
    return subprocess.run(argv, cwd=ROOT, check=True, timeout=kwargs.pop("timeout", 120), **kwargs)


def capture(*argv):
    return run(*argv, stdout=subprocess.PIPE).stdout.decode("utf8").strip()


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify_exe(binary, mac):
    with binary.open("rb") as stream:
        if mac:
            require(struct.unpack("<II", stream.read(8)) == (0xFEEDFACF, 0x0100000C), "Not native arm64")
            require(os.access(binary, os.X_OK), "Lost bundle execute bit")
        else:
            require(stream.read(2) == b"MZ", "Not a Windows executable")
            stream.seek(60)
            stream.seek(struct.unpack("<I", stream.read(4))[0])
            require(stream.read(6) == b"PE\0\0\x64\x86", "Not native Windows x64")
            stream.seek(18, 1)
            require(stream.read(2) == b"\x0b\x02", "Expected PE32+")
            stream.seek(66, 1)
            require(stream.read(2) == b"\x02\0", "Expected a graphical Windows executable")


def smoke(binary, output, compact=False):
    output.mkdir(parents=True, exist_ok=False)
    env = {k: v for k, v in os.environ.items() if not k.startswith("LITZ_")}
    env["LITZ_PREVIEW_DIR"] = str(output)
    if compact:
        env["LITZ_PREVIEW_COMPACT"] = "1"
    start = time.monotonic()
    opts = {}
    if os.name == "nt":
        startup = subprocess.STARTUPINFO()
        startup.dwFlags |= subprocess.STARTF_USESHOWWINDOW
        startup.wShowWindow = subprocess.SW_HIDE
        opts["startupinfo"] = startup
    subprocess.run([binary, "--smoke"], env=env, cwd=binary.parent, timeout=70, check=True, **opts)
    paths = sorted(output.glob("*.png"))
    require([path.name for path in paths] == [f"{i:02d}-{p}.png" for i, p in enumerate(PAGES)],
            "Incomplete native navigation")
    for path in paths:
        with path.open("rb") as stream:
            header = stream.read(24)
        require(header[:8] == b"\x89PNG\r\n\x1a\n", "Invalid capture")
        w, h = struct.unpack(">II", header[16:])
        require(w >= 620 and h >= 420 and path.stat().st_size > 8000, "Unexpected window content")
    require(len({digest(p) for p in paths}) >= len(PAGES) - 1, "Navigation did not update")
    print(f"{output.name}: {len(paths)} packaged window captures in {time.monotonic()-start:.2f}s")


def apple_bundle(tmp, stage, executable, version):
    package = stage / "Litz Desktop.app"
    bundle = package / "Contents"
    resources = bundle / "Resources"
    resources.mkdir(parents=True)
    (bundle / "MacOS").mkdir()
    shutil.copy2(executable, bundle / "MacOS" / "Litz")
    plist = {
        "CFBundleDisplayName": "Litz Desktop", "CFBundleName": "Litz Desktop",
        "CFBundleIdentifier": "site.litzs.desktop.preview",
        "CFBundleExecutable": "Litz", "CFBundleIconFile": "Litz.icns",
        "CFBundleInfoDictionaryVersion": "6.0", "CFBundlePackageType": "APPL",
        "CFBundleShortVersionString": version.split("-")[0], "CFBundleVersion": version.rsplit(".", 1)[1],
        "LSMinimumSystemVersion": "14.0", "NSHighResolutionCapable": True,
        "NSPrincipalClass": "NSApplication",
        "NSLocalNetworkUsageDescription": "经你确认后与局域网设备互传文件，连接自己的媒体库和电脑。",
    }
    (bundle / "Info.plist").write_bytes(plistlib.dumps(plist))
    iconset = tmp / "Litz.iconset"
    iconset.mkdir()
    run("xcrun", "swiftc", "-parse-as-library", PROJECT / "macos/Tools/Icon.swift", "-o", tmp / "icon")
    run(tmp / "icon", PROJECT / "docs/brand/Litz.png", iconset)
    run("xcrun", "iconutil", "-c", "icns", iconset, "-o", resources / "Litz.icns")
    return resources


def build(dist, target):
    require(sys.version_info >= (3, 11), "Use Python 3.11 or newer")
    host = capture("rustc", "-vV").split("host: ")[1].splitlines()[0].strip()
    require(host == target, "Use a native toolchain")
    mac = target.startswith("aarch64-")
    require(platform.system() == ("Darwin" if mac else "Windows"), "OS mismatch")
    require(not dist.exists() or not any(dist.iterdir()), "Use an empty output folder")
    dist.mkdir(parents=True, exist_ok=True)
    version = re.search(r'^version = "([^"]+)"', (ROOT / "Cargo.toml").read_text("utf8"), re.M)[1]
    require(re.fullmatch(r"\d+\.\d+\.\d+-preview\.[1-9]\d{0,3}", version), "Invalid preview version")
    revision = capture("git", "rev-parse", "HEAD")
    require(re.fullmatch("[0-9a-f]{40}", revision), "Missing revision")
    binary = Path(os.environ.get("CARGO_TARGET_DIR", ROOT / "target")) / "release" / (
        "litz-desktop" if mac else "litz-desktop.exe")
    if not binary.is_absolute():
        binary = ROOT / binary
    verify_exe(binary, mac)
    archive = dist / f"Litz-Desktop-{version}-{PLATFORMS[target]}.zip"
    with tempfile.TemporaryDirectory(prefix="litz-stage-") as scratch:
        tmp = Path(scratch)
        stage = tmp / "Litz Desktop"
        stage.mkdir()
        if mac:
            resources = apple_bundle(tmp, stage, binary, version)
        else:
            shutil.copy2(binary, stage / "Litz.exe")
            resources = stage
        shutil.copy2(PROJECT / "LICENSE", resources / "LICENSE.txt")
        shutil.copy2(PROJECT / "app/src/main/assets/licenses/LXGWWenKai-OFL.txt", resources)
        run(sys.executable, "-B", "tools/notices.py", "--target", target,
            "--output", resources / "THIRD-PARTY-NOTICES.txt", timeout=240)
        require((resources / "THIRD-PARTY-NOTICES.txt").stat().st_size > 10000, "Missing license data")
        (resources / "SourceRevision.txt").write_text(revision + "\n", encoding="ascii")
        manual = (ROOT / "START.md").read_text("utf8").replace("{revision}", revision)
        (stage / "START.txt").write_text(manual, encoding="utf-8-sig")
        if mac:
            bundle = stage / "Litz Desktop.app"
            run("codesign", "--force", "--sign", "-", "--timestamp=none", bundle)
            run("codesign", "--verify", "--deep", "--strict", bundle)
            run("ditto", "-c", "-k", "--norsrc", "--keepParent", stage, archive)
        else:
            with zipfile.ZipFile(archive, "x", zipfile.ZIP_DEFLATED, compresslevel=7) as z:
                for path in sorted(stage.iterdir()):
                    require(path.is_file() and not path.is_symlink(), "Unplanned archive entry")
                    z.write(path, path.relative_to(tmp).as_posix())
        extracted = tmp / "unpacked"
        with zipfile.ZipFile(archive) as z:
            require(z.testzip() is None, "Damaged ZIP")
            require(all(n.startswith("Litz Desktop/") and ".." not in n.split("/") for n in z.namelist()),
                    "Unexpected ZIP root")
            if not mac:
                z.extractall(extracted)
        if mac:
            run("ditto", "-x", "-k", archive, extracted)
            app = extracted / "Litz Desktop/Litz Desktop.app"
            run("codesign", "--verify", "--deep", "--strict", app)
            info = plistlib.loads((app / "Contents/Info.plist").read_bytes())
            require(info["CFBundleShortVersionString"] + "-preview." + info["CFBundleVersion"] == version,
                    "Unexpected Mac preview version")
            packaged = app / "Contents/MacOS/Litz"
            require((app / "Contents/Resources/Litz.icns").stat().st_size > 0, "Missing app icon")
        else:
            packaged = extracted / "Litz Desktop/Litz.exe"
            require(digest(packaged) == digest(binary), "Windows package changed")
        for path in (p for p in stage.rglob("*") if p.is_file()):
            require(digest(path) == digest(extracted / path.relative_to(tmp)), "Packaging mismatch")
        verify_exe(packaged, mac)
        smoke(packaged, dist / "previews/regular")
        smoke(packaged, dist / "previews/compact", compact=True)
    (dist / "commit.txt").write_bytes((revision + "\n").encode("ascii"))
    (dist / "SHA256SUMS").write_bytes(f"{digest(archive)}  {archive.name}\n".encode("ascii"))
    print(archive.name, archive.stat().st_size, digest(archive))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", choices=tuple(PLATFORMS), required=True)
    parser.add_argument("--dist", type=Path, default=ROOT / "dist")
    args = parser.parse_args()
    build(args.dist.resolve(), args.target)
