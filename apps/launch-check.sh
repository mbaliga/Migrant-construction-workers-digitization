#!/usr/bin/env bash
# Opens each beta APK on the running emulator, walks its first screens and fails when it crashes or shows nothing. Usage: launch-check.sh DIR_WITH_APKS
set -euo pipefail
adb="${ANDROID_HOME:?}/platform-tools/adb"; mkdir -p shots; bad=0
dump() { for _ in 1 2 3 4 5; do "$adb" shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 && "$adb" pull /sdcard/ui.xml "$1" > /dev/null 2>&1 && return; sleep 2; done; }
words() { grep -o 'text="[^"]\{1,\}"' "$1" | sed 's/^text=//' | tr '\n' ' ' | cut -c1-600; }
shot() { sleep 2; "$adb" exec-out screencap -p > "shots/$1.png"; dump "shots/$1.xml"; echo "$1 shows: $(words "shots/$1.xml")"; }
# tap WORDS on the screen last dumped to FILE
tap() {
  local at; at="$(grep -o "<node[^>]*text=\"$1\"[^>]*>" "$2" | head -1 | sed 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]".*/\1 \2 \3 \4/' || true)"
  [ -n "$at" ] || { echo "::error::no '$1' to tap"; bad=1; return 0; }
  read -r x1 y1 x2 y2 <<< "$at"; "$adb" shell input tap $(((x1 + x2) / 2)) $(((y1 + y2) / 2))
}
for app in worker field; do
  id="support.ankita.$app.beta"
  "$adb" install -r "$1/ankita-$app-beta.apk" > /dev/null
  "$adb" logcat -c
  "$adb" shell am start -W -n "$id/support.ankita.$app.MainActivity" | grep -E 'Status|TotalTime'
  sleep 6; shot "$app"
  grep -q 'Beta: sample data only' "shots/$app.xml" || { echo "::error::$app does not show the beta notice"; bad=1; }
  if [ "$app" = worker ]; then
    tap తెలుగు shots/worker.xml; sleep 2; shot worker-te
    "$adb" shell am force-stop "$id"; "$adb" shell pm clear "$id" > /dev/null; "$adb" shell am start -W -n "$id/support.ankita.$app.MainActivity" > /dev/null; sleep 3
    tap हिन्दी shots/worker.xml; sleep 2; shot worker-hi
    "$adb" shell am force-stop "$id"; "$adb" shell pm clear "$id" > /dev/null; "$adb" shell am start -W -n "$id/support.ankita.$app.MainActivity" > /dev/null; sleep 3
    for one in اردو ଓଡ଼ିଆ भोजपुरी ಕನ್ನಡ தமிழ்; do   # every language is in the shrunk build, too
      tap "$one" shots/worker.xml; sleep 2; shot "worker-$one"
      grep -q 'Your mobile number' "shots/worker-$one.xml" && { echo "::error::$one: the words are English"; bad=1; }
      "$adb" shell am force-stop "$id"; "$adb" shell pm clear "$id" > /dev/null; "$adb" shell am start -W -n "$id/support.ankita.$app.MainActivity" > /dev/null; sleep 3
    done
    tap English shots/worker.xml; sleep 2; shot worker-phone
    tap 'New SIM? Sign in with your PIN' shots/worker-phone.xml; sleep 1; shot worker-pin
  else
    tap 'Sign in with your mobile number' shots/field.xml; sleep 1; shot field-phone
    grep -q 'text="Mobile number"' shots/field-phone.xml || { echo "::error::field does not ask for the mobile number"; bad=1; }
  fi
  if "$adb" logcat -d -b crash | grep -q "$id"; then echo "::error::$app crashed"; "$adb" logcat -d -b crash | head -40; bad=1; fi
  "$adb" shell pidof "$id" > /dev/null || { echo "::error::$app is not running after start"; bad=1; }
done
exit "$bad"
