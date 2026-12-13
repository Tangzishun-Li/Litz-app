"""Create locked-down replica settings without passing credentials on the command line."""
import getpass
import grp
import json
import os
from pathlib import Path
import re
import tempfile
from urllib.parse import urlsplit

def main():
    os.umask(0o077)
    dst=Path("/etc/litz-library/replica.json")
    server=input("主服务器内容接口 (https://…/pulse-edge)  ").strip().rstrip("/")
    u=urlsplit(server)
    if u.scheme!="https" or not u.hostname or u.username is not None or u.query or u.fragment:
        raise SystemExit("请输入有效的 HTTPS 地址")
    key=getpass.getpass("独立复制令牌  ").strip()
    if not re.fullmatch("[0-9a-f]{64}",key):
        raise SystemExit("复制令牌格式有误")
    group=grp.getgrnam("litz-library").gr_gid
    with tempfile.NamedTemporaryFile("w",dir=dst.parent,delete=False) as f:
        json.dump(dict(server=server, token=key, data="/var/lib/litz-library"),f)
        os.fchown(f.fileno(),0,group)
        os.fchmod(f.fileno(),0o640)
    os.replace(f.name,dst)

if __name__=="__main__":
    main()
