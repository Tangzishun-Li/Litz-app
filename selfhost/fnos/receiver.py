"""Outbound-only Pulse client. No HTTP listener, command execution or arbitrary URLs."""
from pathlib import Path
import json
import os
import re
import secrets
import shutil
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import build_opener, HTTPRedirectHandler, Request

from urllib.parse import urlsplit
def base_url(value):
    url=urlsplit(value)
    if not (url.scheme=="https" and url.hostname and not url.username and not url.password and not url.query and not url.fragment):
        raise ValueError("请在 .env 中填写 LITZ_SERVER 的 HTTPS 地址")
    return value.rstrip("/") + "/pulse-edge/agent/"

EDGE = base_url(os.environ.get("LITZ_SERVER","https://server.invalid"))
ENGINE = "http://music-dl:8080/music/"
STATE = Path("/state")
LIBRARY = Path("/library")
PAIR = Path("/config/pair.txt")
MAX = 384 * 1024 * 1024
SOURCES = ("netease", "qq", "kuwo", "kugou", "migu", "bilibili", "qishui", "apple", "spotify")
EXTRA = ("album_audio_id album_id audio_id bvid cid content_id copyright_id file_hash format_type hash hq_hash "
         "is_vip level netease_level ogg_128_hash ogg_320_hash only_vip_download privilege quality res_hash "
         "resource_type rid song_id songid songmid songtype sq_hash track_id tsid").split()


