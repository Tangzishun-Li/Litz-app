"""Offline checks shared by contributors and Verify Litz. Does not build Android."""
import ast
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
from xml.etree import ElementTree

import release_history as releases

ROOT = Path(__file__).resolve().parents[2]


def paths():
    raw = subprocess.check_output(["git", "ls-files", "-z"])
    return [Path(p.decode("utf-8")) for p in raw.split(b"\0") if p]


def gradle(source):
    name, = re.findall(r'versionName\s*=\s*if\s*\(migrationFile == null\)\s*"([^"]+)"', source)
    code, = re.findall(r'versionCode\s*=\s*if\s*\(migrationFile == null\)\s*(\d+)', source)
    releases.version_row(name, code)
    return name, code


def bash_program():
    if os.name == "nt":
        # Use only Git's bundled shell, never launch a WSL distro for syntax checks.
        git = Path(shutil.which("git")).resolve()
        return next((p for p in (git.parents[1] / "bin/bash.exe", git.parents[1] / "usr/bin/bash.exe")
                     if p.is_file()), None)
    return shutil.which("bash")


def brand_assets():
    """Keep the finalized orange-cat brand resources and their alpha contract."""
    expected = {
        "docs/brand/Litz.png": (1254, 1254, 6),
        "docs/brand/adaptive.png": (1000, 435, None),
        "macos/Resources/Litz.png": (1254, 1254, 6),
        "app/src/main/res/drawable-nodpi/litz_mark.png": (768, 768, 6),
        "app/src/main/res/drawable-nodpi/ic_launcher_foreground.png": (432, 432, 6),
    }
    for relative, (width, height, color_type) in expected.items():
        path = ROOT / relative
        if not path.is_file():
            raise SystemExit(f"Missing brand asset {relative}")
        data = path.read_bytes()
        if data[:8] != b"\x89PNG\r\n\x1a\n":
            raise SystemExit(f"Invalid PNG signature in {relative}")
        actual = struct.unpack(">II", data[16:24])
        if actual != (width, height):
            raise SystemExit(f"Unexpected PNG size in {relative}: {actual}")
        if color_type is not None and data[25] != color_type:
            raise SystemExit(f"{relative} must keep RGBA transparency")
    if (ROOT / "docs/brand/Litz.png").read_bytes() != (ROOT / "macos/Resources/Litz.png").read_bytes():
        raise SystemExit("macOS shared orange-cat source differs from docs/brand/Litz.png")
    for removed in (
        "docs/brand/Litz.svg",
        "app/src/main/res/drawable/ic_launcher_foreground.xml",
        "app/src/main/res/drawable/litz_mark.xml",
        "app/src/main/res/drawable-v31/litz_flight.xml",
        "macos/Resources/Swallow.png",
    ):
        if (ROOT / removed).exists():
            raise SystemExit(f"Legacy paper-bird brand asset still present: {removed}")
    if "alt=\"Litz 橘猫图标\"" not in (ROOT / "README.md").read_text(encoding="utf-8"):
        raise SystemExit("README brand alt text must identify the orange cat")
    if "#FCF5EF" not in (ROOT / "app/src/main/res/drawable/ic_launcher_background.xml").read_text(encoding="utf-8"):
        raise SystemExit("Adaptive icon background must match the master cream plate")
    for mono in ("app/src/main/res/drawable/ic_launcher_mono.xml", "app/src/main/res/drawable/ic_litz_notification.xml"):
        text = (ROOT / mono).read_text(encoding="utf-8")
        if "<vector" not in text or "android:pathData=\"M" not in text:
            raise SystemExit(f"Missing monochrome cat vector path in {mono}")


def check_sources(files):
    bash = bash_program()
    for path in files:
        if not path.exists():
            raise SystemExit(f"{path} missing locally. Stage your deletions or restore the file.")
        if path.suffix in {".kt", ".kts", ".xml", ".sh", ".yml", ".html"} and not path.read_bytes().strip():
            raise SystemExit(f"{path} is empty. Check the working tree before pushing.")
        if path.suffix == ".xml" and "app" in path.parts:
            try:
                ElementTree.parse(path)
            except ElementTree.ParseError as exc:
                raise SystemExit(f"Invalid Android XML in {path}: {exc}") from exc
        if path.suffix == ".py":
            ast.parse(path.read_bytes(), filename=str(path))
        if path.suffix == ".sh" and bash:
            subprocess.run([bash, "-n", path.as_posix()], check=True)
        if path.suffix in {".kt", ".kts", ".py", ".sh", ".xml", ".yml", ".html", ".md"}:
            data = path.read_bytes()
            if b"\0" in data or re.search(rb"^(?:<<<<<<< |=======$|>>>>>>> )", data.replace(b"\r\n", b"\n"), re.M):
                raise SystemExit(f"Check {path} for zero bytes or unresolved conflicts")
    if not bash:
        print("Bash unavailable. Shell syntax still runs on the hosted runner.")


def main():
    os.chdir(ROOT)
    for args in ([], ["--cached"]):
        subprocess.run(["git", "-c", "core.safecrlf=false", "diff", "--check", *args], check=True)
    if subprocess.check_output(["git", "ls-files", "-u"]):
        raise SystemExit("Resolve unmerged files first")
    releases.check_history()
    name, code = gradle(Path("app/build.gradle.kts").read_text(encoding="utf-8"))
    print(f"Litz {name} ({code}) verified against the signed upgrade history", flush=True)
    brand_assets()
    check_sources(paths())
    for script in ("check-docs.py", "test-plan.py", "test_release_history.py", "test_docker_ci.py",
                   "test_android_focus.py"):
        subprocess.run([sys.executable, "-B", str(Path(__file__).with_name(script))], check=True)
    for test in ("tools/test_release_gallery.py", "tools/test_release_manifest.py", "selfhost/test_update_cache.py"):
        subprocess.run([sys.executable, "-B", test], check=True)
    for suite in ("test_ci.py", "test_verified_merge.py", "test_desktop_plan.py", "test_route.py"):
        subprocess.run([sys.executable, "-B", "tools/devcheck/" + suite], check=True)
    print("Preflight done. GitHub runs the applicable hosted checks.")


if __name__ == "__main__":
    main()
