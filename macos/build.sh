#!/bin/bash
# Requires Apple Silicon, macOS 14+ and Xcode 16+. No third-party build dependencies.
set -euo pipefail
cd "$(dirname "$0")"
[[ $(uname -ms) == 'Darwin arm64' ]] || { echo "Use an Apple Silicon Mac." >&2; exit 1; }
mkdir -p build
stage=$(mktemp -d "$PWD/build/build.XXXXXX")
host="$stage/Litz.app"
widget="$host/Contents/PlugIns/LitzWidgets.appex"
mkdir -p "$host/Contents/MacOS" "$host/Contents/Resources" "$widget/Contents/MacOS"
cp Resources/Info.plist "$host/Contents/Info.plist"
cp Resources/Widget.plist "$widget/Contents/Info.plist"
cp Resources/*.entitlements "$stage"
cp Resources/Litz.png "$host/Contents/Resources/"
cp ../app/src/main/res/drawable-nodpi/litz_{flowers,music,stretch}.png "$host/Contents/Resources/"
cp ../app/src/main/res/font/lxgw_wenkai_medium.ttf "$host/Contents/Resources/WenKai.ttf"
cp ../app/src/main/assets/licenses/LXGWWenKai-OFL.txt ../LICENSE "$host/Contents/Resources/"
revision=$(git rev-parse HEAD 2>/dev/null || echo source)
printf '%s\n' "$revision" > "$host/Contents/Resources/SourceRevision.txt"

identity=${LITZ_MAC_IDENTITY:--}
team=${LITZ_MAC_TEAM:-}
flags=(-target arm64-apple-macos14.0 -sdk "$(xcrun --sdk macosx --show-sdk-path)"
       -swift-version 5 -parse-as-library -O -whole-module-optimization)
widget_flags=()
sign_flags=(--force --sign "$identity")
if [[ "$identity" != "-" || -n "$team" ]]; then
    if [[ "$identity" == "-" || ! "$team" =~ ^[A-Z0-9]{10}$ ]]; then
        echo "Supply both a local Mac signing identity and its ten-character team ID." >&2
        exit 1
    fi
    group="$team.site.litzs.mac.shared"
    for plist in "$host/Contents/Info.plist" "$widget/Contents/Info.plist"; do
        /usr/libexec/PlistBuddy -c "Add :LitzWidgetGroup string $group" "$plist"
    done
    for ent in "$stage"/*.entitlements; do
        /usr/libexec/PlistBuddy -c 'Add :com.apple.security.application-groups array' \
             -c "Add :com.apple.security.application-groups:0 string $group" "$ent"
    done
    widget_flags=(-D LITZ_GROUP)
    sign_flags+=(--options runtime --timestamp)
fi
plutil -lint "$host/Contents/Info.plist" "$widget/Contents/Info.plist" "$stage"/*.entitlements
xcrun swiftc "${flags[@]}" Tools/Icon.swift -o "$stage/icon"
mkdir "$stage/Litz.iconset"
"$stage/icon" Resources/Litz.png "$stage/Litz.iconset"
xcrun iconutil -c icns "$stage/Litz.iconset" -o "$host/Contents/Resources/Litz.icns"

xcrun swiftc "${flags[@]}" -module-name Litz Core/*.swift Computer/*.swift Shared/*.swift App/*.swift \
    -o "$host/Contents/MacOS/Litz"
# Bash 3.2 (shipped with macOS) treats an empty array as unbound with set -u.
xcrun swiftc "${flags[@]}" -module-name LitzWidgets -application-extension \
    ${widget_flags[@]+"${widget_flags[@]}"} Core/*.swift Shared/*.swift Widgets/*.swift \
    -o "$widget/Contents/MacOS/LitzWidgets"
codesign "${sign_flags[@]}" --entitlements "$stage/Widget.entitlements" "$widget"
codesign "${sign_flags[@]}" --entitlements "$stage/Litz.entitlements" "$host"
codesign --verify --deep --strict --verbose=2 "$host"
for target in "$host" "$widget"; do
    if [[ -n "$team" ]]; then
        codesign -dv "$target" 2>&1 | grep -Fx "TeamIdentifier=$team"
    fi
done
[[ $(lipo -archs "$host/Contents/MacOS/Litz") == arm64 ]]
[[ $(lipo -archs "$widget/Contents/MacOS/LitzWidgets") == arm64 ]]
# Always archive the resulting application bundle, never the staging directory or its entitlements.
archive="Litz-Mac-arm64.zip"
ditto -c -k --keepParent --norsrc "$host" "$stage/$archive"
cp "$stage/$archive" "build/$archive"
printf '%s\n' "$revision" > build/commit.txt
printf '%s\n' "$stage" > build/last-stage
(cd build && shasum -a 256 "$archive" > SHA256SUMS && shasum -a 256 -c SHA256SUMS)
echo "Built $host"
