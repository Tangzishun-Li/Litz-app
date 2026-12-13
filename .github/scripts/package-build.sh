#!/usr/bin/env bash
# This directory is an artifact allowlist. Never upload the checkout, Gradle state or a key.
set -euo pipefail
test "$GITHUB_ACTIONS" = true
bt=$ANDROID_HOME/build-tools/36.0.0
apks=app/build/outputs/apk
mkdir -p out/test out/release
cp "$apks/release/app-release-unsigned.apk" out/release/app-release-unsigned.apk
cp "$apks/debug/app-debug.apk" out/test/debug.apk
cp "$apks/androidTest/debug/app-debug-androidTest.apk" out/test/tests.apk
cp out/release/app-release-unsigned.apk out/test/release.apk
"$bt/aapt" dump badging out/test/release.apk > "$RUNNER_TEMP/release.txt"
"$bt/aapt" dump badging out/test/debug.apk > "$RUNNER_TEMP/debug.txt"
grep -Eq "^package: name='site[.]litzs[.]pulse' versionCode='[1-9][0-9]+' versionName='[0-9]+[.][0-9]+([.][0-9]+)?'" "$RUNNER_TEMP/release.txt"
grep -Eq "^package: name='site[.]litzs[.]pulse' versionCode='1'" "$RUNNER_TEMP/debug.txt"
if grep -q application-debuggable "$RUNNER_TEMP/release.txt"; then exit 1; fi
if "$bt/apksigner" verify out/test/release.apk >/dev/null 2>&1; then
    echo "::error::The release should be unsigned on the hosted runner"
    exit 1
fi
# All original installation defaults must be blank in every distribution build.
python3 - <<'PY'
from pathlib import Path
import re
matches=list(Path("app/build/generated").glob("**/release/**/BuildConfig.java"))
config=next(p for p in matches if "site/litzs/pulse" in p.as_posix()).read_text()
fields=re.findall(r'PREVIOUS_([A-Z_]+)\s*=\s*"";',config)
if set(fields) != {"HUB","EDGE","RELAY","PC_NAME","LINUX","WINDOWS","BLOG"}:
    raise SystemExit("Nonempty or missing previous installation fields")
PY
printf '%s\n' "$GITHUB_SHA" > out/release/commit.txt
(cd out/release && sha256sum app-release-unsigned.apk > SHA256SUMS)
(cd out/test && sha256sum debug.apk release.apk tests.apk > SHA256SUMS)
printf '## Android\n\n%s\n\n' "$(head -n 1 "$RUNNER_TEMP/release.txt" | cut -d" " -f1-4)" >> "$GITHUB_STEP_SUMMARY"
printf '安装包未签名，个人服务配置为空。只有对应提交全部检查通过后才能进入正式签名。\n\n' >> "$GITHUB_STEP_SUMMARY"
cat out/release/SHA256SUMS >> "$GITHUB_STEP_SUMMARY"
