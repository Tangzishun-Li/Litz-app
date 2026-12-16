#!/usr/bin/env bash
# Only a new lab folder. No hosts, accounts or media from a user's network.
set -euo pipefail
[[ $GITHUB_ACTIONS == true && $RUNNER_OS == Linux && $HOSTED_RUNNER == github-hosted ]]
source_root="$PWD"
sandbox=$(mktemp -d "$RUNNER_TEMP/listen.XXXXXXXX")
cp fnos/listen.yaml fnos/client.toml "$sandbox/"
mkdir "$sandbox/relay"
cp fnos/relay/{setup.sh,Caddyfile,server.toml,compose.yaml} "$sandbox/relay/"
cd "$sandbox"
export LITZ_LINK_BIND=127.0.0.1 LITZ_TUNNEL_HOST=bridge
export LITZ_UID=$(id -u) LITZ_GID=$(id -g)
python3 -B "$source_root/qa/listen.py" fixture
sh relay/setup.sh
cp -r relay/to-nas bridge
cat > test.yaml <<'EOF'
services:
  outbound:
    networks: [default, bridge_local]
networks:
  bridge_local:
    external: true
    name: litz-music-relay_default
EOF
nas() { docker compose -f listen.yaml -f test.yaml --profile relay "$@"; }
relay() { docker compose -f relay/compose.yaml "$@"; }
cleanup() {
    local rc=$?
    if ((rc)); then
        relay ps --all
        nas ps --all
        # Show only non-personal startup errors and redact long strings.
        (nas logs --tail=14; relay logs --tail=14) 2>&1 | grep -Ei 'fail|invalid|error|denied|unable|fatal' | sed -E 's/[a-zA-Z0-9_-]{24,}/.../g' || true
    fi
    nas down -v
    relay down -v
}
trap cleanup EXIT
relay config --quiet
nas config --quiet
relay up -d
nas up -d
mkdir synthetic
python3 -m venv "$sandbox/venv"
"$sandbox/venv/bin/pip" install --only-binary=:all: --disable-pip-version-check "$(grep '^psutil==' "$source_root/requirements.txt")"
# Use the already pinned playback image to generate synthetic test media. No user media or network.
docker run --rm --network none --user "$LITZ_UID:$LITZ_GID" --entrypoint ffmpeg \
    -v "$sandbox/synthetic:/out" navidrome/navidrome:0.65.0 -loglevel error \
    -f lavfi -i 'sine=frequency=508:sample_rate=44100:duration=4' \
    -c:a libmp3lame /out/River.mp3 -c:a aac /out/Glass.m4a -c:a flac /out/Cedar.flac \
    -c:a libopus /out/Amber.opus -c:a libvorbis /out/Moon.ogg -c:a pcm_s16le /out/Canyon.wav \
    -c:a libmp3lame -metadata title="Night Ferry" -metadata artist="岸边乐队" -metadata album="海岸录音室" /out/Queued.mp3
media() {
    docker run --rm --network none --user "$LITZ_UID:$LITZ_GID" --entrypoint ffmpeg \
        -v "$sandbox/sleeves:/art" navidrome/navidrome:0.65.0 -loglevel error "$@"
}
media -f lavfi -i 'sine=frequency=330:duration=5' -i /art/Orchard.png \
    -map 0:a -c:a libmp3lame -metadata title=Lagoon -metadata album=Lagoon -metadata artist=Fixture /art/Lagoon.mp3 \
    -map 0:a -map 1:v -c:a libmp3lame -c:v copy -disposition:v:0 attached_pic -id3v2_version 3 \
    -metadata:s:v:0 comment='Cover (front)' -metadata title=Orchard -metadata album=Orchard -metadata artist=Fixture /art/Orchard.mp3
"$sandbox/venv/bin/python" -B "$source_root/qa/listen.py" smoke
# Compare decoded colors. A shared placeholder or a 200 JSON body cannot pass.
for title in Lagoon Orchard; do
    for slot in 0 1 2; do
        media -i "/art/$title$slot.response" -vf scale=1:1 -frames:v 1 -threads 1 -pix_fmt rgb24 -f rawvideo - |
            python3 -c 'import sys
r,g,b=sys.stdin.buffer.read()
assert (b>180 and r<75) if sys.argv[1]=="Lagoon" else (r>180 and b<75)' "$title"
    done
done
echo '文件夹封面与内嵌封面均已按单曲、专辑和专辑编号验证解码颜色，直连和中转逐字节一致。' >> "$GITHUB_STEP_SUMMARY"
echo '已验证派单、飞牛落盘、回执中断后重发、自动索引、六种容器或编码、只读中转、曲库搜索和直连续传到中转的逐字节一致性。' >> "$GITHUB_STEP_SUMMARY"
