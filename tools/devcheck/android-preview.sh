#!/usr/bin/env bash
# Disposable GitHub-hosted preview. Never target a developer's SDK, AVD or phone.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_OS:-}" == Linux &&
   "${HOSTED_RUNNER:-}" == github-hosted && "${GITHUB_EVENT_NAME:-}" == workflow_dispatch ]]
case "$SUITE" in preview-workspace|preview-music|preview-reader|preview-all|preview-details|preview-hosts) ;; *) exit 2 ;; esac
[[ "$GITHUB_SHA" == "$(git rev-parse HEAD)" && "$PREVIEW_START" =~ ^[0-9]+$ ]]
[[ ! -e out/android-preview && ! -e out/report ]]
work=$(mktemp -d "$RUNNER_TEMP/litz-preview.XXXXXXXX")
mkdir -p "$work/avd" "$work/logs" "$work/frames" out/report
export ANDROID_AVD_HOME="$work/avd" ANDROID_SERIAL=emulator-5582
export JAVA_HOME="$JAVA_HOME_21_X64"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/emulator:$PATH"
pkg=site.litzs.pulse
stage=setup
cleanup() {
    local rc=$?
    if ((rc)); then
        echo "::error::Android preview failed at $stage (exit $rc). No preview accepted."
        # No device dump, unreviewed screen or arbitrary log in the diagnostic.
        printf 'suite=%s\nsha=%s\nstage=%s\nexit=%s\n' "$SUITE" "$GITHUB_SHA" "$stage" "$rc" \
            > out/report/preview-failure.txt
    fi
    if [[ -n "${emulator_pid:-}" ]]; then
        kill "$emulator_pid" 2>/dev/null || true
    fi
}
trap cleanup EXIT

# Match the working API 35 workspace/reader environment in android-launch.sh.
test -c /dev/kvm
if [[ ! -w /dev/kvm ]]; then sudo chown "$(id -un)" /dev/kvm; fi
image='system-images;android-35;default;x86_64'
sdkmanager "platform-tools" "emulator" "$image" >/dev/null
echo no | avdmanager create avd --name LitzPreview --package "$image" >/dev/null
stage=boot
adb start-server
emulator -avd LitzPreview -port 5582 -no-window -no-snapshot -no-boot-anim -no-audio \
    -gpu swangle -feature -Vulkan -memory 3000 -cores 2 -accel on -no-metrics \
    > "$work/boot.log" 2>&1 &
emulator_pid=$!
property() { timeout 5 adb shell getprop "$1" | tr -d '\r'; }
for attempt in {1..120}; do
    kill -0 "$emulator_pid"
    if [[ "$(property sys.boot_completed 2>/dev/null)" == 1 ]]; then break; fi
    sleep 2
done
[[ "$(property sys.boot_completed)" == 1 && "$(property ro.build.version.sdk)" == 35 ]]
adb emu avd name | tr -d '\r' > "$work/avd-name"
grep -qx 'LitzPreview' "$work/avd-name"
stage=offline
adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell svc data disable
adb shell wm dismiss-keyguard
adb shell wm size 864x1840
adb shell wm density 320
adb shell settings put system screen_off_timeout 1800000
adb shell input keyevent 82
[[ "$(adb shell settings get global airplane_mode_on | tr -d '\r')" == 1 ]]
wifi_disabled() {
    # Wi-Fi may be persisted as disabled or suspended by airplane mode.
    [[ "$(adb shell settings get global wifi_on | tr -d '\r')" =~ ^(0|3)$ ]]
}
for attempt in {1..20}; do
    if wifi_disabled; then break; fi
    adb shell svc wifi disable
    sleep 1
done
wifi_disabled
stage=install
apk=app/build/outputs/apk
adb install -t "$apk/debug/app-debug.apk"
adb install -t "$apk/androidTest/debug/app-debug-androidTest.apk"
adb logcat -c

# AndroidJUnitRunner can exit zero on skipped, missing or failed tests.
plan() { python3 -B .github/scripts/test-plan.py preview "$@"; }
run_group() {
    local name=$1 classes log="$work/logs/$1.log"
    stage="$name"
    shift
    classes=$(plan "$name")
    echo "Preview · $classes"
    timeout 240 adb shell am instrument -w -r -e sandbox 1 "$@" -e class "$classes" \
        "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$log"
    if ! plan verify "$name" "$log" || ! grep -Eq 'OK \([1-9][0-9]* tests?\)' "$log" ||
        grep -Eq 'INSTRUMENTATION_STATUS_CODE: -|FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed|shortMsg=' "$log"; then
        grep -E 'INSTRUMENTATION_STATUS: (class|test)=|INSTRUMENTATION_STATUS_CODE:|^FAILURES|^Tests run:|^java[.]lang[.]AssertionError|^androidx[.]compose[.]ui[.]test[.]' "$log" | tail -n 40 || true
        exit 1
    fi
}
pull_frames() {
    stage="collect-$1"
    local names file
    names=$(python3 -B tools/devcheck/android_preview.py files "$SUITE" "$1")
    for file in $names; do
        adb pull "/sdcard/Android/data/$pkg/files/$1/$file" "$work/frames/$file" >/dev/null
        if [[ -z "${first:-}" ]]; then first=$(date +%s); fi
    done
}
run_group identity -e emptyEmulator 1
if [[ "$SUITE" != preview-reader ]]; then
    run_group screenFixtures
    run_group previewGallery -e gallery 1 -e preview "$SUITE"
    pull_frames gallery
fi
if [[ "$SUITE" == preview-reader || "$SUITE" == preview-all ]]; then
    run_group previewReader
    pull_frames reader-gallery
fi
stage=verify
plan complete "$SUITE" "$work/logs"
adb logcat -d -b crash > "$work/crashes"
if grep -Fq "$pkg" "$work/crashes"; then echo "::error::Application crash during preview"; exit 1; fi
python3 -B tools/devcheck/android_preview.py publish "$work/frames" "$first"
