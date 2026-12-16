#!/usr/bin/env bash
# This file is sourced from android-launch.sh after the disposable AVD is offline.
# All production APKs are public downloads. No key or app data leaves the runner.
installed_identity() {
    local expected=$1 uid first
    adb shell dumpsys package "$pkg" | tr -d '\r' > "$work/installed"
    grep -Fxq "versionName=$expected" < <(sed 's/^[[:space:]]*//; s/[[:space:]]*$//' "$work/installed")
    first=$(sed -n 's/^[[:space:]]*firstInstallTime=//p' "$work/installed" | head -n 1)
    uid=$(adb shell pm list packages -U "$pkg" | tr -d '\r' | sed -n 's/^package:site[.]litzs[.]pulse uid:\([[:digit:]]*\).*$/\1/p')
    [[ -n "$first" && "$uid" =~ ^[0-9]+$ ]]
    printf '%s\n%s\n' "$uid" "$first"
}

official_start() {
    adb shell am force-stop "$pkg"
    adb shell am start -W -n "$pkg/.MainActivity" -a android.intent.action.MAIN > "$work/launched"
    grep -q 'Status: ok' "$work/launched"
    local pid
    pid=$(adb shell pidof "$pkg")
    sleep 5
    [[ -n "$pid" && "$(adb shell pidof "$pkg")" == "$pid" ]]
    adb shell dumpsys activity activities > "$work/top"
    grep -Eq '(topResumedActivity|mResumedActivity).*site[.]litzs[.]pulse/.MainActivity' "$work/top"
}

official_upgrade() {
    local cert='6161189a202c5407c374f8e20c71274b5d0377310a0854489971e7563b405724'
    [[ "$version:$code" == 5.2:34 || "$version:$code" == 5.2.1:35 || "$version:$code" == 5.2.2:36 || "$version:$code" == 5.2.3:37 ||
       "$version:$code" == 5.3.0:39 || "$version:$code" =~ ^5[.]2[.]4-(music|reader|interests|rss):38$ ]]
    for app in "$work/previous.apk" "$release"; do
        "$tools/apksigner" verify --print-certs "$app" > "$work/public-certificate"
        [[ "$(sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: //p' "$work/public-certificate")" == "$cert" ]]
    done
    adb install "$work/previous.apk"
    official_start
    installed_identity "$predecessor" > "$work/installed-before"
    adb install -r "$release"
    installed_identity "$version" > "$work/installed-after"
    cmp "$work/installed-before" "$work/installed-after"
    official_start
    official_start
    adb logcat -d -b crash > "$work/crashes"
    if grep -Fq "$pkg" "$work/crashes"; then return 1; fi
    printf '\n官方签名包 %s → %s · 单次覆盖、应用 UID、首次安装时间和两次冷启动均通过。未重签，未使用手机资料。\n' "$predecessor" "$version" >> "$GITHUB_STEP_SUMMARY"
}