class NoFollow(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


client = build_opener(NoFollow())


def call(action, data, token=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = Request(EDGE + action, data=json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode("utf8"), headers=headers)
    with client.open(req, timeout=16) as r:
        return json.loads(r.read(8192))


def write_atomic(file, value):
    path = file.with_suffix(".new-" + secrets.token_hex(6))
    with path.open("x", encoding="utf8") as stream:
        stream.write(value)
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(path, file)


def enroll(kind, folder, code):
    code = "".join(code.upper().split()).replace("-", "")
    if not re.fullmatch("[A-Z2-7]{20}", code):
        raise ValueError("需要 20 位配对码")
    # Check permissions before consuming the one-use code.
    write_atomic(folder / "writable", "ok")
    token = call("join", {"code": code, "kind": kind})["token"]
    if not re.fullmatch("[0-9a-f]{64}", token):
        raise ValueError("无效响应")
    write_atomic(folder / "token", token)
    return token


def suffix(head):
    if len(head)<16:
        return ""
    if head[:4] == b"fLaC":
        return ".flac"
    if head[:4] == b"OggS":
        return ".ogg"
    if head[:4] == b"RIFF" and head[8:12] == b"WAVE":
        return ".wav"
    if head[4:8] == b"ftyp":
        return ".m4a"
    if head[:4] == b"\x1aE\xdf\xa3":
        return ".webm"
    if head.startswith(b"ID3") or (head[0] == 255 and head[1] & 224 == 224):
        return ".aac" if head[0] == 255 and head[1] & 246 == 240 else ".mp3"
    return ""


def sanitize(name):
    safe = re.sub(r'[\x00-\x1f<>:"/\\|?*]', "_", name).strip(" .")
    return safe.encode("utf8")[:75].decode("utf8", "ignore").rstrip(" .") or "未命名"


def receive(item, library=LIBRARY):
    if (not isinstance(item, dict) or item.get("source") not in SOURCES
            or not re.fullmatch("[A-Za-z0-9_=.:\\-]{1,128}", str(item.get("id", "")))
            or not re.fullmatch("[a-f0-9]{24}", str(item.get("key", "")))):
        return "invalid", 0
    params = {k: str(item.get(k, ""))[:100] for k in ("name", "artist", "album", "source", "id")}
    params["id"] = str(item["id"])
    extra = item.get("extra", {})
    if not isinstance(extra, dict):
        return "invalid", 0
    params["extra"] = json.dumps({k: v for k, v in extra.items()
                                  if k in EXTRA and re.fullmatch("[A-Za-z0-9_=.:\\-]{1,128}", str(v))})
    # Fixed route. Filenames, redirects and remote filesystem paths from upstream are ignored.
    stem = sanitize(params["artist"]) + " - " + sanitize(params["name"]) + " [" + item["key"][:12] + "]"
    for ext in (".mp3", ".flac", ".m4a", ".wav", ".ogg", ".aac", ".webm"):
        path = library / (stem + ext)
        if path.is_symlink():
            return "storage", 0
        if path.is_file() and path.stat().st_size > 0:
            return "exists", path.stat().st_size
    tmp = library / (".pulse-" + secrets.token_hex(12) + ".part")
    size = 0
    try:
        if shutil.disk_usage(library).free < MAX + 64*1024*1024:
            return "storage", 0
        try:
            with client.open(ENGINE + "download?" + urlencode(dict(params, embed="1")), timeout=140) as r:
                length = int(r.headers.get("Content-Length", 0))
                if length > MAX:
                    return "invalid", 0
                start = time.monotonic()
                with tmp.open("xb") as out:
                    while True:
                        chunk = r.read(65536)
                        if not chunk:
                            break
                        if not size:
                            ext = suffix(chunk) if len(chunk) >= 16 else ""
                            if not ext:
                                return "invalid", 0
                        size += len(chunk)
                        if size > MAX:
                            return "invalid", 0
                        if time.monotonic()-start > 300:
                            return "timeout", 0
                        out.write(chunk)
                    out.flush()
                    os.fsync(out.fileno())
                if size < 1024 or (length and length != size):
                    return "invalid", 0
        except HTTPError:
            return "unavailable", 0
        except TimeoutError:
            return "timeout", 0
        except (ConnectionError, URLError):
            return "engine", 0
        # Same-volume hard link is atomic and never overwrites an existing file.
        target = library / (stem + ext)
        tmp.chmod(0o644)
        try:
            os.link(tmp, target)
        except FileExistsError:
            # A second lease may finish at exactly the same instant. Use only
            # the winning complete file. Never replace it or follow a symlink.
            if not target.is_symlink() and target.is_file() and target.stat().st_size > 0:
                return "exists", target.stat().st_size
            return "storage", 0
        return "saved", size
    except (ValueError, OSError):
        return "storage", 0
    finally:
        tmp.unlink(missing_ok=True)


def cycle(token, state=STATE):
    pending = state / "receipt.json"
    if pending.exists():
        try:
            call("finish", json.loads(pending.read_text()), token)
        except HTTPError as exc:
            if exc.code != 409:
                raise
        pending.unlink()
    # The phone must explicitly request each scan. There is no automatic scan at startup.
    consent = os.environ.get("PULSE_ALLOW_MANUAL_INDEX", "1") == "1"
    claim = call("claim", {"catalog": consent}, token)
    if "scan" in claim and consent:
        if __package__:
            from . import inventory
        else:
            import sys
            sys.path.insert(0, str(Path(__file__).resolve().parent))
            import inventory
        count = inventory.publish(claim, token, call)
        print("曲库扫描停止" if count is None else "曲库扫描完毕，共处理 %d 首" % count, flush=True)
        return 1
    if "track" not in claim:
        return max(10, min(300, int(claim.get("wait", 30))))
    detail, size = receive(claim["track"])
    receipt = {"job": claim["job"], "lease": claim["lease"], "bytes": size, "detail": detail}
    write_atomic(pending, json.dumps(receipt))
    print("任务结果", detail, flush=True)
    return 1


def run():
    os.umask(0o077)
    token = None
    backoff = 5
    last_code = ""
    while True:
        try:
            if not token:
                token_path = STATE / "token"
                if token_path.is_file():
                    token = token_path.read_text().strip()
                else:
                    code = PAIR.read_text(encoding="utf-8-sig").strip()
                    if not code or last_code == code:
                        time.sleep(15)
                        continue
                    token = enroll("nas", STATE, code)
                    print("飞牛已绑定，可清空 pair.txt", flush=True)
            wait = cycle(token)
            backoff = 5
            time.sleep(wait)
        except HTTPError as exc:
            if exc.code == 401:
                # If a replacement code was already written while the NAS was
                # offline, try it once. A rejected enrollment waits for new input.
                last_code = PAIR.read_text(encoding="utf-8-sig").strip() if not token and PAIR.is_file() else ""
                for entry in ("token", "receipt.json"):
                    (STATE / entry).unlink(missing_ok=True)
                token = None
                print("配对码无效或接收端已解除，请写入新码。", flush=True)
                time.sleep(30)
                continue
        except (ValueError, KeyError, FileNotFoundError):
            print("检查 config/pair.txt 是否填入 20 位飞牛配对码。", flush=True)
            time.sleep(30)
            continue
        except Exception:
            print("网络或本地目录暂不可用，将延后重试。", flush=True)
        else:
            continue
        time.sleep(backoff)
        backoff = min(300, backoff*2)


if __name__ == "__main__":
    run()
