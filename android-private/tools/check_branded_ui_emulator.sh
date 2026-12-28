#!/usr/bin/env bash
set -euo pipefail
app="jp.valuehunter.privatewatch.diagnostic19"
apk="android-private/app/build/outputs/apk/debug/app-debug.apk"
adb install "$apk"
mkdir -p brand-ui-artifacts
adb install android-private/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e alert_phase market_credentials \
    "$app.test/jp.valuehunter.privatewatch.JpxPdfGeometryProbe" | tee brand-ui-artifacts/market-credentials.log
credentials_result=0
grep -q VH_APPROVED_MARKET_CREDENTIALS_OK brand-ui-artifacts/market-credentials.log || credentials_result=$?
adb shell am force-stop "$app"
adb shell pm clear "$app"

activity="$app/jp.valuehunter.privatewatch.SplashActivity"
old_auto=$(adb shell settings get system accelerometer_rotation | tr -d '\r')
old_rotation=$(adb shell settings get system user_rotation | tr -d '\r')
set_rotation() {
    local rotation=$1
    if (( PROBE_API >= 35 )); then
        adb shell wm user-rotation lock "$rotation"
    else
        # Legacy WindowManager may ignore the setting alone while an activity is resumed.
        # Try the explicit rotation command first; retain settings fallback on older builds.
        if ! adb shell wm user-rotation lock "$rotation" 2>/dev/null; then
            adb shell settings put system user_rotation "$rotation"
        else
            adb shell settings put system user_rotation "$rotation"
        fi
    fi
}
restore_rotation() {
    if (( PROBE_API >= 35 )); then
        adb shell wm fixed-to-user-rotation default >/dev/null || true
    fi
    adb shell wm user-rotation free >/dev/null 2>&1 || true
    for key in user_rotation accelerometer_rotation; do
        local value=$old_rotation
        [[ "$key" != accelerometer_rotation ]] || value=$old_auto
        if [[ "$value" == null ]]; then
            adb shell settings delete system "$key" >/dev/null
        else
            adb shell settings put system "$key" "$value" >/dev/null
        fi
    done
}
trap restore_rotation EXIT
adb shell settings put system accelerometer_rotation 0
if (( PROBE_API >= 35 )); then
    adb shell wm fixed-to-user-rotation enabled
fi

wait_for_phase() {
    local phase=$1
    for ((attempt=0; attempt<50; attempt++)); do
        local log
        log=$(adb logcat -d -s 'VhCinematic:I')
        if [[ "$log" == *VH_SPLASH_FALLBACK* ]]; then
            printf "%s\n" "$log" >&2
            echo "Opening fell back to the legacy artwork" >&2
            return 1
        fi
        if [[ "$log" == *"$phase"* ]]; then return; fi
        sleep 0.2
    done
    echo "Opening did not reach $phase" >&2
    adb logcat -d -s 'VhCinematic:I' 'AndroidRuntime:E' 'chromium:E'
    adb shell dumpsys activity activities | grep -E 'ResumedActivity|topResumedActivity' || true
    return 1
}

capture_opening() {
    local orientation=$1 rotation=$2
    adb shell am force-stop "$app"
    set_rotation "$rotation"
    sleep 1
    adb logcat -c
    adb shell am start -W -n "$activity"
    wait_for_phase VH_SPLASH_OPENING
    adb exec-out screencap -p > "brand-ui-artifacts/opening-$orientation-${PROBE_API}.png"
    wait_for_phase VH_SPLASH_COMPLETE
    adb exec-out screencap -p > "brand-ui-artifacts/complete-$orientation-${PROBE_API}.png"
    wait_for_phase VH_SPLASH_DONE
    if cmp -s "brand-ui-artifacts/opening-$orientation-${PROBE_API}.png" \
            "brand-ui-artifacts/complete-$orientation-${PROBE_API}.png"; then
        echo "Opening and completed frames are identical ($orientation)" >&2
        return 1
    fi
}

