#!/bin/bash
# Runs the on-device test 40 times, because some crashes only happen now and then.
set -euo pipefail
./gradlew assembleDebug assembleDebugAndroidTest
adb install -g app/build/outputs/apk/debug/app-debug.apk
adb install -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
failed=0
for i in $(seq 40); do
  adb logcat -b all -c || true
  adb shell rm -rf /sdcard/Download/ZipPicker
  out=$(timeout 90 adb shell am instrument -w \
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
