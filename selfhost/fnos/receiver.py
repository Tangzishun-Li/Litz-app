"""Outbound-only Pulse client. No HTTP listener, command execution or arbitrary URLs."""
from pathlib import Path
import hashlib
from http.client import HTTPException
import json
import os
import re
import secrets
import shutil
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import build_opener, HTTPRedirectHandler, Request

from urllib.parse import urlsplit

# The original isolated container mounts only receiver.py and inventory.py.
# Keep serving audio if an existing installation has not added the new mount.
if not __package__:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
companions = None
if Path(__file__).with_name("companions.py").is_file():
    if __package__:
        from . import companions
    else:
        import companions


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
ACCOUNT_LIMIT = 24 << 20
ACCOUNT_MIME = "application/vnd.litz.audio.v1"
SOURCES = ("netease", "qq", "kuwo", "kugou", "migu", "bilibili", "qishui", "apple", "spotify")
QUALITY_FAILURES = frozenset(("quality_rights", "quality_paid", "quality_preview", "quality_limit",
                              "quality_receiver", "quality_format", "quality_upstream",
                              "quality_unsupported", "quality_unavailable",
                              "quality_lossless_disabled"))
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


def _account_request(claim, token):
    data = {"job": claim.get("job"), "lease": claim.get("lease")}
    if (claim.get("audio") != "v1" or claim["track"].get("source") != "netease"
            or not re.fullmatch("[0-9a-f]{24}", str(data["job"]))
            or not re.fullmatch("[0-9a-f]{32}", str(data["lease"]))):
        raise ValueError("invalid delivery")
    req = Request(EDGE + "audio", data=json.dumps(data).encode("ascii"),
                  headers={"Content-Type": "application/json", "Accept": ACCOUNT_MIME})
    req.add_unredirected_header("Authorization", "Bearer " + token)
    return req


def _audio_chunks(response, account):
    # A signed-off stream has a trailing digest even when the server or a
    # reverse proxy does not send a Content-Length. Never persist the trailer.
    pending = b""
    checksum = hashlib.sha256()
    while block := response.read(65536):
        if not account:
            yield block
            continue
        data = pending + block
        pending = data[-32:]
        if len(data) > 32:
            checksum.update(data[:-32])
            yield data[:-32]
    if account and not secrets.compare_digest(checksum.digest(), pending):
        raise ValueError("incomplete delivery")


