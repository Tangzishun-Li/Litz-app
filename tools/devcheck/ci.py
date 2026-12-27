"""Route Verify Litz from committed Git objects only. Never execute a previous run's artifacts."""
from __future__ import annotations

from dataclasses import dataclass
from functools import lru_cache
import json
import os
from pathlib import Path
import re
import subprocess
import sys

from route import ChangedPath, classify_changes
from verified_merge import verified_run

SCRIPTS = Path(__file__).resolve().parents[2] / ".github/scripts"
sys.path.insert(0, str(SCRIPTS))
from release_history import STABLE

GRADLE = "app/build.gradle.kts"
HISTORY = ".github/scripts/release_history.py"
INSTRUMENTATION = "app/src/androidTest/java/"
FULL = ("reader", "workspace", "upgrade", "startup", "music17")
FOCUS = ("focus_home", "focus_reader", "focus_workspace", "focus_rss", "focus_music")
# Remove a focus only when all of its methods are already covered by selected lanes.
# test_ci checks this table against the actual instrumentation registry.
COVERS = {
    "focus_reader": {"reader"}, "focus_home": {"workspace", "reader"},
    "focus_workspace": {"workspace", "music17"},
    "focus_music": {"music17"}, "focus_rss": {"music17"},
}
# These checks run in preflight, including on a registration-only PR.
PREFLIGHT = {
    ".github/scripts/test_release_history.py", "tools/release_gallery.py",
    "tools/test_release_gallery.py", "tools/test_release_manifest.py",
}
DESKTOP = {
    ".github/workflows/desktop.yml", "tools/devcheck/desktop_plan.py",
    "tools/devcheck/test_desktop_plan.py", ".github/workflows/macos.yml",
}


@dataclass(frozen=True)
class Plan:
    reason: str
    build: str = "none"
    suites: tuple[str, ...] = ()
    gateway: bool = False
    playback: bool = False
    reused: int | None = None

    @property
    def jobs(self):
        jobs = []
        if self.gateway:
            jobs.append("gateway")
        if self.playback:
            jobs.append("playback")
        if self.build != "none":
            jobs.append("build")
        if self.suites:
            jobs.append("emulator")
        return jobs

    def __post_init__(self):
        if self.build not in {"none", "jvm", "debug", "release"}:
            raise ValueError("Unknown build")
        if bool(self.suites) != (self.build in {"debug", "release"}):
            raise ValueError("Device inputs do not match selected jobs")
        allowed = FOCUS if self.build == "debug" else FULL + FOCUS
        if not set(self.suites) <= set(allowed) or len(set(self.suites)) != len(self.suites):
            raise ValueError("Invalid suite matrix")
        if self.reused and self.jobs:
            raise ValueError("Ambiguous verification")


def full(reason):
    return Plan(reason, "release", FULL, gateway=True, playback=True)


def git(*args):
    return subprocess.check_output(["git", "--no-replace-objects", *args], stderr=subprocess.PIPE)


def changed(base, head):
    # No truncation. A move contributes BOTH the old and new path.
    if any(not re.fullmatch("[0-9a-f]{40}", sha) for sha in (base, head)):
        raise ValueError("Missing base")
    git("merge-base", "--is-ancestor", base, head)
    raw = git("diff", "--no-ext-diff", "--no-textconv", "--no-renames", "--name-only", "-z", base, head)
    return {p.decode("utf-8") for p in raw.split(b"\0") if p}


def blob(sha, path):
    return git("show", f"{sha}:{path}").decode("utf-8")


def identity(source):
    name, = re.findall(r'versionName\s*=\s*if\s*\(migrationFile == null\)\s*"([^"]+)"', source)
    code, = re.findall(r'versionCode\s*=\s*if\s*\(migrationFile == null\)\s*(\d+)', source)
    return name, int(code)


