#!/usr/bin/env bash
set -euo pipefail
app="jp.valuehunter.privatewatch.diagnostic19"
apk="android-private/app/build/outputs/apk/debug/app-debug.apk"
adb install "$apk"
mkdir -p brand-ui-artifacts
adb shell am force-stop "$app" || true
adb shell am start -n "$app/jp.valuehunter.privatewatch.SplashActivity"
sleep 1
adb shell screencap -p /sdcard/vh-splash.png
adb pull /sdcard/vh-splash.png "brand-ui-artifacts/splash-${PROBE_API}.png"
# Wait for the actual home screen, including the first-run communication choice.
home_ready=false
for attempt in {1..15}; do
    if ! timeout 8 adb shell uiautomator dump /sdcard/vh-window.xml >/dev/null; then
        continue
    fi
    adb pull /sdcard/vh-window.xml brand-ui-artifacts/window.xml >/dev/null
    screen=$(python3 - <<'PY_SCREEN'
import re
import xml.etree.ElementTree as ET

nodes = ET.parse("brand-ui-artifacts/window.xml").iter("node")
app_nodes = [node for node in nodes if node.get("package") == "jp.valuehunter.privatewatch.diagnostic19"]
for node in app_nodes:
    if node.get("text") == "通信オフで使う":
        bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        if bounds:
            x1, y1, x2, y2 = map(int, bounds.groups())
            print(f"notice {(x1 + x2) // 2} {(y1 + y2) // 2}")
            break
else:
    if {"ホーム", "相場", "通知", "診断"} <= {node.get("text", "").split("  ")[-1] for node in app_nodes if node.get("clickable") == "true"}:
        print("home")
PY_SCREEN
    )
    read -r state x y <<< "$screen"
    case "$state" in
        home) home_ready=true; break ;;
        notice) adb shell input tap "$x" "$y" ;;
    esac
    sleep 1
done
if [[ "$home_ready" != true ]]; then
    echo "Home navigation did not appear after launch" >&2
    exit 1
fi
adb exec-out screencap -p > "brand-ui-artifacts/home-${PROBE_API}.png"
# ImageView test and bundle hashes run separately in the notification emulator suite.
python3 - <<'PY'
import struct,pathlib
for f in pathlib.Path('brand-ui-artifacts').glob('*.png'):
    data=f.read_bytes()
    assert data[:8]==bytes([137,80,78,71,13,10,26,10])
    w,h=struct.unpack('>II',data[16:24])
    assert w>=300 and h>=600,(f,w,h)
    print(f, w,h)
PY
