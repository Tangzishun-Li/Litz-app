"""Gather the successful, exact heads of one preview batch on GitHub-hosted runners."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
from urllib.parse import urlencode

REPOSITORY = "Tangzishun-Li/Litz-app"
CHANNELS = ("music", "reader", "interests", "rss")


def api(suffix):
    return json.loads(subprocess.check_output(["gh", "api", f"repos/{REPOSITORY}/{suffix}"]))


def select(channel):
    stable = channel == "combined"
    ref = "main" if stable else "preview/" + channel
    event = "push" if stable else "workflow_dispatch"
    head = api(f"git/ref/heads/{ref}")["object"]["sha"]
    if not re.fullmatch("[0-9a-f]{40}", head):
        raise ValueError("Invalid preview commit")
    query = urlencode({"branch": ref, "event": event, "per_page": 20})
    runs = api("actions/workflows/verify.yml/runs?" + query)["workflow_runs"]
    run = next((x for x in runs if x["head_sha"] == head and x["head_branch"] == ref and
                x["head_repository"]["full_name"] == REPOSITORY and
                (stable or not x["display_title"].startswith("Verify Litz · quick · "))), None)
    if not run or run["status"] != "completed" or run["conclusion"] != "success":
        raise ValueError(f"{ref} requires a successful {event} verification at its current head")
    return head, run["id"]


def gather(channel):
    head, run = select(channel)
    folder = Path("out/peers") / channel
    subprocess.run(["gh", "run", "download", str(run), "--repo", REPOSITORY,
                    "--name", "litz-test-input", "--dir", str(folder)], check=True)
    names = {"debug.apk", "tests.apk", "release.apk"}
    files = list(folder.iterdir())
    if {p.name for p in files} != names | {"SHA256SUMS"} or any(
            p.is_symlink() or not p.is_file() or p.stat().st_size > 300 << 20 for p in files):
        raise ValueError("Unexpected test artifact")
    expected = set()
    for name in names:
        with (folder / name).open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        expected.add(digest+"  "+name)
        if name == "release.apk":
            unsigned = digest
    checks = (folder/"SHA256SUMS").read_text("ascii").splitlines()
    if len(checks) != 3 or set(checks) != expected:
        raise ValueError("Artifact digest mismatch")
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as out:
        print(f"| {channel} | {head} | {run} | {unsigned} |", file=out)
    print(channel, head, run, unsigned, flush=True)
    return head


if __name__ == "__main__":
    if os.environ["GITHUB_REPOSITORY"] != REPOSITORY or os.environ["GITHUB_ACTIONS"] != "true":
        raise RuntimeError("Hosted release tests only")
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as out:
        print("| 模块 | 提交 | 验证运行 | 未签名 APK SHA-256 |\n| --- | --- | --- | --- |", file=out)
    heads = {channel: gather(channel) for channel in CHANNELS}
    if os.environ.get("INCLUDE_STABLE") == "true":
        if os.environ.get("GITHUB_REF") != "refs/heads/main":
            raise RuntimeError("The integration build must come from verified main")
        if gather("combined") != os.environ["GITHUB_SHA"]:
            raise RuntimeError("The main revision changed during collection")
    for channel, head in heads.items():
        if api(f"git/ref/heads/preview/{channel}")["object"]["sha"] != head:
            raise ValueError("Preview changed during collection")
    shutil.copytree("out/peers/music", "out/test")
