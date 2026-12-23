#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
[[ $(uname -ms) == 'Darwin arm64' ]]
if [[ -n "${LITZ_MAC_IDENTITY:-}" || -n "${LITZ_MAC_TEAM:-}" ]]; then
    echo 'Hosted verification must not have a signing identity.' >&2
    exit 1
fi
xcrun swift --version
# Collect independent target diagnostics in the same run. A failed target always fails the job.
flags=(-target arm64-apple-macos14.0 -sdk "$(xcrun --sdk macosx --show-sdk-path)"
       -swift-version 5 -parse-as-library)
failed=0
xcrun swift test || failed=1
xcrun swiftc "${flags[@]}" -typecheck -D LITZ_CAPTURE \
    Core/*.swift Computer/*.swift Shared/*.swift App/*.swift Tools/Capture.swift || failed=1
# Check the optional team build without granting access to a group or loading a signing key.
xcrun swiftc "${flags[@]}" -typecheck -application-extension -D LITZ_GROUP \
    Core/*.swift Shared/*.swift Widgets/*.swift || failed=1
if [[ $failed == 1 ]]; then
    xcrun swiftc "${flags[@]}" -typecheck Core/*.swift Computer/*.swift Shared/*.swift App/*.swift
    exit 1
fi
bash build.sh
stage=$(cat build/last-stage)
unpacked="$stage/check"
mkdir "$unpacked"
ditto -x -k build/Litz-Mac-arm64.zip "$unpacked"
app="$unpacked/Litz.app"
codesign --verify --deep --strict --verbose=2 "$app"
bundle="$app/Contents"
[[ $(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$bundle/Info.plist") == site.litzs.mac ]]
[[ $(/usr/libexec/PlistBuddy -c 'Print :NSExtension:NSExtensionPointIdentifier' \
      "$bundle/PlugIns/LitzWidgets.appex/Contents/Info.plist") == com.apple.widgetkit-extension ]]
[[ -s "$bundle/Resources/Litz.icns" ]]
[[ -s "$bundle/Resources/WenKai.ttf" ]]
cmp "$bundle/Resources/SourceRevision.txt" build/commit.txt
if find "$app" -type f | grep -E -i '(\.swift|\.p12|\.key|\.pem|\.mobileprovision|\.provisionprofile|\.env|\.json|\.entitlements|\.sqlite|\.log)$'; then
    echo 'Unexpected file in app bundle' >&2
    exit 1
fi
# The packaged app must survive startup. Credentials are absent on the hosted runner.
"$bundle/MacOS/Litz" &
probe=$!
trap 'kill "$probe" 2>/dev/null || true' EXIT
sleep 5
kill -0 "$probe"
kill "$probe"
wait "$probe" || [[ $? -eq 143 ]]
trap - EXIT
echo "Verified the archived arm64 app starts and stays alive."
proof="$stage/Capture.app/Contents"
mkdir -p "$proof/MacOS" "$proof/Resources" build/previews
cp Resources/Info.plist "$proof/Info.plist"
/usr/libexec/PlistBuddy -c 'Set :CFBundleIdentifier site.litzs.capture' \
    -c 'Set :CFBundleExecutable Capture' "$proof/Info.plist"
cp "$bundle/Resources/WenKai.ttf" "$bundle/Resources/Litz.png" "$proof/Resources/"
cp "$bundle/Resources/"litz_{flowers,music,stretch}.png "$proof/Resources/"
xcrun swiftc "${flags[@]}" -D LITZ_CAPTURE Core/*.swift Computer/*.swift Shared/*.swift App/*.swift Tools/Capture.swift \
    -o "$proof/MacOS/Capture"
"$proof/MacOS/Capture" "$PWD/build/previews"
for page in home home-dark compact menu cards connection devices feeds audio menu-popover desktop standalone \
            computer-setup computer computer-dark computer-menu; do
    [[ -s "build/previews/$page.png" ]]
done
