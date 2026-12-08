#!/usr/bin/env bash
set -euo pipefail
mkdir -p jpx-live-watch
app=jp.valuehunter.privatewatch.diagnostic19
adb install android-private/app/build/outputs/apk/debug/app-debug.apk
adb install android-private/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
timeout 400 adb shell am instrument -w -e jpx_live_watch true \
    "$app.test/jp.valuehunter.privatewatch.JpxPdfGeometryProbe" | tee jpx-live-watch/worker.txt
adb shell am start -W -n "$app/jp.valuehunter.privatewatch.SplashActivity" >/dev/null
sleep 10
adb exec-out screencap -p > jpx-live-watch/dashboard.png
python3 - <<'PY'
import json
from pathlib import Path
rows = Path('jpx-live-watch/worker.txt').read_text().splitlines()
summary = next((json.loads(row) for row in rows if row.startswith('{"api"')), None)
assert summary is not None, "Instrumentation did not return a market result"
Path('jpx-live-watch/result.json').write_text(json.dumps(summary, indent=2, ensure_ascii=False))
for key in ('saved', 'financeStarted', 'financeRowsObserved', 'nextFinanceScheduled'):
    assert summary[key], f"JPX live verification incomplete: {key}"
PY
