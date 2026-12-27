"""NetEase download quality capabilities and validation.

Quality is only advertised from the pinned music backend's account probe
(``/music/settings``), the paired receiver's declared formats/size capability,
and the same public rights/non-preview gate used by automatic downloads.
"""
import json
import re

AUTO = "auto"
MANUAL = ("standard", "higher", "high")
VALUES = (AUTO,) + MANUAL
LABELS = {
    AUTO: "自动",
    "standard": "标准音质 128k",
    "higher": "较高品质 192k",
    "high": "高品质 320k",
}
FORMATS = {"standard": "mp3", "higher": "mp3", "high": "mp3"}
BITRATES = {"standard": 128000, "higher": 192000, "high": 320000}
ESTIMATE_KBPS = {"standard": 128, "higher": 192, "high": 320}
MAX_DURATION = {"standard": 900, "higher": 360, "high": 360}
QUALITY_ORDER = {"standard": 1, "higher": 2, "high": 3}
DEFAULT_MAX_BYTES = 24 << 20
MAX_ID3_BYTES = 12 << 20  # fnos/companions.py MAX_TAG, including the 10-byte header
OVERHEAD_BYTES = 1 << 20
MIN_BYTES = 1024
RECEIVER_FORMATS = ("mp3",)
CONTENT_TYPES = {"mp3": ("audio/mpeg", "audio/mp3")}

REASON_CODES = {
    "upstream_unavailable": "quality_unsupported",
    "account_unavailable": "quality_unavailable",
    "receiver_format": "quality_receiver",
    "receiver_limit": "quality_limit",
    "track_rights": "quality_rights",
    "track_paid": "quality_paid",
    "track_preview": "quality_preview",
    "track_limit": "quality_limit",
    "track_unavailable": "quality_unavailable",
    "track_upstream": "quality_upstream",
}


def normalize_formats(value):
    if isinstance(value, list) and value and all(
            isinstance(item, str) and item in RECEIVER_FORMATS for item in value):
        ordered = tuple(item for item in RECEIVER_FORMATS if item in value)
        if ordered:
            return ordered
    return ("mp3",)


def normalize_max_bytes(value):
    if type(value) is int and MIN_BYTES <= value <= DEFAULT_MAX_BYTES:
        return value
    return DEFAULT_MAX_BYTES


def max_duration(value, max_bytes):
    if value not in ESTIMATE_KBPS:
        return 0
    usable = max(0, max_bytes - OVERHEAD_BYTES)
    seconds = usable * 8 // (ESTIMATE_KBPS[value] * 1000)
    return max(0, min(MAX_DURATION[value], seconds))


def _clean_warning(value):
    if not isinstance(value, str):
        return ""
    text = " ".join(value.split())
    text = re.sub(r"[\x00-\x1f\x7f]", "", text)
    return text[:160]


def parse_settings(payload):
    """Parse only bounded, known fields from the pinned backend /music/settings."""
    if not isinstance(payload, dict):
        raise ValueError("settings")
    options_map = payload.get("audioQualityOptions")
    if not isinstance(options_map, dict) or not isinstance(options_map.get("netease"), list):
        raise ValueError("settings")
    available = []
    for item in options_map["netease"]:
        if not isinstance(item, dict):
            raise ValueError("settings")
        value = item.get("value")
        if not isinstance(value, str):
            raise ValueError("settings")
        if value in MANUAL and value not in available:
            available.append(value)
    warnings = payload.get("audioQualityWarnings")
    warning = _clean_warning(warnings.get("netease")) if isinstance(warnings, dict) else ""
    return {"options": available, "warning": warning}


