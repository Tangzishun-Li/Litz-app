"""Use the same public GitHub metadata and range reader as the optional gateway."""
import hashlib
from http.client import IncompleteRead
import json
import os
from pathlib import Path
import re
import subprocess
import shutil
import sys
import tempfile
import time
import urllib.error
import urllib.request

sys.path.insert(0, str(Path(__file__).resolve().parents[2]/"selfhost"))
import update_cache

tag=os.environ["PUBLIC_TAG"]
preview=bool(update_cache.PREVIEW.fullmatch(tag))
if not preview and not update_cache.STABLE.fullmatch(tag):
    raise ValueError("Expected a stable release or a recognized module preview")
import release_history
release_history.check_history()
stable_kits = {"v" + name for name in release_history.STABLE}
install = tag in stable_kits or tag[1:] in release_history.PREVIEWS or tag[1:] in release_history.INTEGRATED
if not install and (preview or tuple(map(int, tag[1:].split("."))) >= (5, 2)):
    raise ValueError("New releases must include a verified upgrade path")
tools=Path(os.environ["ANDROID_HOME"])/"build-tools"/"36.0.0"
certificate="6161189a202c5407c374f8e20c71274b5d0377310a0854489971e7563b405724"
# Shared runner IPs can exhaust the anonymous metadata quota. The separate
# GH CLI step gets just the manifest. The download must work for an ordinary
# unauthenticated phone, including redirects to GitHub's asset hosts.
if os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN"):
    raise RuntimeError("Unexpected credentials in the public download step")
metadata=Path(os.environ["RUNNER_TEMP"])/"published-release.json"
release=update_cache.manifest(json.loads(metadata.read_text(encoding="utf-8")), preview=preview)
if release["tag_name"] != tag:
    raise ValueError("Mismatched release tag")
http=urllib.request.build_opener(update_cache.OfficialOnly)
request=urllib.request.Request(release["assets"][0]["browser_download_url"],
                               headers={"User-Agent":"Litz-release-sync"})
with tempfile.TemporaryDirectory() as work:
    root=Path(work)
    for attempt in range(4):
        try:
            with http.open(request, timeout=45) as response:
                resolved=update_cache.store(root, release, response, preview=preview)
            break
        except (urllib.error.URLError, ConnectionError, IncompleteRead, TimeoutError, ValueError, KeyError):
            if attempt == 3:
                raise
            time.sleep(8*(attempt+1))
    if resolved != tag:
        raise RuntimeError("Unexpected tag")
    if preview:
        cached, = update_cache.previews(root)
        if update_cache.latest(root) is not None:
            raise ValueError("Preview reached stable cache")
    else:
        cached=update_cache.latest(root)
        if update_cache.previews(root):
            raise ValueError("Stable reached preview cache")
    asset=cached["assets"][0]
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
    if install:
        release_history.check_apk(meta.splitlines()[0])
        output = Path("out/test")
        output.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(apk, output/"release.apk")
        (output/"SHA256SUMS").write_text(sha+"  release.apk\n", encoding="ascii")
    with open(os.environ["GITHUB_STEP_SUMMARY"],"a",encoding="utf-8") as summary:
        print(f"## {tag}\n\n{asset['name']} · {asset['size']} 字节\n\n公开下载、文件长度、摘要、包名、版本、签名和缓存续传已核对。\n\nSHA-256\n\n    {sha}",file=summary)

# Earlier releases contain only the Android application. Validate the starter
# kit separately so an extra ZIP can never be mistaken for an application.
kit_name = f"Litz-{tag[1:]}-fnOS.zip"
kits = [row for row in json.loads(metadata.read_bytes())["assets"] if row["name"] == kit_name]
if tag in stable_kits and not kits:
    raise ValueError("Missing fnOS kit")
if kits:
    import io
    import runpy
    import zipfile
    name = kit_name
    item, = kits
    url = f"https://github.com/{update_cache.PROJECT}/releases/download/{tag}/{name}"
    if item["browser_download_url"] != url or not 0 < item["size"] <= 1048576:
        raise ValueError("Unexpected starter kit asset")
    for attempt in range(4):
        try:
            request = urllib.request.Request(url, headers={"User-Agent":"Litz-release-check"})
            with http.open(request, timeout=25) as response:
                raw = response.read(1048577)
            if len(raw) != item["size"] or "sha256:" + hashlib.sha256(raw).hexdigest() != item["digest"]:
                raise ValueError("Starter kit digest mismatch")
            break
        except (urllib.error.URLError, ConnectionError, IncompleteRead, TimeoutError, ValueError):
            if attempt == 3:
                raise
            time.sleep(8 * (attempt + 1))
    allow = runpy.run_path(str(Path(__file__).with_name("package-fnos.py")))["FILES"]
    with zipfile.ZipFile(io.BytesIO(raw)) as kit:
        if sorted(kit.namelist()) != sorted("Litz-fnOS/" + p for p in allow):
            raise ValueError("Unexpected files in starter kit")
        if sum(member.file_size for member in kit.infolist()) > 4194304 or kit.testzip() is not None:
            raise ValueError("Invalid starter kit")
    with open(os.environ["GITHUB_STEP_SUMMARY"],"a",encoding="utf-8") as summary:
        print(f"\n{name} · 已核对公开下载、摘要和 {len(allow)} 份模板及许可文件。", file=summary)

if "GITHUB_OUTPUT" in os.environ:
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        print("install=" + str(install).lower(), file=output)
