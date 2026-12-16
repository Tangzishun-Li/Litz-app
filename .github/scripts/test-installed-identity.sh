#!/usr/bin/env bash
# Offline boundary cases for the same checks used on the hosted emulator.
set -euo pipefail
pkg=site.litzs.pulse
work=$(mktemp -d "$RUNNER_TEMP/identity-fixture.XXXXXXXX")
. "$(dirname "$0")/upgrade-official.sh"

sleep() { :; }
adb() {
    case "$*" in
        "shell dumpsys package $pkg")
            if [[ "$scenario" == stale || ! -f "$work/observed" ]]; then
                touch "$work/observed"
                echo ' versionName=5.2.3'
            else
                echo '   versionName=5.2.4-reader   '
            fi
            echo '    firstInstallTime=2026-01-01 12:34:56'
            ;;
        "shell pm list packages -U $pkg")
            echo "package:$pkg.test uid:300"
            if [[ "$scenario" != missing ]]; then echo "package:$pkg uid:201"; fi
            ;;
        "shell am force-stop $pkg") echo 'stopped' > "$work/state" ;;
        "shell am start -W -n $pkg/.MainActivity -a android.intent.action.MAIN")
            echo launch >> "$work/launches"
            echo starting > "$work/state"
            echo "Status: ok"
            ;;
        "shell pidof $pkg")
            case "$(cat "$work/state")" in
                stopped) return 1 ;;
                starting) echo waking > "$work/state"; return 1 ;;
                waking) echo started > "$work/state"; echo 100 ;;
                started) if [[ "$scenario" == restarted ]]; then echo 101; else echo 100; fi ;;
            esac
            ;;
        "shell dumpsys activity activities")
            if [[ "$scenario" != background ]]; then echo "topResumedActivity $pkg/.MainActivity"; fi
            ;;
        *) echo "Unexpected device operation" >&2; exit 2 ;;
    esac
}
scenario=delayed
installed_identity 5.2.4-reader > "$work/proof"
printf '201\n2026-01-01 12:34:56\n' | cmp - "$work/proof"
for scenario in stale missing; do
    if installed_identity 5.2.4-reader > "$work/bad" 2> "$work/detection"; then exit 1; fi
    grep -Fq 'Package manager did not provide' "$work/detection"
    test ! -s "$work/bad"
done
scenario=delayed
official_start
for scenario in restarted background; do
    if official_start > "$work/log" 2> "$work/detection"; then exit 1; fi
    grep -Eq 'exited or restarted|lost the foreground' "$work/detection"
done
test "$(wc -l < "$work/launches")" -eq 3
echo "Verified delayed identity, wrong version, missing UID, delayed PID, process restart and foreground loss."
