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
python3 -B "$source_root/qa/listen.py" smoke
echo '已验证临时曲库、只读中转、歌单、检索和两条播放通道的字节范围。' >> "$GITHUB_STEP_SUMMARY"
