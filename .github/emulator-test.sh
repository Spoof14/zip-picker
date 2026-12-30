#!/bin/bash
# Runs the on-device test 10 times, because some crashes only happen now and then.
set -euo pipefail
GITHUB_RUN_NUMBER=99999 ./gradlew assembleDebug
cp app/build/outputs/apk/debug/app-debug.apk newer.apk
./gradlew assembleDebug assembleDebugAndroidTest
adb install -g app/build/outputs/apk/debug/app-debug.apk
adb install -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
failed=0
for i in $(seq 10); do
  adb logcat -b all -c || true
  adb shell rm -rf /sdcard/Download/ZipPicker
  out=$(timeout 90 adb shell am instrument -w -e class io.github.spoof14.zippicker.AppTest \
    io.github.spoof14.zippicker.test/androidx.test.runner.AndroidJUnitRunner || true)
  if grep -q '^OK (4 tests)' <<<"$out"; then
    echo "Run $i passed"
  else
    failed=$((failed + 1))
    echo "Run $i FAILED"
    echo "$out"
    # Android notes here why an app's process ended, even if the app itself didn't crash.
    adb logcat -d -b main,system,crash,events > log.txt || true
    grep -E 'zippicker|am_kill|am_proc_died|am_crash|FATAL|Fatal signal|lowmemorykiller|DEBUG  ' log.txt \
      | tail -120 || true
  fi
done
echo "$failed of 10 runs failed."

# Updating in the middle of a download. The update ends the app and the test with it, so the rest is
# checked from here: the new version has to be installed, and finish the download when opened.
work=$(mktemp -d)
cp newer.apk "$work/zip-picker.apk"
head -c 60000000 /dev/urandom > "$work/big.bin"
(cd "$work" && python3 -m zipfile -c big.zip big.bin)
hash() { sha256sum "$1" | cut -d' ' -f1; }
echo "{\"tag_name\":\"v1.0.99999\",\"assets\":[{\"name\":\"zip-picker.apk\",\"digest\":\"sha256:$(hash newer.apk)\",\"browser_download_url\":\"http://127.0.0.1:9100/zip-picker.apk\"}]}" > "$work/latest.json"
python3 .github/range-server.py "$work" 9100 0.1 2> /dev/null &
server=$!
adb reverse tcp:9100 tcp:9100
adb shell rm -rf /sdcard/Download/ZipPicker
adb shell appops set io.github.spoof14.zippicker REQUEST_INSTALL_PACKAGES allow
adb logcat -b all -c || true
out=$(timeout 150 adb shell am instrument -w -e class io.github.spoof14.zippicker.UpdateTest \
  io.github.spoof14.zippicker.test/androidx.test.runner.AndroidJUnitRunner || true)
updated=no
for i in $(seq 15); do
  if adb shell dumpsys package io.github.spoof14.zippicker | grep -q 'versionCode=99999'; then
    updated=yes
    break
  fi
  sleep 2
done
echo "Installed the update: $updated"
adb shell ls -l /sdcard/Download/ZipPicker || true
finished=no
if [ $updated = yes ]; then
  if adb shell ls /sdcard/Download/ZipPicker | grep -q '[.]part$'; then echo "The download was interrupted"; fi
  sleep 5 # Android closes the app if it is opened before the installation has fully finished.
  adb shell am start -n io.github.spoof14.zippicker/.MainActivity
  for i in $(seq 45); do
    if [ "$(adb shell sha256sum /sdcard/Download/ZipPicker/big.bin 2> /dev/null | cut -d' ' -f1)" = "$(hash "$work/big.bin")" ]; then
      finished=yes
      break
    fi
    sleep 2
  done
fi
echo "Finished the download after the update: $finished"
kill $server
if [ $finished = no ]; then
  echo "Update FAILED"
  echo "$out"
  adb logcat -d | grep -E 'zippicker|PackageInstaller|chromium' | grep -v AppsFilter | tail -60 || true
fi
[ $finished = yes ] && [ "$failed" = 0 ]
