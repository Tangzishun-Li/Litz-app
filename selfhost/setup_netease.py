"""One-time owner-side provisioning. Run on the host, never from the gateway."""
import argparse
import getpass
import json
import os
from pathlib import Path
import re
import secrets
import stat
import sys
import warnings

from music_shelf import Problem, check
from netease_session import MusicBackend, credentials


def provision(backend, path, initial, prompt):
    # The setup token is scoped to a single upstream process. Refuse an
    # unauthenticated backend, accidental reset or an unexpected protocol.
    try:
        backend.read()
    except Problem as error:
        if error.code not in ("netease_setup", "netease_admin"):
            raise
        check(initial == (error.code == "netease_setup"), 409, "setup_mode")
    else:
        raise Problem(409, "auth_required")
    directory = path.parent.stat()
    check(stat.S_ISDIR(directory.st_mode) and not stat.S_IMODE(directory.st_mode) & 0o077, 400, "private_dir")
    check(not path.exists() and not path.is_symlink(), 409, "exists")
    if initial:
        check(backend.host in ("127.0.0.1", "::1", "localhost"), 400, "local_setup")
        token = prompt("本次启动的一次性初始化令牌（隐藏） ").strip()
        check(re.fullmatch("[A-Za-z0-9_-]{32}", token), 400, "token")
        admin = dict(username="litz-owner", password=secrets.token_urlsafe(36))
    else:
        admin = dict(username=prompt("已有管理用户名（隐藏） ").strip(), password=prompt("管理密码（隐藏） "))
        check(all(v.strip() and v.isprintable() for v in admin.values()), 400, "credentials")
        backend.login(admin)
        backend.read()
    # For first setup persist the generated credentials before the only write.
    # If the response is lost, the owner can verify with this exact same file.
    packed = json.dumps(admin, ensure_ascii=False).encode()
    check(len(packed) <= 2048, 400, "credentials")
    with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "wb") as stream:
        stream.write(packed)
        stream.flush()
        os.fsync(stream.fileno())
    if initial:
        backend._send("setup", dict(admin, setup_token=token, password_confirm=admin["password"]), login=True)
        backend.login(admin)
        backend.read()


def main():
    cli = argparse.ArgumentParser(description="仅在本机为已隔离的音乐服务配置手机授权")
    cli.add_argument("mode", choices=["init", "existing", "check"])
    cli.add_argument("--port", type=int, required=True)
    cli.add_argument("--file", type=Path, default=Path("private/netease-admin.json"))
    args = cli.parse_args()
    os.umask(0o077)
    warnings.simplefilter("error", getpass.GetPassWarning)
    path = args.file.absolute()
    try:
        backend = MusicBackend("http://127.0.0.1:" + str(args.port) + "/music/")
        if args.mode == "check":
            backend.login(credentials(str(path)))
            backend.read()
        else:
            check(sys.stdin.isatty() and sys.stderr.isatty(), 400, "terminal")
            provision(backend, path, args.mode == "init", getpass.getpass)
    except (Problem, OSError, ValueError, EOFError, KeyboardInterrupt, getpass.GetPassWarning) as error:
        hint = {
            "setup_mode": "初始化状态与所选模式不符，已有管理账号请使用 existing。",
            "private_dir": "请先创建仅所有者可访问的私有目录。",
            "exists": "不会覆盖现有配置，请使用 check 核对。",
            "auth_required": "音乐服务未启用管理鉴权，已拒绝连接。",
            "terminal": "请在交互终端运行。",
            "token": "请使用本次启动的一次性令牌。",
        }.get(getattr(error, "code", ""), "请核对当前进程、端口和凭据。如已生成文件，先用 check 复核。")
        raise SystemExit(hint) from None
    print("已核验本机音乐服务管理权限。请只将私有文件只读提供给网关。")


if __name__ == "__main__":
    main()
