#!/bin/bash
# Runs the on-device test 10 times, because some crashes only happen now and then.
set -euo pipefail
./gradlew assembleDebug assembleDebugAndroidTest
adb install -g app/build/outputs/apk/debug/app-debug.apk
adb install -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb logcat -c
failed=0
for i in $(seq 10); do
  adb shell rm -rf /sdcard/Download/ZipPicker
  out=$(timeout 90 adb shell am instrument -w \
    io.github.spoof14.zippicker.test/androidx.test.runner.AndroidJUnitRunner || true)
  if grep -q '^OK (1 test)' <<<"$out"; then
    echo "Run $i passed"
  else
    failed=$((failed + 1))
    echo "Run $i FAILED"
    echo "$out"
  fi
done
if [ "$failed" -gt 0 ]; then
  echo "$failed of 10 runs failed. Crash log:"
  adb logcat -d -b crash
  exit 1
fi

# Files saved by an earlier install belong to it. Shows how the app treats them after a reinstall.
echo "After reinstalling:"
adb uninstall io.github.spoof14.zippicker
adb install -g app/build/outputs/apk/debug/app-debug.apk
timeout 90 adb shell am instrument -w \
  io.github.spoof14.zippicker.test/androidx.test.runner.AndroidJUnitRunner || true
