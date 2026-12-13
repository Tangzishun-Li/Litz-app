#!/usr/bin/env bash
# Only run on the disposable GitHub-hosted Ubuntu runner. No production key or service.
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$HOSTED_RUNNER" == github-hosted && "$RUNNER_OS" == Linux ]]
test -c /dev/kvm
if [[ ! -w /dev/kvm ]]; then
    sudo chown "$(id -un)" /dev/kvm
fi
work=$(mktemp -d "$RUNNER_TEMP/litz-launch.XXXXXXXX")
export ANDROID_AVD_HOME="$work/avd"
export ANDROID_SERIAL=emulator-5582
mkdir -p "$ANDROID_AVD_HOME"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/emulator:$PATH"
tools=$ANDROID_HOME/build-tools/36.0.0
image='system-images;android-35;default;x86_64'
sdkmanager "platform-tools" "emulator" "$image" >/dev/null
echo no | avdmanager create avd --name LitzLaunch --package "$image" >/dev/null

# Use a fresh test certificate for the app and the instrumentation. Keep both
# APKs inside the temporary runner. Neither the key nor the packages are uploaded.
export LAUNCH_PASS
LAUNCH_PASS=$(openssl rand -hex 24)
keytool -genkeypair -storetype PKCS12 -keystore "$work/lab.p12" -storepass:env LAUNCH_PASS \
    -keyalg RSA -keysize 2048 -alias lab -validity 2 -dname "CN=Launch Test" -noprompt
"$tools/zipalign" -P 16 -f 4 app/build/outputs/apk/release/app-release-unsigned.apk "$work/aligned.apk"
sign_lab() {
    "$tools/apksigner" sign --ks "$work/lab.p12" --ks-pass env:LAUNCH_PASS \
        --v4-signing-enabled false --out "$work/$1.apk" "$2"
}
sign_lab app "$work/aligned.apk"
sign_lab tests app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
unset LAUNCH_PASS
adb start-server
emulator -avd LitzLaunch -port 5582 -no-window -no-snapshot -no-boot-anim -no-audio \
    -gpu swangle -feature -Vulkan -cores 2 -memory 2600 -accel on -no-metrics > "$work/boot.log" 2>&1 &
emulator_pid=$!
trap 'timeout 10 adb emu kill >/dev/null 2>&1 || true' EXIT
for attempt in {1..120}; do
    if ! kill -0 "$emulator_pid" 2>/dev/null; then
        tail -n 10 "$work/boot.log"
        exit 1
    fi
    if [[ "$(timeout 5 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; then
        break
    fi
    sleep 2
done
[[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" == 1 ]]
adb emu avd name > "$work/avd-name"
grep -q '^LitzLaunch' "$work/avd-name"
adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell wm dismiss-keyguard
adb shell wm size 864x1840
adb shell wm density 320
adb shell getprop ro.build.fingerprint
adb install "$work/app.apk"
adb install -t "$work/tests.apk"
pkg=site.litzs.pulse
adb shell am instrument -w -e newLaunchLab 1 -e class "$pkg.LaunchFixtureTest" \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | tee "$work/fixture.txt"
grep -Fq 'OK (1 test)' "$work/fixture.txt"

for n in {1..32}; do
    action=android.intent.action.MAIN
    if (( n % 16 == 0 )); then
        action=$pkg.OPEN_READING
    fi
    adb shell am force-stop "$pkg"
    sleep 0.45
    adb shell am start -W -n "$pkg/.MainActivity" -a "$action" > "$work/launch"
    grep -q 'Status: ok' "$work/launch"
    first=$(adb shell pidof "$pkg")
    [[ -n "$first" ]]
    sleep 4
    [[ "$(adb shell pidof "$pkg")" == "$first" ]]
    adb shell dumpsys activity activities > "$work/top"
    grep -Eq '(topResumedActivity|mResumedActivity).*site[.]litzs[.]pulse/.MainActivity' "$work/top"
    echo "Cold launch $n passed ($action)"
done
adb logcat -d -b crash > "$work/crashes"
if grep -Fq "$pkg" "$work/crashes"; then
    echo "::error::The emulator recorded an application crash"
    exit 1
fi