def registration(base, head, old, new):
    """Strip only the two literal values and one pinned, validated STABLE entry."""
    row = STABLE.get(new[0])
    if (not row or row[:2] != (new[1], old[0]) or old[0] not in STABLE
            or STABLE[old[0]][0] != old[1]):
        return False
    before = blob(base, GRADLE)
    expected = re.sub(r'(versionName\s*=\s*if\s*\(migrationFile == null\)\s*)"[^"]+"',
                      rf'\g<1>"{new[0]}"', before)
    expected = re.sub(r'(versionCode\s*=\s*if\s*\(migrationFile == null\)\s*)\d+',
                      rf'\g<1>{new[1]}', expected)
    entry = (rf'^[ \t]*"{re.escape(new[0])}":[ \t]*\({new[1]},[ \t]*'
             rf'"{re.escape(old[0])}",[ \t]*"{row[2]}"\),[ \t]*\n')
    cleaned, count = re.subn(entry, "", blob(head, HISTORY), flags=re.M)
    return count == 1 and cleaned == blob(base, HISTORY) and expected == blob(head, GRADLE)


def tag(version):
    # A tag is an input to scope selection only. Release APKs still use pinned history.
    ref = f"refs/tags/v{version}"
    return git("rev-parse", "--verify", ref + "^{commit}").decode("ascii").strip()


@lru_cache(maxsize=1)
def owners():
    return json.loads(subprocess.check_output([sys.executable, "-B", str(SCRIPTS / "test-plan.py"), "owners"]))


def test_suites(path):
    text = Path(path).read_text(encoding="utf-8")
    # Shared helpers, removed classes and unusual layouts require the full matrix.
    classes = re.findall(r"^\s*(?:internal\s+)?class\s+(\w+)", text, re.M)
    if classes != [Path(path).stem]:
        return ()
    assigned = owners().get(classes[0], [])
    complete_focus = [s for s in assigned if s in FOCUS]
    return complete_focus[:1] or assigned


def affected(paths, *, candidate=False, registering=False):
    """Compose scopes per file so a desktop music change cannot trigger Android music."""
    suites = {"startup", "upgrade"} if candidate else set()
    gateway = playback = candidate
    jvm = False
    for path in sorted(paths):
        if path.startswith("app/src/release/"):
            return full("发布版专用代码需要完整编译")
        if path in DESKTOP or path in PREFLIGHT:
            continue
        if path.startswith("app/src/test/") and path.endswith(".kt"):
            jvm = True
            continue
        if path.startswith(INSTRUMENTATION) and path.endswith(".kt"):
            assigned = test_suites(path)
            if not assigned:
                return full("测试基础设施或覆盖范围不明")
            suites.update(assigned)
            continue
        rule = classify_changes([ChangedPath(path)])
        if rule["full"]:
            return full("涉及共享配置、敏感数据或未识别的改动")
        lanes = set(rule["suites"])
        gateway |= "gateway" in lanes
        playback |= "playback" in lanes
        suites.update(lanes & {"startup", "upgrade"})
        if "build" not in lanes:
            continue
        areas = set(rule["areas"])
        if "home" in areas:
            suites.add("focus_home")
        if "rss" in areas:
            suites.add("focus_rss")
        if "music" in areas:
            suites.add("focus_music")
        if "reader" in areas:
            suites.add("focus_reader")
        if "widgets" in areas or ("workspace" in lanes and not areas & {"rss", "music", "home"}):
            suites.add("focus_workspace")
        if not (areas & {"home", "rss", "music", "reader", "widgets"} or
                lanes & {"startup", "upgrade", "workspace"}):
            return full("缺少对应的 Android 专项")

    suites -= {name for name, parents in COVERS.items() if parents <= suites}
    reason = "补丁候选，核对上次正式版以来的累计变化" if candidate else (
        "版本登记，正式候选在合并后生成" if registering else "按本次改动选择检查")
    build = "release" if suites.intersection(FULL) else "debug" if suites else "jvm" if jvm else "none"
    return Plan(reason, build, tuple(s for s in FULL + FOCUS if s in suites), gateway, playback)


