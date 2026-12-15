"""Build a private, offline Litz music setup code on the operator's computer."""
import base64
import getpass
import ipaddress
import re
import sys
from urllib.parse import urlsplit


def encode(relay, home, account, secret, gate):
    if not relay and not home:
        raise ValueError("请选择至少一条线路")
    if len(account)>160 or account!=account.strip() or not secret.strip() or len(secret)>1024:
        raise ValueError("音乐账号或密钥格式不正确")
    if (relay and not re.fullmatch(r"[A-Za-z0-9_-]{32,128}",gate)) or (not relay and gate):
        raise ValueError("请核对中转访问码")
    for address, direct in ((relay,False),(home,True)):
        if not address:
            continue
        url=urlsplit(address)
        if (not url.hostname or url.scheme not in ("http","https") or
                any(x in address for x in ("@","#","?","\\","..")) or len(address)>512 or
                any(c.isspace() for c in address) or url.port==0 or address!=address.strip()):
            raise ValueError("请使用规范的音乐服务根地址")
        if url.scheme=="http":
            if not direct or not account or not any(
                ipaddress.ip_address(url.hostname) in ipaddress.ip_network(net)
                for net in ("10.0.0.0/8","172.16.0.0/12","192.168.0.0/16")
            ):
                raise ValueError("HTTP 仅用于家庭局域网 IPv4 和普通音乐账号")
    fields=(relay,home,account,secret,gate)
    if any(not c.isprintable() for f in fields for c in f):
        raise ValueError("配置中含有控制字符")
    text="LITZ-MUSIC/1|"+"|".join(base64.urlsafe_b64encode(f.encode()).decode().rstrip("=") for f in fields)
    if len(text)>2200:
        raise ValueError("配置太长，请手动填写")
    return text


def show():
    import tkinter as tk
    import qrcode

    if not sys.stdin.isatty():
        raise ValueError("请在自己的交互式终端中运行")
    print("可使用其中一条线路。合并两条时应使用同一曲库和同一播放账号。")
    relay=input("中转 HTTPS 地址（可留空） ").strip().rstrip("/")
    home=input("家庭直连地址（可留空） ").strip().rstrip("/")
    account=input("音乐用户名（使用 API 密钥时留空） ").strip()
    secret=getpass.getpass("音乐账号密码或 API 密钥  ")
    gate=getpass.getpass("中转访问码  ") if relay else ""
    code=qrcode.QRCode(error_correction=qrcode.constants.ERROR_CORRECT_M,border=4)
    code.add_data(encode(relay,home,account,secret,gate),optimize=0)
    matrix=code.get_matrix()
    window=tk.Tk()
    window.title("Litz · 飞牛播放配置 · 60 秒后关闭")
    n=len(matrix)
    unit=max(2,min(720,window.winfo_screenheight()-180)//n)
    canvas=tk.Canvas(window,width=n*unit,height=n*unit,bg="white",highlightthickness=0)
    canvas.pack()
    for y,row in enumerate(matrix):
        for x,on in enumerate(row):
            if on:
                canvas.create_rectangle(x*unit,y*unit,(x+1)*unit,(y+1)*unit,fill="#152d28",outline="")
    tk.Label(window,text="请用 Litz 扫码。二维码含凭据，请勿截图或转发。",pady=12).pack()
    window.after(60000,window.destroy)
    window.bind("<Escape>",lambda _:window.destroy())
    window.mainloop()


if __name__=="__main__":
    try:
        show()
    except (KeyboardInterrupt,EOFError):
        pass
    except ImportError:
        sys.exit("请安装 Python 3、Tk 和 qrcode。")
    except Exception:
        sys.exit("无法生成配置码，请检查音乐地址、凭据和本机图形界面。")
