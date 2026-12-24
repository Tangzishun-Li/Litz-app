"""Local development preflight. Never pushes, starts Gradle or launches CI."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import sys
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]
TOOLS = Path("tools/devcheck")


def check_asset(path):
    """Fast resource name + signature check, not a full image decoder."""
    if not re.fullmatch(r"[a-z0-9_]+(?:\.9)?\.[a-z0-9]+", path.name):
        raise ValueError("invalid Android resource name")
    if path.suffix == ".xml":
        ElementTree.parse(path)
        return
    with path.open("rb") as stream:
        header = stream.read(32)
        size = stream.seek(0, 2)
    if not size:
        raise ValueError("empty resource")
    if path.suffix == ".png":
        ok = (size >= 45 and header.startswith(b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR")
              and all(int.from_bytes(header[i:i+4], "big") for i in (16, 20)))
    elif path.suffix == ".webp":
        ok = (header.startswith(b"RIFF") and header[8:16] in
              (b"WEBPVP8 ", b"WEBPVP8L", b"WEBPVP8X")
              and int.from_bytes(header[4:8], "little") + 8 == size)
    elif path.suffix in (".jpg", ".jpeg"):
        ok = size > 32 and header.startswith(b"\xff\xd8\xff")
    else:
        return
    if not ok:
        raise ValueError("invalid image header")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default="origin/main", help="locally available base commit")
    args = parser.parse_args()

    def git(*cmd):
        return subprocess.check_output(["git", *cmd], cwd=ROOT)

    def script(path, *cmd):
        return [sys.executable, "-B", str(path), *cmd]

    base = git("rev-parse", "--verify", "--end-of-options", args.base + "^{commit}").decode().strip()
    head = git("rev-parse", "HEAD").decode().strip()
    print(f"Base {base} · HEAD {head} · includes working changes", flush=True)
    events = git("ls-files", "--cached", "--others", "--exclude-standard", "-z")
    files = [Path(raw.decode("utf8")) for raw in sorted(set(events.split(b"\0")) - {b""})]
    # Check links before the tracked-file checks read from the checkout.
    for path in files:
        file = ROOT / path
        if file.is_symlink() or not file.resolve().is_relative_to(ROOT):
            raise RuntimeError(f"Unsafe checkout path: {path}")
    subprocess.run(["git", "-c", "core.safecrlf=false", "diff", "--no-ext-diff", "--check", base],
                   cwd=ROOT, check=True)
    subprocess.run(script(".github/scripts/preflight.py"), cwd=ROOT, check=True)
    for path in files:
        if len(path.parts) >= 6 and path.parts[:2] == ("app", "src") and path.parts[3] == "res":
            try:
                file = ROOT / path
                if file.exists():
                    check_asset(file)
            except (ValueError, ElementTree.ParseError, OSError) as exc:
                print(f"{path}: {exc}", file=sys.stderr)
                return 1
    advisory = json.loads(subprocess.check_output(
        script(TOOLS / "route.py", "--base", base), cwd=ROOT))
    print("Development suites:", "FULL" if advisory["full"] else ", ".join(advisory["suites"]),
          flush=True)
    for reason in advisory["reasons"][:5]:
        print(" ", reason, flush=True)
    if "uncertain" in advisory["areas"]:
        print("Uncertain scope. Require full verification.", flush=True)
    result = subprocess.run(script(TOOLS / "kotlin_check.py", "--base", base), cwd=ROOT)
    if head != git("rev-parse", "HEAD").decode().strip():
        raise RuntimeError("HEAD moved during preflight. Repeat on the new revision.")
    return result.returncode


if __name__ == "__main__":
    import os
    os.environ["GIT_NO_LAZY_FETCH"] = "1"
    try:
        sys.exit(main())
    except (OSError, RuntimeError, subprocess.CalledProcessError, ValueError) as err:
        print("Preflight incomplete:", err, file=sys.stderr)
        sys.exit(2)
