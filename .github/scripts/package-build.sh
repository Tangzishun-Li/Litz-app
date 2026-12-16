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
python3 - <<'PY'
from zipfile import ZipFile
for kind in ["debug","release","tests"]:
    with ZipFile(f"out/test/{kind}.apk") as apk:
        fixtures=[f for f in apk.namelist() if f.startswith("assets/codec-fixture/")]
        assert len(fixtures)==(6 if kind=="tests" else 0),kind
PY
"$bt/aapt" dump badging out/test/release.apk > "$RUNNER_TEMP/release.txt"
"$bt/aapt" dump badging out/test/debug.apk > "$RUNNER_TEMP/debug.txt"
# Release names stay on the 5.x line. Check the actual manifest, not only Gradle source.
if ! grep -Eq "^package: name='site[.]litzs[.]pulse' versionCode='[1-9][0-9]+' versionName='5[.][0-9]+([.][0-9]+(-(music|reader|interests|rss))?)?'" "$RUNNER_TEMP/release.txt"; then
  echo "::error::Expected site.litzs.pulse with a 5.x or 5.x.y release version"
  exit 1
fi
if grep -Eq "versionName='5[.]2[.]4-" "$RUNNER_TEMP/release.txt"; then
  grep -Eq "^package: .*versionCode='38' versionName='5[.]2[.]4-(music|reader|interests|rss)'" "$RUNNER_TEMP/release.txt"
fi
if grep -Fq "versionName='5.3.0'" "$RUNNER_TEMP/release.txt"; then
  grep -Eq "^package: .*versionCode='39' versionName='5[.]3[.]0'" "$RUNNER_TEMP/release.txt"
fi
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
# Check what will be uploaded as well as what was generated. Assets copied by a
# plugin need not pass through BuildConfig. Never echo private filenames or data.
from zipfile import ZipFile
from pathlib import PurePosixPath
sensitive = {".keystore", ".jks", ".p12", ".pfx", ".pem", ".key", ".ppk", ".kdbx"}
private_names = {"device-profile.json", "hub.json", "reporter.json", "pair.txt",
                 "auth.json", "signing.properties", "keystore.properties", "local.properties",
                 "id_ed25519", "id_rsa", "id_ecdsa"}
def local_state(entry):
    item = PurePosixPath(entry.replace("\\", "/").lower())
    return (item.suffix in sensitive or item.name in private_names or
            item.name == ".env" or item.name.startswith(".env.") or
            bool(set(item.parts) & {"phone-state", "shared_prefs", ".ssh", "library-v1"}))
if not all(map(local_state, ["assets/nas/pair.txt", "res/raw/server.P12", "assets/.env.local",
                             "assets/phone-state/backup.json", "assets/.ssh/config"])) or local_state("assets/library/north.epub"):
    raise SystemExit("Package privacy rule is broken")
for package in ("release", "debug", "tests"):
    with ZipFile(f"out/test/{package}.apk") as archive:
        if any(map(local_state, archive.namelist())):
            raise SystemExit("Unexpected local state or private key file in " + package + " APK")
PY
printf '%s\n' "$GITHUB_SHA" > out/release/commit.txt
(cd out/release && sha256sum app-release-unsigned.apk > SHA256SUMS)
(cd out/test && sha256sum debug.apk release.apk tests.apk > SHA256SUMS)
printf '## Android\n\n%s\n\n' "$(head -n 1 "$RUNNER_TEMP/release.txt" | cut -d" " -f1-4)" >> "$GITHUB_STEP_SUMMARY"
printf '安装包未签名，个人服务配置为空。只有对应提交全部检查通过后才能进入正式签名。\n\n' >> "$GITHUB_STEP_SUMMARY"
cat out/release/SHA256SUMS >> "$GITHUB_STEP_SUMMARY"
