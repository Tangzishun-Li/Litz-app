#!/bin/sh
# Creates unique secrets for one NAS. Copy only the two files in to-nas/ to the NAS.
set -eu
cd "$(dirname "$0")"
umask 077
if [ -e private ] || [ -e to-nas ]; then
    echo 'Already configured. No key was changed.' >&2
    exit 1
fi
command -v openssl >/dev/null
mkdir private to-nas
if [ ! -e .env ]; then
    printf 'LITZ_UID=%s\nLITZ_GID=%s\n' "$(id -u)" "$(id -g)" > .env
fi
openssl req -x509 -newkey rsa:3072 -nodes -days 825 \
    -subj '/CN=litz-music-bridge' -addext 'subjectAltName=DNS:litz-music-bridge' \
    -keyout private/server.key -out private/server.crt 2>/dev/null
openssl rand -hex 32 > private/link.token
printf 'LITZ_MUSIC_GATE=%s\n' "$(openssl rand -hex 32)" > private/gate.env
cp private/link.token private/server.crt to-nas/
echo 'Ready. Keep private/ on this server. Send only the contents of to-nas/ to your NAS.'
