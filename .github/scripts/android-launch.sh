#!/usr/bin/env bash
# Safe only on a disposable VM. All account state is local to the new AVD.
set -euo pipefail
[[ "$GITHUB_ACTIONS" == true && "$HOSTED_RUNNER" == github-hosted && "$RUNNER_OS" == Linux ]]
case "$SUITE" in
    reader|workspace|startup|upgrade|music17|signed|previews) focus=false ;;
    focus_home|focus_reader|focus_rss|focus_music|focus_workspace) focus=true ;;
    *) echo "::error::Unknown device suite"; exit 2 ;;
esac
(
    cd out/test
    # Compare the exact set as well as the hashes. A partial manifest must
    # never silently omit an APK that will be installed.
    inputs=(debug.apk tests.apk)
    if [[ "$SUITE" == signed ]]; then
        inputs=(release.apk)
    elif [[ "$focus" == false || -e release.apk ]]; then
        inputs+=(release.apk)
    fi
    expected=$(sha256sum "${inputs[@]}" | LC_ALL=C sort)
    actual=$(LC_ALL=C sort SHA256SUMS)
    if [[ "$expected" != "$actual" ]]; then
        echo "::error::APK checksum or file list mismatch for $SUITE"
        exit 1
    fi
)
test -c /dev/kvm
if [[ ! -w /dev/kvm ]]; then sudo chown "$(id -un)" /dev/kvm; fi
work=$(mktemp -d "$RUNNER_TEMP/litz-tests.XXXXXXXX")
report="$PWD/out/report"
mkdir -p "$report" "$work/avd"
export ANDROID_AVD_HOME="$work/avd" ANDROID_SERIAL=emulator-5582
export JAVA_HOME="$JAVA_HOME_21_X64"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/emulator:$PATH"
tools=$ANDROID_HOME/build-tools/36.0.0
api=35
image='system-images;android-35;default;x86_64'
if [[ "$SUITE" == music17 || "$SUITE" == focus_music || "$SUITE" == focus_rss ||
      "$SUITE" == previews || ( "$SUITE" == signed && "${PUBLIC_TAG:-}" != v5.2 ) ]]; then
    api=37
    image='system-images;android-37.0;google_apis;x86_64'
fi
pkg=site.litzs.pulse
install_test_sdk() {
    local attempt
    for attempt in 1 2 3; do
        if sdkmanager "$@" >/dev/null; then return 0; fi
        if ((attempt < 3)); then
            echo "::warning::Android SDK setup failed on attempt $attempt. Retrying before the device starts."
            sleep "$((attempt * 6))"
        fi
    done
    echo "::error::Android SDK setup failed before installing Litz"
    return 1
}
if [[ $api == 37 ]]; then
    # Hosted runners may have an avdmanager that writes target=android-0 for a
    # dotted SDK. This breaks graphics readback even when ro.build.version.sdk=37.
    # https://github.com/actions/runner-images/issues/14484
    install_test_sdk "cmdline-tools;22.0"
    export PATH="$ANDROID_HOME/cmdline-tools/22.0/bin:$PATH"
    hash -r
    test "$(command -v avdmanager)" == "$ANDROID_HOME/cmdline-tools/22.0/bin/avdmanager"
fi
install_test_sdk "platform-tools" "emulator" "build-tools;36.0.0" "$image"
echo no | avdmanager create avd --name LitzTest --package "$image" >/dev/null
if [[ $api == 37 ]]; then
    grep -Ex 'target=android-37[.]0' "$ANDROID_AVD_HOME/LitzTest.ini"
    avd="$ANDROID_AVD_HOME/LitzTest.avd/config.ini"
    sed -i '/^disk.dataPartition.size[ =]/d' "$avd"
    echo 'disk.dataPartition.size=8G' >> "$avd"
    df -h "$work"
fi
if [[ "$focus" == true ]]; then
    # Only these two debug fixtures run, even when handed a full build.
    "$tools/aapt" dump badging out/test/debug.apk > "$work/info"
    grep -Fq "package: name='$pkg' versionCode='1' versionName='5.0.0'" "$work/info"
    grep -q application-debuggable "$work/info"
    "$tools/aapt" dump badging out/test/tests.apk > "$work/test-info"
    grep -Fq "package: name='$pkg.test'" "$work/test-info"
