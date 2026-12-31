#!/usr/bin/env bash
set -euo pipefail
# Preserve diagnostics before the emulator runner tears down the device.
# ERR must propagate into functions; marker failures are failures too.
set -E
report_failure() {
  local line=$1 status=$2
  echo "Notification probe failed: phase=${current_phase:-setup} line=$line status=$status" >&2
  timeout 15 adb logcat -b crash -d -t 150 || true
  timeout 15 adb logcat -d -t 350 -s AndroidRuntime ActivityManager ActivityTaskManager TestRunner || true
  timeout 15 adb logcat -d -s VHArchiveRepair || true
  timeout 15 adb shell dumpsys activity lastanr || true
  timeout 15 adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp|mTopFocusedDisplayId|mShowingLockscreen" || true
  timeout 15 adb shell dumpsys activity activities | grep -E "topResumedActivity|mResumedActivity|mLastPausedActivity" || true
  # Emit only the app main-thread stack from the test emulator, not a full bugreport.
  timeout 15 adb shell dumpsys dropbox --print data_app_anr | awk '
    /^Process: / { app = ($0 ~ /jp[.]valuehunter[.]privatewatch/); main = 0 }
    app && /^Subject: / { print }
    app && /^"main" / { main = 1; left = 30 }
    main && left-- > 0 { if ($0 == "") main = 0; else print }
  ' || true
  exit "$status"
}
trap 'report_failure "$LINENO" "$?"' ERR

app=${APP_PACKAGE:-jp.valuehunter.privatewatch.diagnostic19}
runner="$app.test/jp.valuehunter.privatewatch.JpxPdfGeometryProbe"
adb install android-private/app/build/outputs/apk/debug/app-debug.apk
adb install android-private/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
grant_notifications() {
  if (( PROBE_API >= 33 )); then
    timeout 30 adb shell pm grant "$app" android.permission.POST_NOTIFICATIONS
  fi
}

run_phase() {
  local phase=$1 file=$2
  current_phase=$phase
  echo "Starting notification probe: $phase"
  timeout 150 adb shell am instrument -w -e alert_phase "$phase" "$runner" | tee "$RUNNER_TEMP/$file"
  if grep -Eq 'INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|shortMsg=|JPX_PDF_GEOMETRY_FAILED' "$RUNNER_TEMP/$file"; then
    echo "Instrumentation reported failure in $phase" >&2
    return 1
  fi
}

reboot_emulator() {
  adb reboot
  timeout 120 adb wait-for-device
  timeout 180 bash -c 'until [[ $(adb shell getprop sys.boot_completed 2>/dev/null | tr -d "\r") == 1 ]]; do sleep 2; done'
  adb shell input keyevent KEYCODE_WAKEUP
  adb shell wm dismiss-keyguard
  # Runtime grants on some emulator images are reset during boot.
  grant_notifications
}

grant_notifications
if [[ ${WP100_VIDEO_ONLY:-false} == true ]]; then
  current_phase=wp100_video
  timeout 75 adb shell am instrument -w -e wp100_video true "$runner" | tee "$RUNNER_TEMP/wp100-video.txt"
  tr -d '\r' < "$RUNNER_TEMP/wp100-video.txt" | grep -x 'WP100_VIDEO_ROTATION_OK'
  exit 0
fi
if [[ ${RECOVERY_ONLY:-false} == true ]]; then
  run_phase recovery market-recovery.txt
  tr -d '\r' < "$RUNNER_TEMP/market-recovery.txt" | grep -x 'MARKET_WIFI_RECOVERY_OK'
  exit 0
fi
if [[ ${COMPOSITE_ONLY:-false} == true ]]; then
  run_phase composite_tiers composite-tiers.txt
  tr -d '\r' < "$RUNNER_TEMP/composite-tiers.txt" | grep -x 'COMPOSITE_MONITORING=1 EVALUATED=1 FORMAL=1 ANDROID_DELIVERED=3 HISTORY=3'
  exit 0
fi
adb shell settings put global stay_on_while_plugged_in 0
if [[ ${FROM_ARCHIVE_REPAIR:-false} != true ]]; then
  run_phase delivery_core alert-core.txt
  tr -d '\r' < "$RUNNER_TEMP/alert-core.txt" | grep -x 'ALERT_CORE_DELIVERY_OK'
  reboot_emulator
  run_phase delivery_core_restore alert-core-restart.txt
  tr -d '\r' < "$RUNNER_TEMP/alert-core-restart.txt" | grep -x 'ALERT_CORE_RESTART_OK'
  timeout 30 adb shell pm clear "$app"
  grant_notifications
  run_phase post alert-post.txt
  tr -d '\r' < "$RUNNER_TEMP/alert-post.txt" | grep -x 'ALERT_SILENT_WAKE_AND_HISTORY_OK'
  tr -d '\r' < "$RUNNER_TEMP/alert-post.txt" | grep -x 'MARKET_WIFI_SWITCH_OK'

  reboot_emulator
  run_phase restore alert-reboot.txt
  tr -d '\r' < "$RUNNER_TEMP/alert-reboot.txt" | grep -x 'ALERT_HISTORY_AFTER_REBOOT_OK'
  tr -d '\r' < "$RUNNER_TEMP/alert-reboot.txt" | grep -x 'US_LISTING_ARCHIVE_AFTER_REBOOT_OK'

  run_phase recovery market-recovery.txt
  tr -d '\r' < "$RUNNER_TEMP/market-recovery.txt" | grep -x 'MARKET_WIFI_RECOVERY_OK'
fi

# A separate reboot fixture starts with its own quote and SEC history.
timeout 30 adb shell pm clear "$app"
grant_notifications
run_phase archive_repair_prep archive-repair-prep.txt
tr -d '\r' < "$RUNNER_TEMP/archive-repair-prep.txt" | grep -x 'US_ARCHIVE_REPAIR_BEFORE_REBOOT_OK'

run_phase interrupted_prepare interrupted-prep.txt
tr -d '\r' < "$RUNNER_TEMP/interrupted-prep.txt" | grep -x 'INTERRUPTED_NOTIFICATION_BEFORE_REBOOT_OK'

reboot_emulator
run_phase archive_repair_resume archive-repair-resume.txt
tr -d '\r' < "$RUNNER_TEMP/archive-repair-resume.txt" | grep -x 'US_ARCHIVE_REPAIR_AFTER_REBOOT_OK'


run_phase interrupted_resume interrupted-resume.txt
tr -d '\r' < "$RUNNER_TEMP/interrupted-resume.txt" | grep -x 'INTERRUPTED_NOTIFICATION_AFTER_REBOOT_OK'

timeout 30 adb shell pm clear "$app"
grant_notifications
run_phase estimated estimated.txt
tr -d '\r' < "$RUNNER_TEMP/estimated.txt" | grep -x 'US_ESTIMATED_DELIVERY_AND_LIMIT_OK'

if (( PROBE_API >= 29 )); then
  run_phase splash_renderer splash-renderer.txt
  tr -d '\r' < "$RUNNER_TEMP/splash-renderer.txt" | grep -x 'VH_RENDERER_FALLBACK_OK'
fi
