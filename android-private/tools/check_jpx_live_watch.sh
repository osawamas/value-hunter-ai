#!/usr/bin/env bash
set -euo pipefail
mkdir -p jpx-live-watch
apk=android-private/app/build/outputs/apk/debug/app-debug.apk
test_apk=android-private/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
buildtools=$(find "${ANDROID_HOME:?}/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
app=$("$buildtools/aapt" dump badging "$apk" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
test_app=$("$buildtools/aapt" dump badging "$test_apk" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
test -n "$app" && test -n "$test_app"
adb install "$apk"
adb install "$test_apk"
timeout 400 adb shell am instrument -w -e jpx_live_watch true \
    "$test_app/jp.valuehunter.privatewatch.JpxPdfGeometryProbe" | tee jpx-live-watch/worker.txt
# Read back the cache only after production monitoring. Nothing is seeded into the device.
cache=$(mktemp)
if adb exec-out run-as "$app" cat shared_prefs/jpx-automatic-finance-v1.xml > "$cache"; then
    python3 android-private/tools/export_jpx_finance_seed.py "$cache" jpx-live-watch/official-finance.json || true
fi
rm -f "$cache"
adb exec-out run-as "$app" cat no_backup/jpx-assessment.json > jpx-live-watch/assessment.json || true
adb logcat -d -s AndroidRuntime:E WM-WorkerWrapper:E > jpx-live-watch/worker-errors.txt
adb shell am start -W -n "$app/jp.valuehunter.privatewatch.SplashActivity" >/dev/null
sleep 20
adb exec-out screencap -p > jpx-live-watch/dashboard.png
python3 - <<'PY'
import json
import re
from pathlib import Path
rows = Path('jpx-live-watch/worker.txt').read_text().splitlines()
summary = next((json.loads(row) for row in rows if row.startswith('{"api"')), None)
assert summary is not None, "Instrumentation did not return a market result"
Path('jpx-live-watch/result.json').write_text(json.dumps(summary, indent=2, ensure_ascii=False))
assert re.search(r"配信の公式財務を保存 [1-9]\d*件", summary["diagnostics"]), "No official financial facts imported from the published feed"
for key in ('saved', 'financeStarted', 'financeRowsObserved', 'nextFinanceScheduled'):
    assert summary[key], f"JPX live verification incomplete: {key}"
PY