else
    "$tools/aapt" dump badging out/test/release.apk > "$work/info"
fi
code=$(sed -n "1s/.*versionCode='\([^']*\)'.*/\1/p" "$work/info")
version=$(sed -n "1s/.*versionName='\([^']*\)'.*/\1/p" "$work/info")
[[ $code =~ ^[1-9][0-9]+$ && $version =~ ^[0-9]+[.][0-9]+([.][0-9]+(-(music|reader|interests|rss|preview[.]1))?)?$ ]]
if [[ "$SUITE" == upgrade || "$SUITE" == music17 || "$SUITE" == signed || "$SUITE" == previews ]]; then
    case "$SUITE" in
        signed)    base_info=$(python3 -B .github/scripts/release_history.py prior "$version" "$code") ;;
        previews)  base_info=$(python3 -B .github/scripts/release_history.py prior 5.2.4-music 38) ;;
        music17)   base_info=$(python3 -B .github/scripts/release_history.py prior 5.2.1 35) ;;
        upgrade)   base_info=$(python3 -B .github/scripts/release_history.py prior 5.2 34) ;;
    esac
    read -r predecessor digest <<< "$base_info"
    # Public predecessors are fixed APKs, never caller-provided URLs or hashes.
    preview_digest() {
        case "$1" in
            music) echo 5166df0cd16d9ff8d34611e42df5de5b9cc4e5b6abafc60eb518e65858e33029 ;;
            reader) echo 2ac3f78fe58d74477de80b9a93f2c7d70845f246c5a9b9cd1efd3a983bb67d78 ;;
            interests) echo c15b72ccfe948a7526259b809a390e2787b1c4e00e9d2e17990c2b084e6a0fe0 ;;
            rss) echo 0439736d587ac6426bc34bc62c9c79d215b2627c7c1a9a1148b6d78a1e47dec7 ;;
            *) return 2 ;;
        esac
    }
    case "${FROM_PREVIEW:-default}" in
        default) ;;
        integrated)
            [[ "$SUITE" == signed ]]
            preview_info=$(python3 -B .github/scripts/release_history.py integrated-prior "$version" "$code")
            read -r predecessor digest <<< "$preview_info"
            ;;
        cycle)
            [[ "$SUITE" == signed && "$version:$code" == 5.2.4-music:38 ]]
            echo "$(preview_digest music)  out/test/release.apk" | sha256sum -c -
            for lane in reader interests rss; do
                python3 -B .github/scripts/fetch_baseline.py "5.2.4-$lane" "$(preview_digest "$lane")" "$work/$lane.apk"
            done
            ;;
        *)
            # The public-release step validates the registered name and versionCode.
            [[ "$SUITE" == signed && "$version" =~ ^5[.][0-9]+[.][0-9]+$ && "$code" -gt 38 ]]
            digest=$(preview_digest "$FROM_PREVIEW")
            predecessor="5.2.4-$FROM_PREVIEW"
            ;;
    esac
    echo "Predecessor $predecessor for $version"
    python3 -B .github/scripts/fetch_baseline.py "$predecessor" "$digest" "$work/previous.apk"
    echo "$digest  $work/previous.apk" | sha256sum -c -
  "$tools/apksigner" verify "$work/previous.apk"
fi
if [[ "$SUITE" == signed ]]; then
  cp out/test/release.apk "$work/Litz-$version.apk"
