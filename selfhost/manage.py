"""Run interactively in the container. Credentials are never printed by the daemon."""
import argparse
import base64
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import secrets
import sqlite3
import sys
import tempfile
import time

from device_access import DeviceAccess
import desktop


def state_dir():
    path = Path(os.environ.get("LITZ_STATE", "/data"))
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    return path


def atomic(target, raw):
    with tempfile.NamedTemporaryFile("wb", dir=target.parent, delete=False) as out:
        temp = Path(out.name)
        out.write(raw)
        out.flush()
        os.fsync(out.fileno())
    try:
        os.replace(temp, target)
    finally:
        temp.unlink(missing_ok=True)


def digest(value):
    return hashlib.sha256(value.encode("ascii")).hexdigest()


def pair(root, replace=False):
    access = DeviceAccess(root, root, "hub")
    with closing(sqlite3.connect(access.db, timeout=3)) as db, db:
        db.execute("BEGIN IMMEDIATE")
        old = json.loads(access.policy.read_text()) if access.policy.exists() else {}
        bound = db.execute("SELECT 1 FROM binding WHERE generation=?", (old.get("generation"),)).fetchone()
        if bound and not replace:
            raise ValueError("已有手机绑定。如需让旧手机失效，请使用 pair --replace")
        code = base64.b32encode(secrets.token_bytes(15)).decode()
        policy = dict(mode="pinned", generation=secrets.token_hex(16), expires=int(time.time())+900,
                      code_hash=digest(code))
        atomic(access.policy, json.dumps(policy).encode("ascii"))
    return code


def revoke(root):
    access = DeviceAccess(root, root, "hub")
    with closing(sqlite3.connect(access.db, timeout=3)) as db, db:
        db.execute("BEGIN IMMEDIATE")
        atomic(access.policy, b'{"mode":"disabled"}')


def backup_token(root):
    raw = secrets.token_urlsafe(36)
    atomic(root/"backup.sha256", digest(raw).encode("ascii"))
    return raw


def import_config(root, kind, data):
    # Never save unrecognized fields or echo exception text containing private input.
    from collection_service import Problem
    from feeds import secure
    from gateway import codex_record
    try:
        if len(data) > 65536:
            raise ValueError
        obj = json.loads(data.decode("utf-8-sig"))
        if not isinstance(obj, dict):
            raise ValueError
        if kind == "rss":
            required = {"base", "user", "password"}
            if not required <= obj.keys() <= required | {"bili", "refresh", "refreshToken"}:
                raise ValueError
            if any(not isinstance(v, str) or not v.strip() or not v.isprintable() or len(v)>4096 for v in obj.values()):
                raise ValueError
            for key in ("base","refresh","bili"):
                if key in obj:
                    obj[key] = secure(obj[key])
            if "refreshToken" in obj and ("refresh" not in obj or not obj["refreshToken"].isascii()):
                raise ValueError
        elif kind == "codex":
            obj = {"version":1,"subscriptions":[codex_record(obj)]}
        else:
            raise ValueError
        packed = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        if len(packed) > 65536:
            raise ValueError
    except (ValueError, KeyError, IndexError, TypeError, AttributeError, RecursionError, OverflowError, Problem):
        raise ValueError("配置无效或已过期，未修改服务器数据。") from None
    atomic(root/(kind+".json"), packed)