def candidate_plan(before, sha, version, direct):
    row = STABLE.get(version[0])
    if not row or row[0] != version[1]:
        return full("非标准候选")
    previous = row[1]
    if version[0].split(".")[:2] != previous.split(".")[:2] or version[0].endswith(".0"):
        return full("新版本系列，完整回归")
    base = tag(previous)
    git("merge-base", "--is-ancestor", base, before)
    paths = changed(base, sha)
    if not registration(base, sha, identity(blob(base, GRADLE)), version):
        return full("构建或升级历史有额外改动")
    paths -= {GRADLE, HISTORY}
    # Earlier tooling PRs were checked on their own. Keep all application changes
    # since the last release, and do not exempt tooling changed by THIS merge.
    paths = {p for p in paths if p in direct or not p.startswith((".github/", "tools/devcheck/"))}
    return affected(paths, candidate=True)


def decide(event, repo, sha, before, tree, mode="full"):
    if event == "workflow_dispatch":
        if mode == "full":
            return full("手动完整验证")
        if mode == "focus_all" or mode in FOCUS:
            return Plan("手动调试专项", "debug", FOCUS if mode == "focus_all" else (mode,))
        raise ValueError("Unknown manual verification mode")
    try:
        paths = changed(before, sha)
        old, new = (identity(blob(oid, GRADLE)) for oid in (before, sha))
        if event == "pull_request":
            if old != new:
                if not registration(before, sha, old, new):
                    return full("版本登记外还有构建或升级历史变化")
                return affected(paths - {GRADLE, HISTORY}, registering=True)
            return affected(paths)
        if event != "push":
            return full("未知事件")
        # A fix after registration but before tagging still needs a fresh release input.
        if old != new:
            return candidate_plan(before, sha, new, paths)
        try:
            released = tag(new[0])
        except subprocess.CalledProcessError:
            return candidate_plan(before, sha, new, paths)
        git("merge-base", "--is-ancestor", released, before)
        run = verified_run(repo, sha, before, tree)
        if run:
            return Plan("同基线、同 PR 提交和同目录树已通过验证", reused=run)
        return affected(paths)
    except (OSError, subprocess.CalledProcessError, ValueError, KeyError):
        return full("历史、基线或范围不确定，采用完整验证")


def main():
    env = os.environ
    sha = env["GITHUB_SHA"]
    if git("rev-parse", "HEAD").decode().strip() != sha:
        raise SystemExit("Unexpected checkout revision")
    tree = git("rev-parse", "HEAD^{tree}").decode().strip()
    plan = decide(env["GITHUB_EVENT_NAME"], env["GITHUB_REPOSITORY"], sha, env.get("BASE_SHA", ""),
                  tree, env.get("MODE") or "full")
    with open(env["GITHUB_OUTPUT"], "a", encoding="utf-8") as out:
        print(f"build={plan.build}\nsuites={json.dumps(plan.suites)}\njobs={json.dumps(plan.jobs)}\ntree={tree}", file=out)
    with open(env["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as out:
        print(f"## {plan.reason}\n", file=out)
        if plan.reused:
            url = f"{env['GITHUB_SERVER_URL']}/{env['GITHUB_REPOSITORY']}/actions/runs/{plan.reused}"
            print(f"已核对 [PR 运行 {plan.reused}]({url})。本次仅做预检，未使用 PR 产物。\n", file=out)
        print(f"- Android 构建 {plan.build}\n- 设备场景 {', '.join(plan.suites) or '无'}", file=out)
        print(f"- 除预检与汇总外的作业 {', '.join(plan.jobs) or '无'}", file=out)
        print("- 桌面端由各自工作流核对。未选项目不计作通过。", file=out)
    print(plan)


if __name__ == "__main__":
    main()