else
  # The disposable lab certificate, installable packages and AVD stay on this VM.
  export LAUNCH_PASS
  LAUNCH_PASS=$(openssl rand -hex 24)
  keytool -genkeypair -storetype PKCS12 -keystore "$work/lab.p12" -storepass:env LAUNCH_PASS \
      -keyalg RSA -keysize 2048 -alias lab -validity 2 -dname "CN=Litz Regression Lab" -noprompt
  sign_lab() {
      "$tools/apksigner" sign --ks "$work/lab.p12" --ks-pass env:LAUNCH_PASS \
          --v4-signing-enabled false --out "$work/$1.apk" "$2"
  }
  if [[ "$focus" == false ]]; then
      "$tools/zipalign" -P 16 -f 4 out/test/release.apk "$work/aligned.apk"
      sign_lab "Litz-$version" "$work/aligned.apk"
  fi
  sign_lab tests out/test/tests.apk
  sign_lab debug out/test/debug.apk
  if [[ "$SUITE" == upgrade || "$SUITE" == music17 ]]; then
      sign_lab baseline "$work/previous.apk"
      keytool -genkeypair -storetype PKCS12 -keystore "$work/other.p12" -storepass:env LAUNCH_PASS \
          -keyalg RSA -keysize 2048 -alias other -validity 2 -dname "CN=Alternate Fixture" -noprompt
      "$tools/apksigner" sign --ks "$work/other.p12" --ks-pass env:LAUNCH_PASS \
          --v4-signing-enabled false --out "$work/other.apk" "$work/aligned.apk"
  fi
  if [[ "$SUITE" == previews ]]; then
      [[ "$version:$code" == 5.2.4-music:38 ]]
      sign_lab baseline "$work/previous.apk"
      for lane in music reader interests rss; do
          folder="out/peers/$lane"
          "$tools/aapt" dump badging "$folder/release.apk" > "$work/identity"
          grep -Fq "package: name='site.litzs.pulse' versionCode='38' versionName='5.2.4-$lane'" "$work/identity"
          if grep -q application-debuggable "$work/identity"; then exit 1; fi
          "$tools/zipalign" -P 16 -f 4 "$folder/release.apk" "$work/aligned-$lane.apk"
          sign_lab "$lane" "$work/aligned-$lane.apk"
          sign_lab "tests-$lane" "$folder/tests.apk"
      done
      if [[ "${INCLUDE_STABLE:-}" == true ]]; then
          folder="out/peers/combined"
          "$tools/aapt" dump badging "$folder/release.apk" > "$work/combined-identity"
          target_info=$(python3 -B .github/scripts/release_history.py preview-target "$work/combined-identity")
          read -r combined_version combined_code <<< "$target_info"
          if grep -q application-debuggable "$work/combined-identity"; then exit 1; fi
          "$tools/zipalign" -P 16 -f 4 "$folder/release.apk" "$work/aligned-combined.apk"
          sign_lab combined "$work/aligned-combined.apk"
          sign_lab tests-combined "$folder/tests.apk"
      fi
  fi
  unset LAUNCH_PASS
fi
if [[ "$focus" == false ]]; then
    release="$work/Litz-$version.apk"
    sha=$(sha256sum "$release" | cut -d' ' -f1)
fi
adb start-server
graphics=(-gpu swangle -feature -Vulkan -memory 3000)
# API 37 needs the Vulkan path for task snapshots. Do not reuse the API 35 workaround.
if [[ $api == 37 ]]; then graphics=(-gpu swiftshader -memory 4096 -partition-size 8192); fi
if [[ "$SUITE" == music17 ]]; then
    # The API 37 imagefile camera can crop the input off-centre in portrait.
    # A calibration sheet repeats the same synthetic QR along both axes.
    test -s "$PWD/.github/fixtures/music-camera.png"
    graphics+=(-camera-back "imagefile:$PWD/.github/fixtures/music-camera.png" -camera-front emulated)
fi
emulator -avd LitzTest -port 5582 -no-window -no-snapshot -no-boot-anim -no-audio \
    "${graphics[@]}" -cores 2 -accel on -no-metrics > "$work/boot.log" 2>&1 &
