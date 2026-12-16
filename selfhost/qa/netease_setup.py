"""GitHub-hosted integration check. Fresh volumes, no published ports, no provider calls."""
import os
from pathlib import Path
import queue
import re
import secrets
import subprocess
import threading
import time


ROOT = Path(__file__).resolve().parents[1]
MUSIC = "guohuiyuan/go-music-dl@sha256:bdd0a037dc47d99c19edaf3a6061c4b43bae13f4f8082ecb65c06e7121047a98"


def docker(*args, data=None, timeout=90):
    return subprocess.run(["docker", *args], input=data, capture_output=True, check=True,
                          timeout=timeout).stdout.strip().decode()


# The helper shares only the disposable network namespace. No host path is
# mounted into the closed network other than the checked-in setup tool.
PROBE = """
from pathlib import Path
import sys, time
from netease_session import MusicBackend, credentials
from setup_netease import provision
from music_shelf import Problem
b = MusicBackend("http://127.0.0.1:8080/music/")
p = Path("/probe/admin.json")
mode = sys.argv[1]
for i in range(50):
    try:
        b.read()
    except Problem as e:
        if e.code in ('netease_setup', 'netease_admin'):
            break
    time.sleep(.2)
else:
    raise RuntimeError()
if mode == "init":
    provision(b, p, True, lambda _: sys.stdin.read().strip())
    assert not b.read()
    b.write("MUSIC_U=local-test; __csrf=fixture")
else:
    b.login(credentials(str(p)))
    if mode == "delete":
        assert b.read() == "MUSIC_U=local-test; __csrf=fixture"
        b.write("")
    else:
        assert not b.read()
"""


def exercise():
    if os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted":
        raise SystemExit("Only run on a disposable GitHub-hosted runner.")
    if MUSIC not in (ROOT / "compose.yaml").read_text():
        raise SystemExit("Review the pinned web protocol before changing images.")
    image = docker("compose", "-f", str(ROOT / "compose.yaml"), "images", "--quiet", "litz")
    if not re.fullmatch(r"(?:sha256:)?[0-9a-f]{12,64}", image):
        raise SystemExit("Expected the single running Verify Litz gateway image.")
    print("Pulling the pinned go-music-dl image", flush=True)
    docker("pull", MUSIC, timeout=300)
    name = "litz-session-" + secrets.token_hex(10)
    volumes = []
    container = None
    try:
        for kind in ("data", "probe"):
            volume = docker("volume", "create", name + "-" + kind)
            volumes.append(volume)
            docker("run", "--rm", "--network=none", "--user=0:0", "-v", volume + ":/check",
                   image, "python", "-c", "import os;os.chown('/check',1000,1000);os.chmod('/check',0o700)")
        container = docker("create", "--name", name, "--network=none", "--log-driver=none",
                           "--user=1000:1000", "--read-only", "--cap-drop=ALL",
                           "--tmpfs", "/tmp:mode=1777", "--tmpfs", "/home/appuser/data:uid=1000,gid=1000",
                           "-v", volumes[0] + ":/account", "-e", "MUSIC_DL_CONFIG_DB=/account/config.db",
                           "-e", "MUSIC_DL_COOKIE_FILE=/account/unused.json", "--entrypoint=./music-dl",
                           MUSIC, "web", "--port", "8080", "--no-browser")
        for phase in ("init", "delete", "check"):
            print("Offline session check starting:", phase, flush=True)
            token = b""
            if phase == "init":
                ready = queue.Queue()
                start = subprocess.Popen(["docker", "start", "--attach", container], stdout=subprocess.PIPE,
                                         stderr=subprocess.STDOUT)

                def capture():
                    for line in start.stdout:
                        result = re.search(rb"Web setup token: ([A-Za-z0-9_-]{32})", line)
                        if result:
                            ready.put(result[1])
                threading.Thread(target=capture, daemon=True).start()
                token = ready.get(timeout=25)
            else:
                docker("start", container)
            docker("run", "--rm", "-i", "--network=container:" + container, "--log-driver=none",
                   "--user=1000:1000", "--read-only", "--cap-drop=ALL", "-v", volumes[1] + ":/probe",
                   "-v", str(ROOT / "setup_netease.py") + ":/opt/litz/setup_netease.py:ro",
                   image, "python", "-B", "-c", PROBE, phase, data=token)
            docker("stop", "-t", "4", container)
            if phase == "init":
                start.wait(timeout=12)
            print("Offline session check passed:", phase)
    finally:
        if container:
            docker("rm", "--force", container)
        for volume in volumes:
            docker("volume", "rm", volume)


if __name__ == "__main__":
    try:
        exercise()
    except (subprocess.SubprocessError, queue.Empty):
        raise SystemExit("Isolated session check failed. Do not publish backend output.") from None
