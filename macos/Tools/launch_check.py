"""Observe the packaged app, including the live SwiftUI / AppKit run loop."""
import pathlib
import subprocess
import sys
import tempfile
import time


def exercise(executable, visible):
    # Override UserDefaults only in the launched process's argument domain.
    args = [str(executable), "--verify-startup", "-LitzMac.showBar", "YES" if visible else "NO"]
    with tempfile.TemporaryDirectory() as tmp:
        output = pathlib.Path(tmp) / "signal"
        with output.open("wb") as stream:
            process = subprocess.Popen(args, stdout=stream)
        try:
            deadline = time.monotonic() + 30
            cpu = []
            while time.monotonic() < deadline:
                if process.poll() is not None:
                    raise RuntimeError("The packaged app exited during launch")
                load = subprocess.run(
                    ["ps", "-p", str(process.pid), "-o", "%cpu="],
                    check=True, text=True, capture_output=True, timeout=3,
                )
                cpu.append(float(load.stdout.strip().replace(",", ".")))
                if b"LITZ_WORKSPACE_RESPONSIVE" in output.read_bytes().splitlines():
                    break
                time.sleep(0.4)
            else:
                events = output.read_bytes().splitlines()
                seen = [i for i in ("launch", "layout", "running", "visible")
                        if f"startup-{i}".encode() in events]
                print(f"Startup checkpoints {seen}, recent CPU samples {cpu[-8:]}")
                raise RuntimeError("No visible, responsive workspace before the launch deadline")
            events = output.read_bytes().splitlines()
            actual = [evt for evt in events if evt.startswith(b"startup-status-")]
            expected = b"startup-status-shown" if visible else b"startup-status-hidden"
            if actual != [expected] or events.count(b"startup-reopened") != 1:
                raise RuntimeError("Wrong status item state or missing workspace reopen")
            # A live process that perpetually re-evaluates its menu also fails.
            if len(cpu) >= 8 and min(cpu[-8:]) >= 85:
                raise RuntimeError("Sustained high CPU during the packaged startup check")
            print(f"Responsive workspace reopened, status item {actual[0].split(b'-')[-1].decode()}")
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)


if __name__ == "__main__":
    for mode in (True, False):
        exercise(pathlib.Path(sys.argv[1]).resolve(strict=True), mode)
