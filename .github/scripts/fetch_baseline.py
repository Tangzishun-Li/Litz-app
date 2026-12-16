"""Acquire the pinned public input for an offline upgrade test, never a partial APK."""
import hashlib
from http.client import IncompleteRead
import os
from pathlib import Path
import re
import sys
import tempfile
import time
import urllib.error
import urllib.request

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "selfhost"))
import update_cache


def fetch(version, expected, dest, open_url, delay=time.sleep):
    tag = "v" + version
    if not (update_cache.STABLE.fullmatch(tag) or update_cache.PREVIEW.fullmatch(tag)) or not re.fullmatch("[0-9a-f]{64}", expected):
        raise ValueError("Invalid predecessor")
    url = f"https://github.com/{update_cache.PROJECT}/releases/download/v{version}/Litz-{version}.apk"
    request = urllib.request.Request(url, headers={"User-Agent": "Litz-upgrade-test"})
    for attempt in range(4):
        try:
            # Restart from byte zero. Never append a second response to a partial first one.
            with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
                file = Path(tmp) / "previous.apk"
                sha = hashlib.sha256()
                with open_url(request, timeout=55) as response, file.open("xb") as out:
                    for block in iter(lambda: response.read(256 * 1024), b""):
                        if out.tell() + len(block) > 300 << 20:
                            raise ValueError("Oversized predecessor")
                        sha.update(block)
                        out.write(block)
                    size = response.headers.get("Content-Length")
                    if size is not None and out.tell() != int(size):
                        raise IncompleteRead(b"")
                if sha.hexdigest() != expected:
                    raise ValueError("Predecessor checksum mismatch")
                os.replace(file, dest)
                return
        except (ConnectionError, IncompleteRead, TimeoutError, urllib.error.URLError) as exc:
            if attempt == 3 or (isinstance(exc, urllib.error.HTTPError) and exc.code not in
                                (408, 429, 500, 502, 503, 504)):
                raise
            print("Retrying the public baseline after", type(exc).__name__, flush=True)
            delay(2 ** (attempt + 1))


if __name__ == "__main__":
    fetch(sys.argv[1], sys.argv[2], Path(sys.argv[3]),
          urllib.request.build_opener(update_cache.OfficialOnly).open)