def main():
    os.umask(0o077)
    cli = argparse.ArgumentParser()
    cli.add_argument("action", choices=["pair", "revoke", "backup-token", "backup-revoke",
                                        "desktop-search-on", "desktop-search-off",
                                        "desktop-play-on", "desktop-play-off", "desktop-nas-on", "desktop-nas-off",
                                        "desktop-token", "desktop-revoke", "desktop-netease-on", "desktop-netease-off", "library-token", "library-revoke",
                                        "audit", "import-rss", "import-codex"])
    cli.add_argument("--replace", action="store_true")
    cli.add_argument("--device")
    args = cli.parse_args()
    root = state_dir()
    if args.action.startswith("import-"):
        try:
            import_config(root, args.action[7:], sys.stdin.buffer.read(65537))
        except ValueError as error:
            raise SystemExit(str(error))
        print("配置已导入，下一次查询生效。")
    elif args.action == "pair":
        try:
            token = pair(root, args.replace)
        except ValueError as error:
            raise SystemExit(str(error))
        print("配对码有效 15 分钟，手机只能使用一次，请勿分享。")
        print("-".join(token[i:i+4] for i in range(0, len(token), 4)))
    elif args.action == "backup-token":
        print("此令牌只能读写加密备份，之前的备份令牌已失效。请安全保存。")
        print(backup_token(root))
    elif args.action == "desktop-nas-on":
        import desktop_music
        from collection_service import Library
        from music_shelf import Problem
        try:
            desktop_music.allow_nas(root, Library(root / "collection.sqlite3"), args.device)
        except (Problem, ValueError, OSError):
            raise SystemExit("请先绑定网易云和飞牛接收端，并用 --device 指定已有歌单权限的 v2 电脑。")
        print("已为指定电脑开启当前网易云歌单的飞牛入库权限。更换电脑、账号或接收端须重新授权。")
    elif args.action == "desktop-nas-off":
        import desktop_music
        desktop_music.disable_nas(root)
        print("已撤销桌面飞牛入库权限。已有任务和自动入库设置保持不变。")
    elif args.action == "desktop-search-on":
        import desktop_catalog
        from collection_service import Library
        from music_shelf import Problem
        try:
            desktop_catalog.allow(root, Library(root / "collection.sqlite3"), args.device)
        except (Problem, ValueError, OSError):
            raise SystemExit("请用 --device 指定已获当前网易云歌单权限的 v2 桌面设备。")
        print("已为指定桌面开启多平台搜歌。播放和飞牛入库仍需分别授权。")
    elif args.action == "desktop-search-off":
        import desktop_catalog
        desktop_catalog.disable(root)
        print("已关闭桌面多平台搜歌，原有歌单权限保持不变。")
    elif args.action == "desktop-play-on":
        import desktop_music
        from collection_service import Library
        from music_shelf import Problem
        try:
            desktop_music.allow_playback(root, Library(root / "collection.sqlite3"), args.device)
        except (Problem, ValueError, OSError):
            raise SystemExit("请用 --device 指定已获当前网易云歌单权限的 v2 桌面设备。")
        print("已为指定桌面和当前绑定账号开启在线播放，原先的播放授权已失效。")
    elif args.action == "desktop-play-off":
        import desktop_music
        desktop_music.disable_playback(root)
        print("已关闭桌面在线播放，歌单权限保持不变。")
    elif args.action in ("desktop-netease-on", "desktop-netease-off"):
        import desktop_music
        if args.action == "desktop-netease-on":
            from collection_service import Library
            from music_shelf import Problem
            try:
                desktop_music.allow(root, Library(root / "collection.sqlite3"))
            except Problem:
                raise SystemExit("请先配对桌面并确认网易云登录。")
            print("已为当前桌面和当前网易云账号开启歌单只读访问。")
        else:
            desktop_music.disable(root)
            print("已关闭桌面网易云歌单访问。")
    elif args.action == "desktop-token":
        token = desktop.issue(root)
        print("仅供 Mac 读取状态。旧的 Mac 令牌及待用配对码已失效。请勿分享或截图。")
        print(token)
    elif args.action == "desktop-revoke":
        try:
            desktop.revoke(root)
        except (OSError, ValueError):
            raise SystemExit("撤销桌面访问失败，请稍后重试。")
        print("已撤销 Mac 访问及待用配对码，手机绑定不受影响。")
    elif args.action == "library-token":
        key=secrets.token_hex(32)
        atomic(root/"library-copy.sha256",digest(key).encode("ascii"))
        print("仅允许拉取密文和确认异地副本。原复制令牌已失效，请安全保管。")
        print(key)
    elif args.action == "library-revoke":
        (root/"library-copy.sha256").unlink(missing_ok=True)
        print("已停用书库复制，已有数据仍保留。")
    elif args.action == "revoke":
        revoke(root)
        print("手机访问已停用。设备上报和独立的备份令牌不受影响。")
    elif args.action == "backup-revoke":
        (root/"backup.sha256").unlink(missing_ok=True)
        print("已停用备份访问，原备份仍然保留。")
    else:
        with closing(sqlite3.connect(DeviceAccess(root, root, "hub").db)) as db:
            for row in db.execute("SELECT event,SUM(total),MAX(last) FROM audit GROUP BY event"):
                print(row[0], row[1], time.strftime("%Y-%m-%d %H:%M UTC",time.gmtime(row[2])))


if __name__ == "__main__":
    main()
