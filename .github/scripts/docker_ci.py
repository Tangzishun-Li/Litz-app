"""Isolate Docker Hub access in a hosted job. Only image pulls can be retried."""
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time


TRANSIENT = re.compile(
    r"toomanyrequests|too many (?:requests|failed login attempts)|\b(?:429|50[0234])\b"
    r"|i/o timeout|timed out|TLS handshake timeout|connection reset|unexpected EOF", re.I)
PERMANENT = re.compile(r"unauthorized|incorrect username or password|access denied|manifest unknown", re.I)


def prepare(images):
    # Never edit or print the runner's existing credentials. GITHUB_ENV applies
    # to later steps (including BuildKit, Compose and the pinned music probe).
    config = tempfile.mkdtemp(dir=os.environ["RUNNER_TEMP"], prefix="litz-docker-")
    with Path(os.environ["GITHUB_ENV"]).open("a", encoding="utf-8") as env:
        env.write(f"DOCKER_CONFIG={config}\n")
    for image in images:
        for delay in (12, 30, None):
            result = subprocess.run(["docker", "pull", "--quiet", image],
                                    env=dict(os.environ, DOCKER_CONFIG=config),
                                    capture_output=True, text=True)
            if result.returncode == 0:
                break
            # Log only fixed diagnostic labels, never registry URLs or responses.
            error = PERMANENT.search(result.stderr) or TRANSIENT.search(result.stderr)
            if not error or error.re is PERMANENT or delay is None:
                cause = error.group() if error else f"docker exit {result.returncode}"
                raise SystemExit(f"Public image pull failed for {image} ({cause})")
            print(f"Retrying pull of {image} in {delay}s ({error.group()})", flush=True)
            time.sleep(delay)


if __name__ == "__main__":
    if os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted":
        raise SystemExit("Only run on a disposable GitHub-hosted runner.")
    prepare(sys.argv[1:])