def capabilities(upstream=None, error="", receiver_formats=("mp3",), receiver_max=DEFAULT_MAX_BYTES,
                 warning=""):
    formats = normalize_formats(list(receiver_formats) if not isinstance(receiver_formats, str)
                                else receiver_formats)
    max_bytes = normalize_max_bytes(receiver_max)
    warning = _clean_warning(warning)
    raw_options = []
    if upstream is not None and not error:
        raw_options = upstream.get("options", []) if isinstance(upstream, dict) else []
        if not warning and isinstance(upstream, dict):
            warning = _clean_warning(upstream.get("warning", ""))
        if not isinstance(raw_options, list):
            raw_options = []
        raw_options = [value for value in raw_options if value in MANUAL]
    available_account = set(raw_options)
    if error or upstream is None or (warning and not raw_options):
        manual = False
        note = "当前音乐服务未声明可用音质能力，仅可按自动档入库"
    else:
        manual = True
        note = "" if available_account else "当前网易云账号未验证到可选的下载音质，仅可按自动档入库"

    options = [{
        "value": AUTO,
        "label": LABELS[AUTO],
        "detail": "由服务按当前账号权益与接收端资源自动选择；默认任务和歌单任务保持自动档，不会升档。",
        "available": True,
        "reason": "",
        "reasonText": "",
        "maxDuration": 900,
        "maxBytes": max_bytes,
        "format": "",
    }]
    for value in MANUAL:
        fmt = FORMATS[value]
        detail = {
            "standard": "MP3 128 kbps",
            "higher": "MP3 192 kbps",
            "high": "MP3 320 kbps",
        }[value]
        limit = max_duration(value, max_bytes)
        reason = ""
        reason_text = ""
        if not manual:
            reason = "upstream_unavailable"
            reason_text = "当前音乐服务未声明音质能力，不能手动选档；可改用自动档"
        elif value not in available_account:
            reason = "account_unavailable"
            reason_text = "当前网易云账号未验证此音质档位"
        elif fmt not in formats:
            reason = "receiver_format"
            reason_text = "飞牛接收端未声明支持并校验 " + fmt.upper() + " 格式"
        elif limit < 1:
            reason = "receiver_limit"
            reason_text = "飞牛接收端声明的文件大小上限不足以容纳该档位"
        options.append({
            "value": value,
            "label": LABELS[value],
            "detail": detail,
            "available": not reason,
            "reason": reason,
            "reasonText": reason_text,
            "maxDuration": limit,
            "maxBytes": max_bytes,
            "format": fmt,
        })
    return {
        "version": 1,
        "source": "netease",
        "manual": manual,
        "perSong": True,
        "note": note,
        "options": options,
        "receiver": {"formats": list(formats), "maxBytes": max_bytes},
        "account": {"checked": bool(manual),
                    "warning": "上游音质探测返回了限制提示，已按可验证档位处理" if warning else ""},
    }


def option_for(snapshot, value):
    if not isinstance(snapshot, dict):
        return None
    for option in snapshot.get("options", []):
        if isinstance(option, dict) and option.get("value") == value:
            return option
    return None


def problem_code(snapshot, value):
    option = option_for(snapshot, value)
    if option is None:
        return "quality_invalid"
    return REASON_CODES.get(option.get("reason", ""), "quality_unavailable")


def track_problem(snapshot, quality, duration):
    """Returns a problem code when this track cannot use the requested tier."""
    if quality not in MANUAL:
        return ""
    option = option_for(snapshot, quality)
    if option is None:
        return "quality_invalid"
    if not option.get("available"):
        return problem_code(snapshot, quality)
    if type(duration) is not int or duration < 1:
        return "quality_limit"
    if duration > option.get("maxDuration", 0):
        return "quality_limit"
    return ""


def mirror_tiers(snapshot, duration):
    """Explicitly supported MP3 tiers, best first, before per-song authorization."""
    if snapshot.get("manual") is not True:
        return (), "quality_unsupported"
    candidates = []
    reason = "quality_unavailable"
    for tier in reversed(MANUAL):
        problem = track_problem(snapshot, tier, duration)
        if not problem:
            candidates.append(tier)
        elif problem in ("quality_limit", "quality_receiver"):
            reason = problem
    return tuple(candidates), "" if candidates else reason


def note_for(quality, actual):
    quality = quality if quality in VALUES else AUTO
    if actual in QUALITY_ORDER:
        if quality == AUTO:
            return "自动档：实际 " + LABELS[actual]
        if actual != quality:
            if QUALITY_ORDER[actual] > QUALITY_ORDER[quality]:
                return "已升档：所选 " + LABELS[quality] + "，实际 " + LABELS[actual]
            return "已降档：所选 " + LABELS[quality] + "，实际 " + LABELS[actual]
        return "实际 " + LABELS[actual]
    if quality == AUTO:
        return "自动档"
    return "所选 " + LABELS[quality]


def mp3_quality(bitrate):
    if type(bitrate) is not int:
        return ""
    if bitrate >= 320000:
        return "high"
    if bitrate >= 192000:
        return "higher"
    if bitrate >= 128000:
        return "standard"
    return ""