emulator_pid=$!
cleanup() {
    rc=$?
    if ((rc)); then
        echo "::error::$SUITE failed. See the group log and report-$SUITE."
        tail -n 16 "$work/boot.log" || true
        timeout 5 adb logcat -d -b crash > "$report/crash.txt" 2>/dev/null || true
        timeout 5 adb exec-out screencap -p > "$report/last-screen.png" 2>/dev/null || true
        if [[ "$focus" == true || "$SUITE" == reader || "$SUITE" == workspace || "$SUITE" == music17 ]]; then
            timeout 8 adb pull "/sdcard/Android/data/$pkg/files/test-failures" "$report/failed-pages" >/dev/null 2>&1 || true
        fi
        if [[ "$SUITE" == workspace && ! -d "$report/gallery" ]]; then
            timeout 8 adb pull "/sdcard/Android/data/$pkg/files/gallery" "$report/partial-gallery" >/dev/null 2>&1 || true
        fi
    fi
    if [[ -n "${gateway_pid:-}" ]]; then kill "$gateway_pid" 2>/dev/null || true; fi
    timeout 10 adb emu kill >/dev/null 2>&1 || true
}
trap cleanup EXIT
for attempt in {1..120}; do
    kill -0 "$emulator_pid"
    if [[ "$(timeout 5 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; then break; fi
    sleep 2
done
[[ "$(adb shell getprop sys.boot_completed | tr -d '\r')" == 1 ]]
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == "$api" ]]
echo "Emulator API $api · $image" >> "$GITHUB_STEP_SUMMARY"
adb emu avd name > "$work/avd-name"
grep -q '^LitzTest' "$work/avd-name"
adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell df -h /data
adb shell wm dismiss-keyguard
adb shell wm size 864x1840
adb shell wm density 320
adb shell settings put system screen_off_timeout 1800000
adb shell input keyevent 82
[[ "$(adb shell settings get global airplane_mode_on | tr -d '\r')" == 1 ]]
# Run the same directed edges on the lab builds and on the original signed releases.
chain=(music reader music interests music rss reader interests reader rss interests rss music)
. .github/scripts/upgrade-official.sh
if [[ "$SUITE" == signed ]]; then
  official_upgrade
  exit 0
fi
case "$SUITE" in
    startup) adb install "$release" ;;
    previews) adb install "$work/baseline.apk" ;;
    *) adb install -t "$work/debug.apk" ;;
esac
adb install -t "$work/tests.apk"
label="$version"
if [[ "$focus" == true ]]; then label="debug fixture $version"; fi
printf '## %s · Litz %s\n\n| 测试组 | 结果 | 耗时 |\n| --- | --- | --- |\n' "$SUITE" "$label" >> "$GITHUB_STEP_SUMMARY"

