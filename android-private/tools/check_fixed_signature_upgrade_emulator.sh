#!/usr/bin/env bash
set -euo pipefail

package=jp.valuehunter.privatewatch.wp100trial4
before=$(find previous-signed -name app-debug.apk -print -quit)
after=$(find next-signed -name app-debug.apk -print -quit)
test -f "$before"
test -f "$after"

adb install "$before"
previous_version=$(adb shell dumpsys package "$package" | sed -n 's/^ *versionCode=\([0-9]*\).*/\1/p')
adb shell "run-as $package mkdir -p no_backup shared_prefs"
adb shell "run-as $package sh -c 'printf upgrade-data > no_backup/vh-upgrade-probe; printf upgrade-prefs > shared_prefs/vh-upgrade-probe'"

adb install -r "$after"
next_version=$(adb shell dumpsys package "$package" | sed -n 's/^ *versionCode=\([0-9]*\).*/\1/p')
test "$next_version" -gt "$previous_version"
test "$(adb shell run-as "$package" cat no_backup/vh-upgrade-probe | tr -d '\r')" = upgrade-data
test "$(adb shell run-as "$package" cat shared_prefs/vh-upgrade-probe | tr -d '\r')" = upgrade-prefs
printf 'VH_FIXED_SIGNED_UPGRADE_STORAGE_OK Build %s → %s\n' "$previous_version" "$next_version"
