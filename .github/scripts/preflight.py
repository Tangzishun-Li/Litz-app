"""Offline checks shared by contributors and Verify Litz. Does not build Android."""
import ast
import os
from pathlib import Path
import re
import shutil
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
    check_sources(paths())
    for script in ("check-docs.py", "test-plan.py", "test_release_history.py", "test_docker_ci.py"):
        subprocess.run([sys.executable, "-B", str(Path(__file__).with_name(script))], check=True)
    subprocess.run([sys.executable, "-B", "tools/test_release_gallery.py"], check=True)
    print("Preflight done. Android, lint, service and device verification still run on GitHub.")


if __name__ == "__main__":
    main()