run_tests() {
    local group=$1 log="$report/$1.log" classes result seconds
    shift
    classes=$(python3 .github/scripts/test-plan.py "$group") || exit 1
    echo "::group::$group • $classes"
    # On some emulator boots the Wi-Fi subsystem starts after sys.boot_completed.
    # Reassert the offline fixture before using it. The loopback fixtures remain available.
    if [[ "$group" == features || "$group" == screens || "$group" == focus_home || "$group" == focus_reader ]]; then
        adb shell cmd connectivity airplane-mode enable
        adb shell svc data disable
        adb shell svc wifi disable
        for _ in {1..20}; do
            if [[ "$(adb shell settings get global wifi_on | tr -d '\r')" == 0 ]]; then break; fi
            sleep 1
        done
        adb shell cmd wifi status | head -1 || true
    fi
    # ADB exits 0 for assertion failures, ignored methods and some test crashes.
    # On API 37 the large music group can outlast an eight-minute runner
    # budget. Keep every test deadline and all other group limits unchanged.
    local group_limit=480 instrument_status=0
    if [[ "$SUITE" == music17 && "$group" == music17 ]]; then
        group_limit=600
    fi
    timeout "$group_limit" adb shell am instrument -w -r -e sandbox 1 -e fixtureFrames 1 "$@" -e class "$classes" \
        "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$log" || instrument_status=$?
    if ((instrument_status != 0)) ||
        ! python3 .github/scripts/test-plan.py verify "$group" "$log" ||
        ! grep -Eq 'OK \([1-9][0-9]* tests?\)' "$log" ||
        grep -Eq 'INSTRUMENTATION_STATUS_CODE: -|FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed|shortMsg=' "$log"; then
        tail -n 90 "$log"
        echo "::endgroup::"
        if ((instrument_status == 124)); then
            echo "::error::$group on $SUITE — instrumentation exceeded the ${group_limit}s group limit (exit 124)"
        else
            echo "::error::$group on $SUITE — missing, skipped or failed instrumentation"
        fi
        echo "| $group | 失败 | 见 $group.log |" >> "$GITHUB_STEP_SUMMARY"
        if [[ "$group" == performance ]]; then
            timeout 8 adb pull "/sdcard/Android/data/$pkg/files/reader-gallery" "$report/reader-gallery" || true
        elif [[ "$group" == pagination ]]; then
            timeout 8 adb pull "/sdcard/Android/data/$pkg/files/cast-fixtures/screen.png" "$report/reading-companion.png" || true
        fi
        exit 1
    fi
    result=$(grep -Eo 'OK \([1-9][0-9]* tests?\)' "$log" | tail -n 1)
    seconds=$(sed -n 's/^Time: \([0-9.]*\).*/\1/p' "$log" | tail -n 1)
    grep -E 'STATUS: test=|stream=(sources|routes|epub)|^Time: |OK \(' "$log" | uniq
    printf '| %s | %s | %s s |\n' "$group" "$result" "$seconds" >> "$GITHUB_STEP_SUMMARY"
    echo "::endgroup::"
}
seed() {
    adb shell pm clear "$pkg" | grep -q Success
    run_tests identity -e emptyEmulator 1
}
scenario() {
    run_tests "$1" -e hosted 1 -e upgrade "$1" -e targetCode "$code"
}
# Real AppWidgetHost tests need temporary permission. Always revoke it and
# propagate the original test/command failure.
run_with_appwidget_bind() {
    local rc=0
    adb shell appwidget grantbind --package "$pkg" --user 0 || rc=$?
    if ((rc == 0)); then
        ( "$@" ) || rc=$?
    fi
    if ! adb shell appwidget revokebind --package "$pkg" --user 0; then
        echo "::warning::appwidget revokebind failed for $* (rc=$rc)"
        ((rc != 0)) || rc=1
    fi
    return "$rc"
}
case "$SUITE" in
    focus_home|focus_reader)
        seed
        run_tests "$SUITE"
        ;;
    focus_music)
        seed
        run_tests "$SUITE" -e hosted 1
        ;;
    focus_rss)
        seed
        run_with_appwidget_bind run_tests "$SUITE"
        ;;
    focus_workspace)
        seed
        run_with_appwidget_bind run_tests "$SUITE" -e bookWidgets 1
        ;;
    previews)
        run_tests original -e hosted 1 -e upgrade original -e targetCode "$code" -e previewMatrix 1
        installed_identity 5.2.3 > "$work/installed-before"
        for ((i=0; i<${#chain[@]}; i++)); do
            lane=${chain[i]}
            next=${chain[i+1]:-}
            adb install -r "$work/$lane.apk"
            adb install -r -t "$work/tests-$lane.apk"
            installed_identity "5.2.4-$lane" > "$work/installed-after"
            cmp "$work/installed-before" "$work/installed-after"
            official_start
            params=(-e hosted 1 -e upgrade direct -e targetCode "$code" -e previewMatrix 1 -e installedVersion "5.2.4-$lane")
            if [[ -n "$next" ]]; then
                adb push "$work/$next.apk" /data/local/tmp/litz-next-preview.apk
                params+=(-e nextVersion "5.2.4-$next")
            fi
            run_tests direct "${params[@]}"
            echo "$lane" >> "$report/installed.txt"
            echo "| 5.2.4-$lane | 绑定、藏书、订阅与播放队列已保留 | $i / 12 |" >> "$GITHUB_STEP_SUMMARY"
        done
        run_tests restarted -e hosted 1 -e upgrade restarted -e targetCode "$code" -e previewMatrix 1
        if [[ "${INCLUDE_STABLE:-}" == true ]]; then
            adb install -r "$work/combined.apk"
            adb install -r -t "$work/tests-combined.apk"
            installed_identity "$combined_version" > "$work/installed-after"
            cmp "$work/installed-before" "$work/installed-after"
            official_start
            adb push "$work/music.apk" /data/local/tmp/litz-next-preview.apk
            combined_args=(-e hosted 1 -e previewMatrix 1 -e combined 1 -e targetCode "$combined_code" -e installedVersion "$combined_version")
            run_tests direct -e upgrade direct "${combined_args[@]}"
            official_start
            run_tests restarted -e upgrade restarted "${combined_args[@]}"
            echo "| $combined_version | 跨预览原有资料、兴趣馆解密、账号隔离和拒绝降级 | 已整合 |" >> "$GITHUB_STEP_SUMMARY"
            echo "Verified combined upgrade after all 12 directed preview switches."
        fi
        ;;
    reader)
        seed
        run_tests reader
        run_tests pagination
        adb pull "/sdcard/Android/data/$pkg/files/cast-fixtures/screen.png" "$report/reading-companion.png"
        test -s "$report/reading-companion.png"
        grep -q 'stream=epub medianMs=' "$report/pagination.log"
        grep -q 'stream=sources=1800 ' "$report/reader.log"
    run_tests performance
    adb pull "/sdcard/Android/data/$pkg/files/reader-gallery" "$report/reader-gallery"
    for measure in shelf1000 pages chapters; do
      test "$(grep -c "stream=reader52=$measure round=" "$report/performance.log")" -eq 5
    done
        # The feed and reading journeys start with a clean installation, independent
        # of the media service tests on the workspace VM.
        seed
        run_with_appwidget_bind run_tests feeds
        run_tests features -e gallery 1
        for name in rule-preview subscription-results shelf-group jacket; do
      adb pull "/sdcard/Android/data/$pkg/files/gallery/$name.png" "$report/$name.png"
    done
        ;;
    workspace)
        seed
        run_tests navigation -e dockGallery 1
        adb pull "/sdcard/Android/data/$pkg/files/custom-dock.png" "$report/custom-dock.png"
        run_tests tools
        adb shell appwidget grantbind --package "$pkg" --user 0
        run_tests data
        run_tests widgets -e bookWidgets 1
        adb shell appwidget revokebind --package "$pkg" --user 0
        seed
        adb shell appwidget grantbind --package "$pkg" --user 0
        run_tests interactions -e bookWidgets 1
        adb shell appwidget revokebind --package "$pkg" --user 0
        seed
        run_tests screenFixtures
        run_tests screens -e gallery 1
        adb pull "/sdcard/Android/data/$pkg/files/gallery" "$report/gallery"
        for name in home devices library widgets settings feeds books traffic previews book-sources book-subscriptions time schedule dial sunrise player music catalog albums music-search lyrics karaoke labels record-cards offline-audio nas-browse queue; do
            test -s "$report/gallery/$name.png"
        done
        ;;
    upgrade)
        adb push "$release" /data/local/tmp/litz-test-next.apk
        adb push "$work/other.apk" /data/local/tmp/litz-alt-signer.apk
        run_tests download -e assetFixture 1 -e secondSigner 1 -e targetVersion "$version" -e targetDigest "$sha"
        grep -q 'stream=routes=3 resumedAt=' "$report/download.log"
        seed
        "$RUNNER_TEMP/venv/bin/python" -B selfhost/qa/roundtrip.py "$release" > "$work/host.log" 2>&1 &
        gateway_pid=$!
        for attempt in {1..60}; do
            if grep -q 'offline fixture ready' "$work/host.log"; then break; fi
            if ! kill -0 "$gateway_pid" 2>/dev/null; then cat "$work/host.log"; exit 1; fi
            sleep 0.25
        done
        grep -q 'offline fixture ready' "$work/host.log"
        adb reverse tcp:19838 tcp:19838
        run_tests gateway -e roundtrip 1 -e targetVersion "$version" -e targetDigest "$sha"
        adb reverse --remove tcp:19838
        wait "$gateway_pid"
        unset gateway_pid
        adb shell pm clear "$pkg" | grep -q Success
        scenario prepare
        adb shell am start -W -n "$pkg/.MainActivity" -a "$pkg.OPEN_READING"
        sleep 10
        scenario capture
        adb install -r -t "$release"
        scenario recover
        scenario recovered
    # Separate installation. No pm clear, uninstall, bridge APK, or re-pair between phases.
    adb uninstall "$pkg"
    adb install "$work/baseline.apk"
    adb install -r -t "$work/tests.apk"
    scenario original
    installed_identity 5.1.10 > "$work/installed-before"
    adb install -r "$release"
    installed_identity "$version" > "$work/installed-after"
    cmp "$work/installed-before" "$work/installed-after"
    scenario direct
    scenario restarted
        ;;
    music17)
        seed
        # Run independent trials on fresh installs, retaining every failure.
        failed=0
        save_music_failure() {
            failed=1
            timeout 8 adb pull "/sdcard/Android/data/$pkg/files/test-failures" "$report/$1-failures" >/dev/null 2>&1 || true
            timeout 5 adb exec-out screencap -p > "$report/$1-screen.png" 2>/dev/null || true
        }
        adb shell pm grant "$pkg" android.permission.CAMERA
        adb shell pm list features | grep -F 'hardware.camera' || true
        adb logcat -c
        (run_tests camera17) || {
            save_music_failure camera
            grep -iE 'camera|imagefile' "$work/boot.log" | tail -n 20 || true
            adb shell dumpsys media.camera | grep -iE 'device [0-9]|Open Camera|camera devices|error' | head -n 20 || true
            adb logcat -d -s CameraX Camera2CameraImpl CameraProvider CameraController CameraService CameraDeviceClient PreviewView | tail -n 70 || true
        }
        seed
        (run_tests music17) || save_music_failure library
        if ((failed == 0)); then
            adb pull "/sdcard/Android/data/$pkg/files/cloud-fixtures" "$report/cloud-fixtures"
            test -s "$report/cloud-fixtures/collections.png"
            test -s "$report/cloud-fixtures/songs.png"
        fi
        # Run the full RSS suite in its own process on the same offline API 37 device.
        # Keep the RSS limit independent and require both complete logs.
        seed
        if ! run_with_appwidget_bind run_tests feeds17; then
            save_music_failure feeds
        fi
        seed
        (run_tests transport17 -e hosted 1) || save_music_failure transport
        if adb shell test -d "/sdcard/Android/data/$pkg/files/reader-gallery"; then
            adb pull "/sdcard/Android/data/$pkg/files/reader-gallery" "$report/reader-gallery"
        fi
        adb uninstall "$pkg"
        adb install "$work/baseline.apk"
        adb install -r -t "$work/tests.apk"
        scenario previousMusic
        installed_identity "$predecessor" > "$work/installed-before"
        adb install -r "$release"
        installed_identity "$version" > "$work/installed-after"
        cmp "$work/installed-before" "$work/installed-after"
        scenario musicCurrent
        scenario musicRestart
        if ((failed)); then exit 1; fi
        ;;
    startup)
        run_tests startup -e newLaunchLab 1
        for n in {1..32}; do
            action=android.intent.action.MAIN
            if (( n % 16 == 0 )); then action=$pkg.OPEN_READING; fi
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
            printf 'Cold launch %d passed (%s) %s\n' "$n" "$action" "$(grep 'TotalTime:' "$work/launch" || true)" | tee -a "$report/launches.txt"
        done
        echo '| 冷启动 | 32 / 32 | 含两次从阅读入口启动 |' >> "$GITHUB_STEP_SUMMARY"
        ;;
esac
python3 .github/scripts/test-plan.py complete "$SUITE" "$report"
adb logcat -d -b crash > "$work/crashes"
if grep -Fq "$pkg" "$work/crashes"; then
    echo "::error::Application crash in $SUITE"
    exit 1
fi
for group in $(python3 .github/scripts/test-plan.py groups); do
    if [[ -f "$report/$group.log" ]]; then
        sed -n -E 's/^INSTRUMENTATION_STATUS: stream=((epub |sources=|reader52=|routes=).*)/\1/p' "$report/$group.log" >> "$report/measurements.txt"
    fi
done
if [[ "$SUITE" == reader ]]; then
  python3 .github/scripts/read-performance.py "$report/measurements.txt" >> "$GITHUB_STEP_SUMMARY"
fi
if [[ -s "$report/measurements.txt" ]]; then
    printf '\n### 性能和下载记录\n\n' >> "$GITHUB_STEP_SUMMARY"
    sed 's/^/    /' "$report/measurements.txt" >> "$GITHUB_STEP_SUMMARY"
fi