capture_opening portrait 0
capture_opening landscape 1
set_rotation 0
if (( PROBE_API >= 35 )); then
    current_task() {
        adb shell dumpsys activity activities | awk '/topResumedActivity|mResumedActivity|ResumedActivity:/ && /jp[.]valuehunter[.]privatewatch/ {
            for (i=1; i<=NF; i++) if ($i ~ /^t[0-9]+[}]?$/) { sub(/[}]/,"",$i); print $i; exit }
        }'
    }
    original_task=$(current_task)
    test -n "$original_task" || { adb shell dumpsys activity activities; exit 1; }
    launcher_xml=/sdcard/vh-launcher.xml
    icon=
    for attempt in {1..3}; do
        adb shell input keyevent KEYCODE_HOME
        sleep 1
        read -r width height < <(adb exec-out screencap -p | python3 -c '
import struct, sys
data = sys.stdin.buffer.read()
assert data[:8] == b"\x89PNG\r\n\x1a\n"
print(*struct.unpack(">II", data[16:24]))
')
        adb shell input swipe "$(( width / 2 ))" "$(( height * 9 / 10 ))" "$(( width / 2 ))" "$(( height / 5 ))" 350
        adb shell rm -f "$launcher_xml"
        if ! timeout 12 adb shell uiautomator dump "$launcher_xml" >/dev/null ||
                ! adb exec-out cat "$launcher_xml" >brand-ui-artifacts/launcher-drawer.xml; then
            continue
        fi
        if icon=$(python3 -c '
import re, sys, xml.etree.ElementTree as ET
for n in ET.parse(sys.argv[1]).iter("node"):
    if n.get("text") == "他力本願寺VH" or n.get("content-desc") == "他力本願寺VH":
        x1,y1,x2,y2=map(int,re.findall(r"\d+", n.attrib["bounds"]))
        if x2 > x1 and y2 > y1:
            print((x1+x2)//2, (y1+y2)//2)
            sys.exit(0)
sys.exit(1)
' brand-ui-artifacts/launcher-drawer.xml); then break; fi
    done
    test -n "$icon" || { echo 'Launcher icon missing from app drawer' >&2; exit 1; }
    read -r icon_x icon_y <<< "$icon"
    before=$(adb logcat -d -s 'VhCinematic:I' | grep -c 'MainActivity task=.* open ')
    adb shell input tap "$icon_x" "$icon_y"
    sleep 7
    restored_task=$(current_task)
    if [[ "$restored_task" != "$original_task" ]]; then
        echo "Launcher did not restore original task: expected=$original_task actual=$restored_task"
        adb shell dumpsys activity activities > brand-ui-artifacts/launcher-activities.txt
        adb logcat -d -s 'VhCinematic:I' > brand-ui-artifacts/launcher-events.txt
        exit 1
    fi
    after=$(adb logcat -d -s 'VhCinematic:I' | grep -c 'MainActivity task=.* open ')
    test "$after" = "$before"
    echo "Launcher tap restored home with zero additional opening transitions"
fi
# Wait for the actual home screen, including the first-run communication choice.
home_ready=false
# UIAutomator can return a null root while WebView or rotation is settling.
# Keep the actual home-screen assertion; do not treat a failed dump as success.
for attempt in {1..25}; do
    remote=/data/local/tmp/vh-window.xml
    adb shell rm -f "$remote"
    if ! timeout 12 adb shell uiautomator dump "$remote" >/dev/null ||
            ! adb exec-out cat "$remote" >brand-ui-artifacts/window.xml 2>/dev/null ||
            ! grep -q '</hierarchy>' brand-ui-artifacts/window.xml; then
        sleep 1
        continue
    fi
    screen=$(python3 - <<'PY_SCREEN'
import re
import xml.etree.ElementTree as ET

nodes = ET.parse("brand-ui-artifacts/window.xml").iter("node")
app_nodes = [node for node in nodes if node.get("package") == "jp.valuehunter.privatewatch.diagnostic19"]
for node in app_nodes:
    if {node.get("text"), node.get("content-desc")} & {"通信オフで使う", "閉じる"}:
        bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        if bounds:
            x1, y1, x2, y2 = map(int, bounds.groups())
            print(f"notice {(x1 + x2) // 2} {(y1 + y2) // 2}")
            break
else:
    texts = {node.get("text", "") for node in app_nodes}
    descriptions = {node.get("content-desc", "") for node in app_nodes}
    if any("この項目を確認済みにする" in item for item in texts | descriptions):
        print("wizard")
    elif any("銘柄分析" in item for item in texts | descriptions) and any("割安判定" in item for item in texts | descriptions):
        print("home")
PY_SCREEN
    )
    read -r state x y <<< "$screen"
    case "$state" in
        home) home_ready=true; break ;;
        notice) adb shell input tap "$x" "$y" ;;
        wizard) adb shell input keyevent KEYCODE_BACK ;;
    esac
    sleep 1
