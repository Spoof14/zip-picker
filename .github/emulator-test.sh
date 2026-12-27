#!/bin/bash
# Runs the on-device test 40 times, because some crashes only happen now and then.
set -euo pipefail
GITHUB_RUN_NUMBER=99999 ./gradlew assembleDebug
cp app/build/outputs/apk/debug/app-debug.apk newer.apk
./gradlew assembleDebug assembleDebugAndroidTest
adb install -g app/build/outputs/apk/debug/app-debug.apk
adb install -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
failed=0
for i in $(seq 40); do
  adb logcat -b all -c || true
  adb shell rm -rf /sdcard/Download/ZipPicker
  out=$(timeout 90 adb shell am instrument -w -e class io.github.spoof14.zippicker.AppTest \
    io.github.spoof14.zippicker.test/androidx.test.runner.AndroidJUnitRunner || true)
  if grep -q '^OK (2 tests)' <<<"$out"; then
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
if [ "$failed" -gt 0 ]; then
  echo "$failed of 40 runs failed."
  exit 1
fi

# Updating ends the app, and the test with it, so the installed version shows whether it worked.
adb push newer.apk /data/local/tmp/newer.apk
adb shell appops set io.github.spoof14.zippicker REQUEST_INSTALL_PACKAGES allow
out=$(timeout 150 adb shell am instrument -w -e class io.github.spoof14.zippicker.UpdateTest \
  io.github.spoof14.zippicker.test/androidx.test.runner.AndroidJUnitRunner || true)
for i in $(seq 15); do
  if adb shell dumpsys package io.github.spoof14.zippicker | grep -q 'versionCode=99999'; then
    echo "The app updated itself"
    exit 0
  fi
  sleep 2
done
echo "Update FAILED"
echo "$out"
adb logcat -d | grep -E 'zippicker|PackageInstaller' | tail -60
exit 1