def _full_mp3(path, seconds):
    """Count actual MPEG-1 Layer III frames, not the advertised time in ID3."""
    if type(seconds) is not int or not 1 <= seconds <= 900:
        return False
    length = path.stat().st_size
    if not 1024 <= length <= ACCOUNT_LIMIT:
        return False
    with path.open("rb") as song:
        head = song.read(10)
        offset = 0
        if head.startswith(b"ID3"):
            if len(head) != 10 or head[3] not in (2, 3, 4) or any(v >= 128 for v in head[6:]):
                return False
            offset = 10 + sum(b << shift for b, shift in zip(head[6:], (21, 14, 7, 0)))
            if head[3] == 4 and head[5] & 16:
                offset += 10
        song.seek(-128, os.SEEK_END)
        if song.read(3) == b"TAG":
            length -= 128
        elapsed = 0
        while offset < length:
            song.seek(offset)
            frame = song.read(4)
            if len(frame) != 4 or frame[0] != 255 or frame[1] & 254 != 250:
                return False
            rate = (44100, 48000, 32000, 0)[(frame[2] >> 2) & 3]
            kbps = (0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)[frame[2] >> 4]
            if not rate or not kbps:
                return False
            offset += (144000 * kbps // rate) + ((frame[2] >> 1) & 1)
            elapsed += 1152 / rate
        return offset == length and abs(elapsed - seconds) <= min(1.5, seconds * 0.1)


def _existing(path, account, duration):
    try:
        if path.is_symlink():
            return "storage", 0
        if path.is_file() and path.stat().st_size > 0:
            if account and path.suffix == ".mp3" and not _full_mp3(path, duration):
                return "invalid", 0
            if account and path.suffix != ".mp3":
                return "invalid", 0
            return "exists", path.stat().st_size
    except OSError:
        return "storage", 0


def _complete(target, key, result, companion_status):
    if result[0] in ("saved", "exists") and companions is not None:
        try:
            status = companions.save(target, result[1], key)
        except Exception:
            # The audio is already committed. An optional file must never
            # turn a successful delivery into an audio retry.
            status = {"lyrics": "failed", "cover": "failed"}
        if companion_status is not None:
            companion_status.update(status)
    return result


def receive(item, library=LIBRARY, *, delivery=None, companion_status=None):
    if (not isinstance(item, dict) or item.get("source") not in SOURCES
            or not re.fullmatch("[A-Za-z0-9_=.:\\-]{1,128}", str(item.get("id", "")))
            or not re.fullmatch("[a-f0-9]{24}", str(item.get("key", "")))):
        return "invalid", 0
    params = {k: str(item.get(k, ""))[:100] for k in ("name", "artist", "album", "source", "id")}
    params["id"] = str(item["id"])
    cover = item.get("cover")
    if (item["source"] == "netease" and isinstance(cover, str) and
            re.fullmatch(r"https://[a-z0-9-]+\.music\.126\.net/[a-zA-Z0-9_/.,%~=-]{1,310}", cover)):
        params["cover"] = cover
    extra = item.get("extra", {})
    if not isinstance(extra, dict):
        return "invalid", 0
    params["extra"] = json.dumps({k: v for k, v in extra.items()
                                  if k in EXTRA and re.fullmatch("[A-Za-z0-9_=.:\\-]{1,128}", str(v))})
    # Fixed route. Filenames, redirects and remote filesystem paths from upstream are ignored.
    stem = sanitize(params["artist"]) + " - " + sanitize(params["name"]) + " [" + item["key"][:12] + "]"
    account = delivery is not None
    for ext in (".mp3", ".flac", ".m4a", ".wav", ".ogg", ".aac", ".webm"):
        target = library / (stem + ext)
        found = _existing(target, account, item.get("duration"))
        if found:
            return _complete(target, item["key"], found, companion_status)
    tmp = library / (".pulse-" + secrets.token_hex(12) + ".part")
    size = 0
    try:
        cap = ACCOUNT_LIMIT if account else MAX
        if shutil.disk_usage(library).free < cap + 64*1024*1024:
            return "storage", 0
        try:
            request = delivery if account else ENGINE + "download?" + urlencode(dict(params, embed="1"))
            with client.open(request, timeout=140) as r:
                length = int(r.headers.get("Content-Length", 0))
                if account:
                    if (r.status != 200 or r.headers.get("Content-Type") != ACCOUNT_MIME
                            or r.headers.get("Content-Range") or r.headers.get("Content-Encoding")
                            or (length and length < 1056)):
                        return "invalid", 0
                    if length:
                        length -= 32
                if length > cap:
                    return "invalid", 0
                start = time.monotonic()
                with tmp.open("xb") as out:
                    for chunk in _audio_chunks(r, account):
                        if not size:
                            ext = suffix(chunk) if len(chunk) >= 16 else ""
                            if not ext:
                                return "invalid", 0
                        size += len(chunk)
                        if size > cap:
                            return "invalid", 0
                        if time.monotonic()-start > 300:
                            return "timeout", 0
                        out.write(chunk)
                    out.flush()
                    os.fsync(out.fileno())
                if size < 1024 or (length and length != size):
                    return "invalid", 0
                if account:
                    if ext != ".mp3" or not _full_mp3(tmp, item.get("duration")):
                        return "invalid", 0
        except HTTPError as exc:
            return _failure_detail(exc), 0
        except TimeoutError:
            return "timeout", 0
        except (ValueError, HTTPException):
            return "invalid", 0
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
            found = _existing(target, account, item.get("duration")) or ("storage", 0)
            return _complete(target, item["key"], found, companion_status)
        return _complete(target, item["key"], ("saved", size), companion_status)
    except (ValueError, OSError):
        return "storage", 0
    finally:
        tmp.unlink(missing_ok=True)


def _failure_detail(error):
    try:
        raw = error.read(1025)
        if not raw or len(raw) > 1024:
            return "unavailable"
        code = json.loads(raw).get("code")
        if isinstance(code, str) and code in QUALITY_FAILURES:
            return code
    except (OSError, ValueError, TypeError, AttributeError):
        pass
    return "unavailable"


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
    capabilities = {"catalog": consent, "audio": "v1", "formats": ["mp3"], "max_bytes": ACCOUNT_LIMIT}
    if companions is not None:
        capabilities["companions"] = True
    claim = call("claim", capabilities, token)
    if "scan" in claim and consent:
        if __package__:
            from . import inventory
        else:
            import inventory
        count = inventory.publish(claim, token, call)
        print("曲库扫描停止" if count is None else "曲库扫描完毕，共处理 %d 首" % count, flush=True)
        return 1
    if "track" not in claim:
        return max(10, min(300, int(claim.get("wait", 30))))
    status = {}
    if "audio" in claim:
        # A refusal, expiry or failed transfer can never switch to a different
        # identity or trigger a second anonymous download.
        try:
            req = _account_request(claim, token)
        except ValueError:
            detail, size = "unavailable", 0
        else:
            detail, size = receive(claim["track"], delivery=req, companion_status=status)
    else:
        detail, size = receive(claim["track"], companion_status=status)
    receipt = {"job": claim["job"], "lease": claim["lease"], "bytes": size, "detail": detail}
    if claim.get("companions") is True:
        receipt.update(status)
    write_atomic(pending, json.dumps(receipt))
    print("任务结果", detail, flush=True)
    if status:
        print("歌词", status["lyrics"], "封面", status["cover"], flush=True)
    return 1


def run():
    os.umask(0o077)
    if companions is None:
        print("未挂载 companions.py，仅接收音频。", flush=True)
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
