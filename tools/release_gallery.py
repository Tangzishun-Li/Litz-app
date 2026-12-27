"""Stage the Android release gallery from one verified GitHub Actions run."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import struct
import subprocess
import sys
import zipfile
import zlib

ROOT = Path(__file__).resolve().parents[1]
REPO = "Tangzishun-Li/Litz-app"
SHOTS = """home b5-playback-bar sunrise library settings devices widgets books book-sources book-subscriptions
traffic owned-nodes owned-editor owned-widget music-floating-handle lyrics-actions
music player lyrics queue catalog albums music-search karaoke music-manage music-interrupted music-versions
feeds rss-independent rss-stream rss-inline
rss-article-menu rss-privacy rss-inbox rss-reader rss-find rss-typography
rss-directory rss-source-options rss-reader-settings rss-sync rss-intervals rss-gestures""".split()
REPORTS = {
    "report-workspace": {
        **{f"gallery/{name}.png": f"{name}.png" for name in SHOTS},
        "custom-dock.png": "dock.png",
    },
    "report-reader": {
        "reader-gallery/reader-serial-controls.png": "reader-serial-controls.png",
        "reader-gallery/page-preview.png": "reading-layout.png",
        "reader-gallery/music.png": "reading-music.png",
        "reader-gallery/tools.png": "reading-tools.png",
    },
    "report-music17": {
        "cloud-fixtures/collections.png": "cloud-lists.png",
        "cloud-fixtures/songs.png": "cloud-songs.png",
        "cloud-fixtures/follow.png": "cloud-follow.png",
        "cloud-fixtures/pc-actions.png": "pc-actions.png",
        "reader-gallery/page-keys-layout.png": "page-keys-layout.png",
        "reader-gallery/page-keys-settings.png": "page-keys-settings.png",
    },
}


def api(path, **kwargs):
    return subprocess.run(["gh", "api", "--hostname", "github.com",
                           f"repos/{REPO}/actions/{path}"], check=True, **kwargs)


def reports(run_id, sha):
    path = f"runs/{run_id}"
    run = json.loads(api(path, capture_output=True).stdout)
    if (not re.fullmatch(r"[a-f0-9]{40}", sha) or run["head_sha"] != sha
            or run["head_repository"]["full_name"] != REPO
            or run["path"].split("@")[0] != ".github/workflows/verify.yml"
            or run["conclusion"] != "success"):
        raise SystemExit("Expected a successful Verify Litz run on the requested commit")
    items = json.loads(api(f"{path}/artifacts?per_page=100", capture_output=True).stdout)
    artifacts = {}
    for name in REPORTS:
        matches = [item for item in items["artifacts"] if item["name"] == name]
        if len(matches) != 1 or matches[0]["expired"]:
            raise SystemExit(f"Missing, expired or ambiguous report: {name}")
        artifacts[name] = matches[0]
    return artifacts


def check_png(name, data):
    if not data.startswith(b"\x89PNG\r\n\x1a\n"):
        raise SystemExit(f"Not PNG: {name}")
    pos = 8
    chunks = []
    while pos + 12 <= len(data):
        size, kind = struct.unpack_from(">I4s", data, pos)
        end = pos + 8 + size
        if (end + 4 > len(data) or kind in (b"eXIf", b"tEXt", b"zTXt", b"iTXt")
                or zlib.crc32(data[pos + 4:end]) != struct.unpack_from(">I", data, end)[0]):
            raise SystemExit(f"Invalid PNG or private metadata: {name}")
        chunks.append(kind)
        pos = end + 4
    if (pos != len(data) or chunks[:1] != [b"IHDR"] or chunks[-1:] != [b"IEND"]
            or b"IDAT" not in chunks):
        raise SystemExit(f"Incomplete image: {name}")


def gallery(archive, artifact, files):
    digest = hashlib.sha256()
    with archive.open("rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            digest.update(block)
        if (stream.tell() != artifact["size_in_bytes"]
                or f"sha256:{digest.hexdigest()}" != artifact["digest"]):
            raise SystemExit(f"Report checksum mismatch: {archive.name}")
        images = {}
        with zipfile.ZipFile(stream) as bundle:
            for source, name in files.items():
                if bundle.namelist().count(source) != 1 or bundle.getinfo(source).file_size > 16 << 20:
                    raise SystemExit(f"Missing, duplicate or oversized image: {source}")
                data = bundle.read(source)
                check_png(name, data)
                images[name] = data
    return images


def main():
    if sys.argv[1:2] in (["manifest"], ["select"]):
        import release_manifest
        command = release_manifest.main if sys.argv[1] == "manifest" else release_manifest.selection
        return command(sys.argv[2:])
    parser = argparse.ArgumentParser(description=__doc__, epilog="Release index: manifest --help or select --help")
    parser.add_argument("--run", type=int, required=True)
    parser.add_argument("--sha", required=True)
    parser.add_argument("--stage", type=Path, required=True, help="New directory outside the repository")
    parser.add_argument("--archives", type=Path, help="Reuse previously downloaded report-*.zip files")
    parser.add_argument("--apply", action="store_true", help="Copy the exact images reviewed in --stage")
    args = parser.parse_args()
    stage = args.stage.resolve()
    if stage.is_relative_to(ROOT):
        parser.error("Keep staging files outside the repository")
    artifacts = reports(args.run, args.sha)
    if not args.apply:
        stage.mkdir()
    archives = args.archives.resolve() if args.archives else stage
    images = {}
    for name, artifact in artifacts.items():
        archive = archives / f"{name}.zip"
        if not args.apply and not args.archives:
            with archive.open("xb") as output:
                api(f"artifacts/{artifact['id']}/zip", stdout=output)
        current = gallery(archive, artifact, REPORTS[name])
        if images.keys() & current.keys() or len(current) != len(REPORTS[name]):
            raise SystemExit(f"Duplicate screenshot destination in {name}")
        images.update(current)
    dest = ROOT / "docs" / "screens"
    if args.apply:
        for name, data in images.items():
            if (stage / name).read_bytes() != data or (dest / name).is_symlink():
                raise SystemExit(f"Review the original image: {name}")
    for name, data in images.items():
        target = (dest if args.apply else stage) / name
        target.write_bytes(data)
        print(hashlib.sha256(data).hexdigest(), name)


if __name__ == "__main__":
    main()
