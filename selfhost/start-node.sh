#!/bin/sh
set -eu
cd "$(dirname "$0")"
envdir="$HOME/.litz-node/venv"
umask 077
if [ ! -x "$envdir/bin/python" ]; then
    python3 -m venv "$envdir" || {
        printf '%s\n' '需要 Python 3.10 或更新版本。Ubuntu 或 Debian 可先安装 python3 和 python3-venv。'
        exit 1
    }
fi
if ! "$envdir/bin/python" -c 'import sys,psutil;sys.exit(int(psutil.__version__!="7.2.2"))' 2>/dev/null; then
    "$envdir/bin/python" -m pip install --disable-pip-version-check --only-binary=:all: psutil==7.2.2
fi
exec "$envdir/bin/python" monitor_node.py "$@"
