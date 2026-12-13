"""Use the same public GitHub metadata and range reader as the optional gateway."""
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import urllib.error

sys.path.insert(0, str(Path(__file__).resolve().parents[2]/"selfhost"))
import update_cache

tag=os.environ["PUBLIC_TAG"]
if not re.fullmatch(r"v[0-9]+(?:[.][0-9]+){1,2}", tag):
    raise ValueError("Stable releases only")
tools=Path(os.environ["ANDROID_HOME"])/"build-tools"/"36.0.0"
certificate="6161189a202c5407c374f8e20c71274b5d0377310a0854489971e7563b405724"
update_cache.LATEST=f"https://api.github.com/repos/{update_cache.PROJECT}/releases/tags/{tag}"
with tempfile.TemporaryDirectory() as work:
    root=Path(work)
    for attempt in range(4):
        try:
            resolved=update_cache.sync(root)
            break
        except (urllib.error.URLError, TimeoutError, ValueError, KeyError):
            if attempt == 3:
                raise
            time.sleep(8*(attempt+1))
    if resolved != tag:
        raise RuntimeError("Unexpected tag")
    asset=update_cache.latest(root)["assets"][0]
    sha=asset["digest"].removeprefix("sha256:")
    apk=root/"updates"/(sha+".apk")
    report=subprocess.check_output([tools/"apksigner","verify","--verbose","--print-certs",apk],text=True)
    signers=re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})",report)
    if signers != [certificate]:
        raise ValueError("Installation certificate changed")
    meta=subprocess.check_output([tools/"aapt","dump","badging",apk],text=True)
    if not meta.startswith("package: name='site.litzs.pulse' ") or ("versionName='"+tag[1:]+"'") not in meta.splitlines()[0] or "application-debuggable" in meta:
        raise ValueError("Invalid package identity")
    # Stitch the first part to the streamed remainder, with no phone secrets or public proxy.
    position=min(5_246_451,asset["size"]//2)
    with apk.open("rb") as source:
        result=hashlib.sha256(source.read(position))
    code,headers,body=update_cache.package(root, "/updates/apk/"+sha,f"bytes={position}-")
    if code != 206 or int(headers["Content-Length"]) != asset["size"]-position:
        raise RuntimeError("Range response error")
    for block in body:
        result.update(block)
    if result.hexdigest()!=sha:
        raise RuntimeError("Resumed download differs from official release")
    with open(os.environ["GITHUB_STEP_SUMMARY"],"a",encoding="utf-8") as summary:
        print(f"## {tag}\n\n{asset['name']} · {asset['size']} 字节\n\n公开下载、文件长度、摘要、包名、版本、签名和缓存续传已核对。\n\nSHA-256\n\n    {sha}",file=summary)
