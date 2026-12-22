#!/usr/bin/env bash
# Opens each beta APK on the running emulator and fails when it crashes or shows nothing. Usage: launch-check.sh DIR_WITH_APKS
set -euo pipefail
adb="${ANDROID_HOME:?}/platform-tools/adb"; mkdir -p shots; bad=0
for app in worker field; do
  id="support.ankita.$app.beta"
  "$adb" install -r "$1/ankita-$app-beta.apk" > /dev/null
  "$adb" logcat -c
  "$adb" shell am start -W -n "$id/support.ankita.$app.MainActivity" | grep -E 'Status|TotalTime'
  sleep 8
  "$adb" exec-out screencap -p > "shots/$app.png"
  "$adb" shell uiautomator dump /sdcard/ui.xml > /dev/null; "$adb" pull -q /sdcard/ui.xml "shots/$app.xml" > /dev/null || "$adb" pull /sdcard/ui.xml "shots/$app.xml" > /dev/null
  echo "$app shows: $(grep -o 'text="[^"]\{1,\}"' "shots/$app.xml" | sed 's/^text=//' | tr '\n' ' ' | cut -c1-600)"
  if "$adb" logcat -d -b crash | grep -q "$id"; then echo "::error::$app crashed on start"; "$adb" logcat -d -b crash | head -40; bad=1; fi
  "$adb" shell pidof "$id" > /dev/null || { echo "::error::$app is not running after start"; bad=1; }
  grep -q 'Beta: sample data only' "shots/$app.xml" || { echo "::error::$app does not show the beta notice"; bad=1; }
done
exit "$bad"
