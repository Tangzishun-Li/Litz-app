"""Only a release version change may start an automatic package build."""
import os
from pathlib import Path
import re
import subprocess

from preflight import gradle

APP = "app/build.gradle.kts"
MODES = {
    "quick": "快速预检。未编译应用，未运行容器或模拟器。",
    "candidate": "候选构建。保留版本与包检查、JVM、lint、服务、飞牛、启动和覆盖升级。",
    "full": "完整回归。五组模拟器共用一次构建。",
}


def select(event, request="", before="", after=""):
    if event == "pull_request":
        return "quick"
    if event == "workflow_dispatch" and request in MODES:
        return request
    if event == "push":
        # Validate both identities against the registered upgrade history.
        return "quick" if gradle(before) == gradle(after) else "candidate"
    raise ValueError("Unexpected verification request")


def main():
    event = os.environ["GITHUB_EVENT_NAME"]
    before = after = ""
    if event == "push":
        sha = os.environ["BEFORE_SHA"]
        if not re.fullmatch("[0-9a-f]{40}", sha):
            raise SystemExit("Missing main baseline")
        before = subprocess.check_output(["git", "show", f"{sha}:{APP}"]).decode("utf-8")
        after = Path(APP).read_text(encoding="utf-8")
    mode = select(event, os.environ.get("REQUESTED_MODE", ""), before, after)
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as out:
        print(f"mode={mode}", file=out)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        print(MODES[mode], file=summary)
    print(mode, MODES[mode])


if __name__ == "__main__":
    main()
