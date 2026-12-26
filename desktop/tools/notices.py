#!/usr/bin/env python3
"""Build a target-specific offline attribution archive from the locked crates.

Requires Python 3.11+, Cargo and its crates.io cache. See docs/open-source.md.
The only subprocess is cargo metadata. No crates are built or extracted.
"""

import argparse
from hashlib import sha256
import json
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import tarfile
import tempfile
import tomllib
from urllib.parse import quote, urlsplit


TARGETS = ("x86_64-pc-windows-msvc", "x86_64-pc-windows-gnu", "aarch64-apple-darwin")
REGISTRY = "registry+https://github.com/rust-lang/crates.io-index"
TEXTS = Path(__file__).resolve().parents[1] / "licenses"
STANDARDS = ("Apache-2.0", "BSL-1.0", "CC0-1.0", "MIT", "MPL-2.0", "Zlib")
DOC_NAME = re.compile(
    r"(?:^|[_-])(?:licen[cs]es?|copying|copyright|notices?|unlicense|"
    r"ofl|ufl|attributions?|patents|authors|third[-_]party)(?:$|[._-])", re.I
)
# The fonts' own name records / bundled notices supply these credits.
FONTS = {
    "fonts/emoji-icon-font.ttf": ("fonts/emoji-icon-font-mit-license.txt",
                                  "emoji-icon-font - Copyright (c) 2014 John Slegers"),
    "fonts/Hack-Regular.ttf": ("fonts/Hack-Regular.txt",
                               "Hack - Source Foundry Authors, Bitstream Vera and DejaVu"),
    "fonts/NotoEmoji-Regular.ttf": ("fonts/OFL.txt",
                                    "Noto Emoji - Copyright 2013 Google Inc. All Rights Reserved."),
    "fonts/Ubuntu-Light.ttf": ("fonts/UFL.txt",
                               "Ubuntu Light - Copyright 2011 Canonical Ltd."),
}
# AND-licensed assets require their own notices in addition to ordinary terms.
REQUIRED = {
    "encoding_rs": {"COPYRIGHT", "LICENSE-WHATWG"},
    "ring": {"LICENSE-other-bits", "LICENSE-BoringSSL", "third_party/fiat/LICENSE",
             "src/polyfill/once_cell/LICENSE-MIT", "src/polyfill/once_cell/LICENSE-APACHE"},
    "dpi": {"LICENSE-LIBM-MIT"},
    "unicode-ident": {"LICENSE-UNICODE"},
    "webpki-roots": {"LICENSE"},
    "epaint_default_fonts": {x[0] for x in FONTS.values()},
}
# Additional grants are embedded in source comments rather than LICENSE files.
EMBEDDED = {
    "cursor-icon", "encoding_rs", "futures-channel", "memoffset", "minimal-lexical",
    "moxcms", "num-bigint", "pxfm", "ring", "rustls-webpki", "symphonia-codec-pcm",
    "untrusted", "winit",
}
COMMENT = re.compile(rb"^//[^\n]*(?:\n//[^\n]*)*|^/\*.*?\*/", re.M | re.S)
GRANT = re.compile(rb"Permission (?:to copy,|is hereby|to use, copy)|"
                   rb"Redistribution and use|SUN SOURCE CODE IS PROVIDED", re.I)
COPYRIGHT = re.compile(
    rb"^[ \t]*(?://[/!]?|/\*+|\*|#|;)[ \t]*(copyright[ \t]+[^\n\r]{3,350})$",
    re.I | re.M,
)


class NoticeError(Exception):
    """Fail the packaging step rather than emit an incomplete document."""


def require(test, message):
    if not test:
        raise NoticeError(message)


def metadata(target):
    result = subprocess.run(
        ["cargo", "metadata", "--locked", "--offline", "--format-version", "1",
         "--filter-platform", target, "--manifest-path", "Cargo.toml"],
        check=True, stdout=subprocess.PIPE,
    )
    return json.loads(result.stdout)


