"""Collect only expected synthetic, full-size PNGs from a fresh Android preview."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import sys
import time
import zlib

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from release_gallery import check_png

SCENES = {
    "workspace": ("gallery", "home home-following home-reminders devices settings feeds books"),
    "music": ("gallery", "music music-welcome music-manage b5-playback-bar music-narrow catalog music-search player"),
    "reader": ("reader-gallery", "back-controls-start page-settings page-preview"),
}
SUITES = {"preview-" + name: (name,) for name in SCENES}
SUITES["preview-all"] = tuple(SCENES)
# Keep the additional fixture paths independent of the standard gallery.
SCENES["details"] = ("gallery", "library b5-rss-list discovery refresh-plan ops-overview ops-backup widgets-live music-favorites music-details music-candidates")
SUITES["preview-details"] = ("details",)
SCENES["hosts"] = ("gallery", "ops-overview")
SUITES["preview-hosts"] = ("hosts",)


def files(suite, folder=None):
    if suite not in SUITES:
        raise ValueError("Unknown preview selection")
    selected = {}
    for scene in SUITES[suite]:
        source, names = SCENES[scene]
        if folder is None or folder == source:
            selected.update({name + ".png": scene for name in names.split()})
    if not selected:
        raise ValueError("No frames expected in this folder")
    return selected


def screen(path):
    if path.is_symlink() or not path.is_file() or path.stat().st_size > 16 << 20:
        raise ValueError("Invalid frame: " + path.name)
    data = path.read_bytes()
    check_png(path.name, data)  # Includes integrity, framing and private metadata checks.
    width, height, depth, rgb, compression, filtering, interlace = struct.unpack(">IIBBBBB", data[16:29])
    if (width, height, depth) != (864, 1840, 8) or rgb not in (2, 6) or compression or filtering or interlace:
        raise ValueError("Unexpected emulator frame: " + path.name)
    compressed = bytearray()
    pos = 8
    while pos < len(data):
        size, kind = struct.unpack_from(">I4s", data, pos)
        if kind == b"IDAT":
            compressed.extend(data[pos + 8:pos + 8 + size])
        pos += size + 12
    stride = 1 + width * (3 if rgb == 2 else 4)
    decoder = zlib.decompressobj()
    rows = decoder.decompress(compressed, height * stride + 1)
    if (not decoder.eof or decoder.unused_data or len(rows) != height * stride
            or max(rows[::stride]) > 4 or len(data) < 16_384):
        raise ValueError("Empty or damaged screen: " + path.name)
    return data


def publish(frames, dest, env, first):
    suite = env["SUITE"]
    expected = files(suite)
    sha = env["GITHUB_SHA"]
    start = int(env["PREVIEW_START"])
    if (not re.fullmatch("[0-9a-f]{40}", sha) or not 0 < start <= first <= time.time()
            or {p.name for p in frames.iterdir()} != set(expected)):
        raise ValueError("Invalid provenance or preview frame set")
    images = []
    seen = set()
    dest.mkdir(exist_ok=False)
    for name, scene in expected.items():
        data = screen(frames / name)
        digest = hashlib.sha256(data).hexdigest()
        if digest in seen:
            raise ValueError("Repeated frame: " + name)
        seen.add(digest)
        (dest / name).write_bytes(data)
        images.append({"file": name, "scene": scene, "sha256": digest, "bytes": len(data)})
    ready = int(time.time())
    result = {
        "schema": 1, "purpose": "development-preview", "suite": suite, "sha": sha,
        "run_id": int(env["GITHUB_RUN_ID"]), "run_attempt": int(env["GITHUB_RUN_ATTEMPT"]),
        "emulator": {"api": 35, "width": 864, "height": 1840, "density_dpi": 320},
        "started_at_epoch": start, "first_transfer_seconds": first - start,
        "ready_seconds": ready - start, "images": images,
    }
    (dest / "manifest.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    listing = commands.add_parser("files")
    listing.add_argument("suite", choices=SUITES)
    listing.add_argument("folder", choices=["gallery", "reader-gallery"])
    package = commands.add_parser("publish")
    package.add_argument("frames", type=Path)
    package.add_argument("first", type=int)
    args = parser.parse_args()
    if args.command == "files":
        print(" ".join(files(args.suite, args.folder)))
        return
    result = publish(args.frames, Path("out/android-preview"), os.environ, args.first)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as out:
        print(f"## {result['suite']} · Android 15 合成场景\n", file=out)
        print(f"提交 `{result['sha']}` · {len(result['images'])} 张原图 · 864 × 1840\n", file=out)
        print(f"任务首步到首张传入构建机 {result['first_transfer_seconds']} 秒，"
              f"到全部校验完毕 {result['ready_seconds']} 秒。未计排队和附件上传时间。\n", file=out)
        print("本次仅供开发预览。正式验收仍需 Verify Litz。", file=out)


if __name__ == "__main__":
    main()