_MPEG1_L3 = (0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
_MPEG2_L3 = (0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
_RATES = {3: (44100, 48000, 32000, 0), 2: (22050, 24000, 16000, 0),
          0: (11025, 12000, 8000, 0)}


def _mp3_header(data, pos):
    if pos + 4 > len(data):
        return None
    b0, b1, b2, _ = data[pos:pos + 4]
    if b0 != 0xFF or (b1 & 0xE0) != 0xE0:
        return None
    version = (b1 >> 3) & 3
    layer = (b1 >> 1) & 3
    if version == 1 or layer != 1:
        return None
    index, rate_index = b2 >> 4, (b2 >> 2) & 3
    table = _MPEG1_L3 if version == 3 else _MPEG2_L3
    bitrate = table[index] * 1000
    rate = _RATES[version][rate_index]
    if not bitrate or not rate:
        return None
    padding = (b2 >> 1) & 1
    length = (144 * bitrate // rate + padding) if version == 3 else (
        72 * bitrate // rate + padding)
    return bitrate, length, rate


def _audio_offset(data):
    if data[:3] != b"ID3":
        return 0
    if len(data) < 10 or data[3] not in (2, 3, 4) or any(v >= 128 for v in data[6:10]):
        return None
    offset = 10 + sum(b << shift for b, shift in zip(data[6:10], (21, 14, 7, 0)))
    if offset > MAX_ID3_BYTES:
        return None
    if data[3] == 4 and data[5] & 0x10:
        offset += 10
    return offset


def mirror_quality(data, duration, tiers):
    """Validate every frame before delivery, matching the receiver's MPEG-1 Layer III clock."""
    if type(duration) is not int or not 1 <= duration <= 900 or not MIN_BYTES <= len(data) <= DEFAULT_MAX_BYTES:
        return "", "quality_limit"
    pos = _audio_offset(data)
    if pos is None:
        return "", "quality_format"
    end = len(data) - (128 if data[-128:-125] == b"TAG" else 0)
    allowed = {BITRATES[tier] for tier in tiers}
    elapsed = weighted = 0
    while pos < end:
        header = _mp3_header(data, pos)
        if not header or data[pos + 1] & 0xfe != 0xfa:
            return "", "quality_format"
        bitrate, length, rate = header
        if pos + length > end:
            return "", "quality_format"
        if bitrate not in allowed:
            return "", "quality_rights"
        seconds = 1152 / rate
        elapsed += seconds
        weighted += seconds * bitrate
        pos += length
    if pos != end or not elapsed or abs(elapsed - duration) > min(1.5, duration * 0.1):
        return "", "quality_format"
    # The duration-weighted tier is for display only. Every frame above has
    # already passed the exact grant, including frames after the initial peek.
    mean = round(weighted / elapsed)
    return max((q for q in tiers if BITRATES[q] <= mean), key=BITRATES.get), ""


def mp3_bitrate(data):
    """Legacy display estimate from the first valid frames. Never use as a grant."""
    if not isinstance(data, (bytes, bytearray)) or len(data) < 4:
        return None
    offset = _audio_offset(data)
    if offset is None:
        return None
    end = min(len(data), offset + 4096)
    for start in range(offset, max(offset, end - 3)):
        first = _mp3_header(data, start)
        if first is None:
            continue
        bitrates = []
        pos = start
        for _ in range(8):
            header = _mp3_header(data, pos)
            if header is None:
                break
            bitrate, length, _ = header
            if length <= 0 or pos + length > len(data):
                break
            bitrates.append(bitrate)
            pos += length
            if pos >= len(data):
                break
        if len(bitrates) >= 2:
            return min(bitrates)
    return None


def inspect_audio(prefix):
    """Identify the actual delivered format/tier from the leading bytes."""
    if not isinstance(prefix, (bytes, bytearray)) or len(prefix) < 4:
        return None
    if prefix[:4] == b"fLaC":
        return {"format": "flac", "quality": "", "bitrate": 0}
    bitrate = mp3_bitrate(prefix)
    quality = mp3_quality(bitrate) if bitrate else ""
    if not quality:
        return None
    return {"format": "mp3", "quality": quality, "bitrate": bitrate}


def prefix_size(data):
    """Include the bounded ID3 tag and enough room for two complete frames."""
    offset = _audio_offset(data)
    return max(65536, offset + 4096) if offset is not None else 0
