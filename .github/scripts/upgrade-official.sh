#!/usr/bin/env bash
# This file is sourced from android-launch.sh after the disposable AVD is offline.
# All production APKs are public downloads. No key or app data leaves the runner.
installed_identity() {
    local expected=$1 uid first attempt reason
    # Dumpsys and package listings can lag behind a successful streamed install.
    # Read a complete snapshot each time. Never re-install, start or clear the app here.
    for attempt in {1..16}; do
        adb shell dumpsys package "$pkg" | tr -d '\r' > "$work/installed"
        sed 's/^[[:space:]]*//; s/[[:space:]]*$//' "$work/installed" > "$work/package-fields"
        first=$(sed -n '/^firstInstallTime=/{s/^firstInstallTime=//;p;q;}' "$work/package-fields")
        uid=$(adb shell pm list packages -U "$pkg" | tr -d '\r' | sed -n 's/^package:site[.]litzs[.]pulse uid:\([[:digit:]]*\).*$/\1/p')
        if ! grep -Fxq "versionName=$expected" "$work/package-fields"; then
            reason=versionName
        elif [[ -z "$first" ]]; then
            reason=firstInstallTime
        elif ! [[ "$uid" =~ ^[0-9]+$ ]]; then
            reason=uid
        else
            echo "Verified package identity for $expected on observation $attempt" >&2
            printf '%s\n%s\n' "$uid" "$first"
            return 0
        fi
        sleep 0.25
    done
    echo "::error::Package manager did not provide the expected $reason for $expected" >&2
    return 1
}

official_start() {
    local pid="" attempt
    echo "Checking a cold launch on the installed APK"
    adb shell am force-stop "$pkg"
    for attempt in {1..20}; do
        if ! adb shell pidof "$pkg" >/dev/null; then break; fi
        sleep 0.2
    done
    if adb shell pidof "$pkg" >/dev/null; then
        echo "::error::Unable to stop the previous app process" >&2
        return 1
    fi
    # One launch only. A crash or process replacement must still fail verification.
    if ! adb shell am start -W -n "$pkg/.MainActivity" -a android.intent.action.MAIN > "$work/launched" ||
        ! grep -q 'Status: ok' "$work/launched"; then
        echo "::error::MainActivity did not start with an OK status" >&2
        return 1
    fi
    for attempt in {1..20}; do
        if pid=$(adb shell pidof "$pkg") && [[ "$pid" =~ ^[0-9]+$ ]]; then break; fi
        sleep 0.2
    done
    if ! [[ "$pid" =~ ^[0-9]+$ ]]; then
        echo "::error::No running main process after launch" >&2
        return 1
    fi
    sleep 5
    if [[ "$(adb shell pidof "$pkg")" != "$pid" ]]; then
        echo "::error::The app exited or restarted after launch" >&2
        return 1
    fi
    adb shell dumpsys activity activities > "$work/top"
    if ! grep -Eq '(topResumedActivity|mResumedActivity).*site[.]litzs[.]pulse/.MainActivity' "$work/top"; then
        echo "::error::MainActivity lost the foreground after launch" >&2
        return 1
    fi
    echo "Verified the same process and foreground activity after five seconds"
}

official_upgrade() {
    local cert='6161189a202c5407c374f8e20c71274b5d0377310a0854489971e7563b405724'
    [[ "$version:$code" == 5.2:34 || "$version:$code" == 5.2.1:35 || "$version:$code" == 5.2.2:36 || "$version:$code" == 5.2.3:37 ||
       "$version:$code" == 5.3.0:39 || "$version:$code" =~ ^5[.]2[.]4-(music|reader|interests|rss):38$ ]]
    local -a packages=("$work/previous.apk" "$release")
    if [[ "${FROM_PREVIEW:-default}" == cycle ]]; then
        packages+=("$work/reader.apk" "$work/interests.apk" "$work/rss.apk")
        ln "$release" "$work/music.apk"
    fi
    for app in "${packages[@]}"; do
        "$tools/apksigner" verify --print-certs "$app" > "$work/public-certificate"
        [[ "$(sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: //p' "$work/public-certificate")" == "$cert" ]]
    done
    adb install "$work/previous.apk"
    official_start
    installed_identity "$predecessor" > "$work/installed-before"
    adb install -r "$release"
    installed_identity "$version" > "$work/installed-after"
    if ! cmp -s "$work/installed-before" "$work/installed-after"; then
        echo "::error::Cover installation changed the app UID or first install time" >&2
        return 1
    fi
    official_start
    official_start
    if [[ "${FROM_PREVIEW:-default}" == cycle ]]; then
        local lane
        [[ "$version" == "5.2.4-${chain[0]}" ]]
        echo "${chain[0]}" > "$report/installed.txt"
        for lane in "${chain[@]:1}"; do
            adb install -r "$work/$lane.apk"
            installed_identity "5.2.4-$lane" > "$work/installed-after"
            cmp "$work/installed-before" "$work/installed-after"
            official_start
            echo "$lane" >> "$report/installed.txt"
        done
        python3 -B .github/scripts/test-plan.py verify-switches "$report"
        echo '四个公开签名包连续互切，全部 12 个方向均保持安装身份并成功冷启动。' >> "$GITHUB_STEP_SUMMARY"
    fi
    adb logcat -d -b crash > "$work/crashes"
    if grep -Fq "$pkg" "$work/crashes"; then
        echo "::error::The crash buffer contains an entry for Litz" >&2
        return 1
    fi
    printf '\n官方签名包 %s → %s · 单次覆盖、应用 UID、首次安装时间和两次冷启动均通过。未重签，未使用手机资料。\n' "$predecessor" "$version" >> "$GITHUB_STEP_SUMMARY"
}