def inventory(meta, lock):
    packages = {p["id"]: p for p in meta["packages"]}
    nodes = {n["id"]: n for n in meta["resolve"]["nodes"]}
    root_id = meta["resolve"]["root"]
    root = packages[root_id]
    require(root["name"] == "litz-desktop" and root["source"] is None,
            "Run from the Litz desktop directory")
    versions = {
        (p["name"], p["version"], p.get("source")): p.get("checksum")
        for p in lock["package"]
    }
    require((root["name"], root["version"], None) in versions, "Stale root package")
    direct = {edge["pkg"]: sorted({kind["kind"] or "normal" for kind in edge["dep_kinds"]})
              for edge in nodes[root_id]["deps"]}
    rows = []
    for key in nodes:
        if key == root_id:
            continue
        p = packages[key]
        name, version, source = p["name"], p["version"], p["source"]
        require(source == REGISTRY, f"Review non-registry dependency {name}")
        checksum = versions.get((name, version, source))
        require(checksum and re.fullmatch("[a-f0-9]{64}", checksum),
                f"Missing lockfile checksum for {name} {version}")
        role = "direct " + "/".join(direct[key]) if key in direct else "transitive"
        rows.append((p, checksum, role, sorted(nodes[key]["features"])))
    return root, sorted(rows, key=lambda x: (x[0]["name"], x[0]["version"]))


def normalize(data):
    return data.decode("utf-8-sig").replace("\r\n", "\n").replace("\r", "\n").rstrip("\n")


def is_document(path):
    f = PurePosixPath(path)
    return (f.name == "Hack-Regular.txt" or
            (DOC_NAME.search(f.name) and f.suffix.lower() not in
             {".rs", ".java", ".py", ".c", ".h", ".a", ".cpp", ".js", ".sh"}))


def khronos(text):
    """Notices in the XML registries used by the GL binding generator."""
    for line in re.findall(r"<!--(.*?)-->|<comment>(.*?)</comment>", text, re.S):
        body = (line[0] or line[1]).strip()
        if "copyright" in body.lower() and "permission" in body.lower():
            yield body


def read_archive(package, checksum):
    name, version = package["name"], package["version"]
    tag = f"{name}-{version}"
    src = Path(package["manifest_path"]).parent
    # Cargo stores registry/src/<index>/<crate>/ next to registry/cache/<index>/.
    require(src.name == tag and src.parents[1].name == "src", f"Unsupported cache for {tag}")
    archive = src.parents[2] / "cache" / src.parent.name / f"{tag}.crate"
    require(archive.is_file(), f"Missing cached archive {tag}. Run cargo fetch --locked first.")
    docs, credits, fonts = {}, set(), {}
    inline = {}
    stamp = None
    packaged = None
    with archive.open("rb") as file:
        digest = sha256()
        while chunk := file.read(1024 * 1024):
            digest.update(chunk)
        require(digest.hexdigest() == checksum, f"Checksum mismatch for {tag}")
        file.seek(0)
        with tarfile.open(fileobj=file, mode="r:gz") as tar:
            for item in tar:
                prefix, sep, path = item.name.partition("/")
                require(prefix == tag and sep and ".." not in PurePosixPath(path).parts,
                        f"Unexpected archive member in {tag}")
                if not item.isfile():
                    continue
                doc = is_document(path) or path == package["license_file"]
                source = path.endswith((".rs", ".c", ".h", ".cpp", ".S", ".asm", ".pl"))
                registry = name == "khronos_api" and path.endswith(".xml")
                font = name == "epaint_default_fonts" and path.lower().endswith((".ttf", ".otf"))
                if not (doc or source or registry or font or path in ("Cargo.toml", ".cargo_vcs_info.json")):
                    continue
                stream = tar.extractfile(item)
                if path == "Cargo.toml":
                    packaged = tomllib.loads(normalize(stream.read()))["package"]
                elif path == ".cargo_vcs_info.json":
                    vcs = json.load(stream).get("git", {})
                    if not vcs.get("dirty") and re.fullmatch("[a-f0-9]{40}", vcs.get("sha1", "")):
                        stamp = vcs["sha1"]
                elif doc:
                    text = normalize(stream.read())
                    require(text.strip() and "\0" not in text, f"Empty or binary notice in {tag}")
                    # A few published tarballs contain path-only workspace stubs.
                    if not re.fullmatch(r"(?:\.\./)+[\w./-]+", text.strip()):
                        docs[path] = text
                elif font:
                    fonts[path] = sha256(stream.read()).hexdigest()
                elif registry:
                    for i, notice in enumerate(khronos(normalize(stream.read()))):
                        docs[f"{path} (registry notice {i + 1})"] = notice
                elif source:
                    if name in EMBEDDED:
                        data = stream.read().replace(b"\r", b"")
                        header = data[:4096]
                        if GRANT.search(data):
                            for block in COMMENT.findall(data):
                                if GRANT.search(block):
                                    inline.setdefault(normalize(block), path)
                    else:
                        header = stream.read(4096).replace(b"\r", b"")
                    for line in COPYRIGHT.findall(header):
                        credit = line.decode("utf-8", "replace").removesuffix("*/").strip()
                        if re.search(r"[\d©]|\(c\)", credit, re.I):
                            credits.add(credit)
    if name in ("symphonia-codec-pcm", "cursor-icon", "winit"):
        require(inline, f"Expected source grant missing from {tag}")
    for i, (notice, path) in enumerate(inline.items()):
        docs[f"{path} (source notice {i + 1})"] = notice
    require(packaged and packaged["name"] == name and packaged["version"] == version
            and packaged.get("license") == package["license"], f"Manifest mismatch for {tag}")
    require(REQUIRED.get(name, set()) <= docs.keys(), f"Missing additional notices for {tag}")
    if name == "epaint_default_fonts":
        require(fonts.keys() == FONTS.keys(), "Review changed egui font assets")
    return packaged, docs, sorted(credits), fonts, stamp