done
if [[ "$home_ready" != true ]]; then
    echo "Home navigation did not appear after launch" >&2
    adb exec-out screencap -p > "brand-ui-artifacts/home-unverified-${PROBE_API}.png"
    adb shell dumpsys activity activities | grep -E 'ResumedActivity|topResumedActivity' || true
    adb shell dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' || true
    adb logcat -d -s 'AndroidRuntime:E' 'chromium:E' 'VhCinematic:I'
    adb shell dumpsys activity lastanr > "brand-ui-artifacts/lastanr-${PROBE_API}.txt" 2>&1 || true
    adb logcat -b events -d -s am_anr > "brand-ui-artifacts/anr-events-${PROBE_API}.txt" || true
    exit 1
fi
# Configuration changes can recreate the activity. Do not photograph the
# previous orientation while WindowManager is still applying the rotation.
capture_home_orientation() {
    local orientation=$1 file=$2
    for ((attempt=0; attempt<20; attempt++)); do
        if adb exec-out screencap -p > "$file" && python3 - "$file" "$orientation" <<'PY_ORIENTATION'
import pathlib, struct, sys
data = pathlib.Path(sys.argv[1]).read_bytes()
if len(data) < 24 or data[:8] != b'\x89PNG\r\n\x1a\n':
    sys.exit(1)
w, h = struct.unpack('>II', data[16:24])
sys.exit(0 if (w > h if sys.argv[2] == 'landscape' else h > w) else 1)
PY_ORIENTATION
        then
            # Allow layout recreation to settle, then capture and recheck below.
            sleep 1
            adb exec-out screencap -p > "$file"
            return 0
        fi
        sleep 1
    done
    echo "Home did not rotate to $orientation" >&2
    adb shell settings get system user_rotation || true
    adb shell settings get system accelerometer_rotation || true
    adb shell dumpsys input | grep -E "SurfaceOrientation|SurfaceWidth|SurfaceHeight" || true
    adb shell dumpsys window displays || true
    adb shell dumpsys activity activities | grep -E 'ResumedActivity|topResumedActivity' || true
    return 1
}
capture_home_orientation portrait "brand-ui-artifacts/home-${PROBE_API}.png"
set_rotation 1
capture_home_orientation landscape "brand-ui-artifacts/home-landscape-${PROBE_API}.png"
# ImageView test and bundle hashes run separately in the notification emulator suite.
python3 - <<'PY'
import struct,pathlib
for f in pathlib.Path('brand-ui-artifacts').glob('*.png'):
    data=f.read_bytes()
    assert data[:8]==bytes([137,80,78,71,13,10,26,10])
    w,h=struct.unpack('>II',data[16:24])
    assert min(w,h)>=300 and max(w,h)>=600,(f,w,h)
    assert (w>h if '-landscape-' in f.name else h>w),(f,w,h)
    print(f, w,h)
PY

exit "$credentials_result"
