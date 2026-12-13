"""Export the installed Codex client's quota windows to a Litz subscription snapshot."""
import argparse
import json
import os
from pathlib import Path
from queue import Empty, Queue
import shutil
import subprocess
import sys
import tempfile
from threading import Thread
import time


def read_limits():
    executable = shutil.which("codex.exe") or shutil.which("codex")
    if not executable:
        raise ValueError("未找到 Codex 客户端。")
    proc = subprocess.Popen(
        [executable, "app-server", "--listen", "stdio://"],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        text=True, encoding="utf-8", errors="replace",
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    received = Queue()

    def reader():
        for line in proc.stdout:
            try:
                received.put(json.loads(line))
            except ValueError:
                continue
        received.put(None)

    Thread(target=reader, daemon=True).start()

    def write(message):
        proc.stdin.write(json.dumps(message) + "\n")
        proc.stdin.flush()

    def request(number, method, params):
        write(dict(id=number, method=method, params=params))
        deadline = time.monotonic() + 25
        while time.monotonic() < deadline:
            try:
                msg = received.get(timeout=max(0, deadline-time.monotonic()))
            except Empty:
                break
            if msg is None:
                break
            if msg.get("id") == number:
                if "result" not in msg:
                    raise ValueError("客户端无法读取额度。请在 Codex 中确认当前账户和连接。")
                return msg["result"]
        raise ValueError("读取额度超时或客户端已退出。")

    try:
        request(1, "initialize", {"clientInfo": {"name": "pulse_quota", "version": "2.5"}})
        write({"method": "initialized"})
        return request(2, "account/rateLimits/read", {})
    finally:
        proc.stdin.close()
        try:
            proc.wait(timeout=2)
        except subprocess.TimeoutExpired:
            proc.terminate()
            proc.wait(timeout=5)


def make_record(result):
    bucket = (result.get("rateLimitsByLimitId") or {}).get("codex") or result.get("rateLimits") or {}
    windows = []
    for key, fallback in [("primary", "主周期"), ("secondary", "次周期")]:
        limit = bucket.get(key) or {}
        used = limit.get("usedPercent")
        if type(used) not in (int, float) or not 0 <= used <= 100:
            continue
        mins = limit.get("windowDurationMins")
        label = fallback
        if isinstance(mins, int) and mins > 0:
            if mins % 1440 == 0:
                label = f"{mins // 1440}d"
            elif mins % 60 == 0:
                label = f"{mins // 60}h"
            else:
                label = f"{mins}min"
        w = {"label": label, "remaining": 100 - used}
        if isinstance(limit.get("resetsAt"), int) and limit["resetsAt"] > 0:
            w["resetsAt"] = limit["resetsAt"]
        windows.append(w)
    if not windows:
        raise ValueError("当前账户没有返回可用的额度窗口。")
    return {"id": "codex-local", "name": "Codex", "measuredAt": int(time.time()), "windows": windows}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    dest = args.output.resolve()
    snapshot = {"version": 1, "subscriptions": [make_record(read_limits())]}
    with tempfile.NamedTemporaryFile(mode="w", dir=dest.parent, delete=False, encoding="utf-8") as f:
        path = Path(f.name)
        json.dump(snapshot, f, ensure_ascii=False, indent=2)
    try:
        os.replace(path, dest)
    finally:
        path.unlink(missing_ok=True)
    print("已导出 Codex 额度快照。")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.SubprocessError) as exc:
        print(str(exc), file=sys.stderr)
        sys.exit(1)