def clean_link(link):
    if link:
        u = urlsplit(link)
        if u.scheme in ("http", "https") and u.hostname and not (u.username or u.password or u.query):
            return link
    return ""


def standards_for(expression, documents, tag):
    require(expression, f"Review missing license expression for {tag}")
    ids = set(re.findall(r"[\w.+-]+", expression)) - {"OR", "AND", "WITH"}
    for license_id, heading in (
        ("Unicode-3.0", "UNICODE LICENSE V3"),
        ("CDLA-Permissive-2.0", "Community Data License Agreement - Permissive - Version 2.0"),
    ):
        if license_id in ids:
            require(any(heading in text for text in documents.values()),
                    f"Missing {license_id} notice for {tag}")
    standard = sorted(ids.intersection(STANDARDS))
    # Missing license files must never be silently treated as a generic MIT grant.
    complete = any(len(text) > 300 and "/" not in path and is_document(path)
                   for path, text in documents.items())
    covered = set(standard)
    if tag.startswith("epaint_default_fonts-"):
        covered.update(("Ubuntu-font-1.0", "OFL-1.1"))
    require(complete or ids <= covered, f"Review missing terms for {tag}: {expression}")
    return standard, not complete


def generate(target, meta, lock, root=TEXTS):
    app, rows = inventory(meta, lock)
    terms = {s: normalize((root / f"{s}.txt").read_bytes()) for s in STANDARDS}
    require(all(len(t) > 500 for t in terms.values()), "Incomplete standard terms")
    texts = {}

    def ref(text):
        return texts.setdefault(text, f"T{len(texts) + 1:04d}")

    lines = [
        f"Litz Desktop {app['version']} | THIRD-PARTY NOTICES",
        f"Target: {target}",
        f"Locked external packages: {len(rows)}",
        "This inventory covers Cargo's target-filtered resolution, including build tools.",
        "It can include optional components not linked into the executable.",
        "Each T-number points to the full text in the appendix. Identical texts share an ID.",
        "Original package notices and source credits are retained where supplied.",
        "Standard terms supplement declared licenses, including crates without a license file.",
        "Alternative licenses in a declaration remain alternatives. Additional terms also apply.",
        "",
        "Source access",
        "Litz: https://github.com/Tangzishun-Li/Litz-app (use the source archive for this release).",
        "The release includes the application license and the separate LXGW WenKai OFL notice.",
        "LXGW WenKai Regular v1.530: https://github.com/lxgw/LxgwWenKai/releases/tag/v1.530",
        "Download each dependency's exact source archive using its Source link below.",
        "Verify SHA-256 before unpacking the .crate file as gzip-compressed tar.",
        "The archive is authoritative, even where an upstream repository has moved.",
        "MPL-2.0 source availability: this includes Symphonia's codecs, containers and metadata,",
        "and all other entries marked MPL-2.0. The corresponding crate sources are unmodified.",
        "Audio playback uses rodio with CPAL and Symphonia. Enabled features appear below.",
        "",
        "PACKAGE INDEX",
    ]
    fallback = 0
    for p, checksum, role, features in rows:
        name, version = p["name"], p["version"]
        tag = f"{name}-{version}"
        info, docs, credits, fonts, stamp = read_archive(p, checksum)
        standards, missing = standards_for(p["license"], docs, tag)
        fallback += int(missing)
        lines.extend([
            "", f"[{name} {version}]  {role}", f"Declared license: {p['license']}",
            f"Source: https://crates.io/api/v1/crates/{quote(name)}/{quote(version)}/download",
            f"SHA-256: {checksum}",
        ])
        if repo := clean_link(info.get("repository")):
            lines.append(f"Upstream: {repo}")
        if stamp:
            lines.append(f"Packaged VCS revision: {stamp}")
        authors = [re.sub(r"\s*<[^>]+@[^>]+>", "", a).strip()
                   for a in info.get("authors", [])]
        authors = [a for a in authors if a]
        if authors:
            lines.append("Authors (package manifest): " + " | ".join(authors))
        elif name.startswith("objc2-"):
            lines.append("Project attribution: objc2 (Mads Marquart and contributors)")
        if features and name in ("rodio", "symphonia", "cpal", "wgpu", "eframe", "egui", "image"):
            lines.append("Cargo features: " + ", ".join(features))
        for path, checksum in sorted(fonts.items()):
            notice, title = FONTS[path]
            lines.append(f"Font: {title} | {path} | {ref(docs[notice])} | SHA-256: {checksum}")
        if credits:
            lines.extend("  " + c for c in credits)
        for path, text in sorted(docs.items()):
            lines.append(f"  {ref(text)}  {path}")
        if missing:
            lines.append("  No full top-level grant in this archive. See declared terms and credits.")
        for s in standards:
            lines.append(f"  {ref(terms[s])}  Standard text: {s}")
    foliate = normalize((TEXTS.parents[1] / "app/src/main/assets/licenses/Foliate-js-MIT.txt").read_bytes())
    require("Copyright (c) 2022 John Factotum" in foliate and "THE SOFTWARE IS PROVIDED" in foliate,
            "Missing foliate-js MIT terms")
    lines.extend([
        "", "[foliate-js] MIT | MOBI record and KF8 text reader adapted in Rust",
        "Source: https://github.com/johnfactotum/foliate-js/tree/78914aef4466eb960965702401634c2cb348e9b1",
        f"  {ref(foliate)}  Foliate-js-MIT.txt",
    ])
    lines.extend(["", "FULL LICENSE TEXTS AND NOTICES"])
    for body, key in texts.items():
        lines.extend(["", f"===== {key} =====", body])
    return "\n".join(lines) + "\n", len(rows), len(texts), fallback


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target", choices=TARGETS, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    manifest = Path("Cargo.toml")
    lock_path = Path("Cargo.lock")
    original = (manifest.read_bytes(), lock_path.read_bytes())
    lock = tomllib.loads(original[1].decode("utf-8"))
    result, count, texts, fallback = generate(args.target, metadata(args.target), lock)
    require(original == (manifest.read_bytes(), lock_path.read_bytes()), "Cargo inputs changed during collection")
    output = args.output
    require(output.resolve() not in (manifest.resolve(), lock_path.resolve()), "Refusing to replace Cargo inputs")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as directory:
        temp = Path(directory) / "notices.tmp"
        temp.write_bytes(result.encode("utf-8"))
        temp.replace(output)
    print(f"{args.target}: {count} locked packages, {texts} texts, {fallback} with supplemental grants")


if __name__ == "__main__":
    try:
        main()
    except (NoticeError, OSError, subprocess.CalledProcessError, ValueError, KeyError, tarfile.TarError) as e:
        sys.exit(f"Cannot produce notices: {e}")
