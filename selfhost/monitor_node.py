"""Interactive, outbound-only sampler. Run as the user being monitored. No service installation."""
import argparse
import getpass
from http.client import HTTPException
import json
import os
from pathlib import Path
import re
import time
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import Request

from sampler import http, samples

ROOT = Path(os.environ.get("LITZ_NODE", Path.home() / ".litz-node"))


def endpoint(value):
    base = value.strip().rstrip("/").removesuffix("/pulse-edge")
    url = urlsplit(base)
    if not (url.scheme == "https" and url.hostname and not url.username and not url.password
            and not url.query and not url.fragment and not re.search(r"[\s\\]", base)):
        raise ValueError("请输入服务器的 HTTPS 地址")
    return base + "/pulse-edge/agent/"


def call(url, data, token=None):
    headers = {"Content-Type": "application/json", "User-Agent": "LitzMonitor/5.0"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = Request(url, data=json.dumps(data).encode(), headers=headers)
    with http.open(req, timeout=10) as r:
        return json.loads(r.read(4096))


def discover(state):
    if state.exists():
        obj = json.loads(state.read_text("utf8"))
        if not re.fullmatch("[a-f0-9]{64}", obj["token"]):
            raise ValueError("绑定文件异常，请重新绑定")
        return endpoint(obj["server"]), obj["token"]
    base = input("手机显示的服务器地址（https://…） ").strip()
    target = endpoint(base)
    code = "".join(getpass.getpass("主机 20 位配对码（输入时隐藏） ").split()).replace("-", "").upper()
    if not re.fullmatch("[A-Z2-7]{20}", code):
        raise ValueError("请输入 20 位主机配对码")
    temp = state.with_suffix(".new")
    try:
        with temp.open("x", encoding="utf8") as stream:
            token = call(target+"join", {"code":code, "kind":"node"})["token"]
            if not re.fullmatch("[a-f0-9]{64}", token):
                raise ValueError("无效配对响应")
            json.dump({"server":base,"token":token}, stream)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temp, state)
    except FileExistsError:
        raise ValueError("请检查是否已有采集器在配对")
    except BaseException:
        temp.unlink(missing_ok=True)
        raise
    return target, token


def main():
    parser = argparse.ArgumentParser()
    options = parser.add_mutually_exclusive_group()
    options.add_argument("--once", action="store_true", help="只上传一次")
    options.add_argument("--forget", action="store_true", help="移除本机上报凭据，手机上仍需解除设备")
    parser.add_argument("--processes",action="store_true",help="仅在绑定手机请求时统计程序名、内存和 CPU")
    args = parser.parse_args()
    os.umask(0o077)
    ROOT.mkdir(exist_ok=True, parents=True, mode=0o700)
    state = ROOT / "node.json"
    if args.forget:
        state.unlink(missing_ok=True)
        print("已移除本机凭据。请在手机解除旧设备。")
        return
    target, token = discover(state)
    if not args.once:
        print("正在采集系统资源占用。按 Ctrl+C 结束。")
    retry = 0
    for sample in samples():
        try:
            if args.processes:
                sample["manualProcesses"]=True
            receipt=call(target+"report",sample,token)
            if receipt.get("ok") is not True:
                raise ValueError("服务器未确认")
            key=receipt.get("processRequest","")
            if args.processes and isinstance(key,str) and re.fullmatch("[a-f0-9]{32}",key):
                try:
                    from process_stats import probe
                    call(target+"process",dict(request=key,report=probe()),token)
                except Exception:
                    print("本次进程摘要未发送，常规采样将继续。")
            if args.once:
                print("已上报一次，采集器退出。")
                return
            if retry:
                print("上报已恢复。")
            retry = 0
        except (OSError, ValueError, HTTPException) as e:
            if isinstance(e, HTTPError) and e.code in (401, 403):
                raise ValueError("主机授权已失效。请先解除旧设备，再使用 --forget 重新配对")
            if args.once:
                raise
            if not retry:
                print("暂时无法上报，将自动重试。")
            retry = min(180, max(10, retry*2))
            time.sleep(retry)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("已停止。")
    except ValueError as e:
        raise SystemExit(str(e) if type(e) is ValueError and str(e)[:1] in "请主无绑服" else "配置或响应无效")
    except (OSError, HTTPException, KeyError, TypeError, AttributeError, EOFError):
        raise SystemExit("未能上报。请检查服务器地址、网络、目录权限和配对码有效期。")
