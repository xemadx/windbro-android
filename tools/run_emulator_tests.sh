#!/usr/bin/env bash
# Runs instrumented tests on the CI emulator and always collects
# screenshots + logcat, even when tests fail.
set -u
adb logcat -c
gradle :app:connectedDebugAndroidTest --stacktrace
TEST_STATUS=$?
mkdir -p screenshots
adb pull /sdcard/Android/data/app.windbro/files/screenshots/. screenshots/ || echo "no screenshots pulled"
adb logcat -d > logcat.txt || true
ls -lh screenshots/ || true
if grep -E "FATAL EXCEPTION|ANR in app.windbro" logcat.txt; then
  echo "CRASH OR ANR FOUND IN LOGCAT"
  exit 1
fi
echo "logcat clean: no FATAL EXCEPTION / ANR for app.windbro"
exit $TEST_STATUS
