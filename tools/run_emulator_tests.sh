#!/usr/bin/env bash
# Runs instrumented tests on the CI emulator and always collects
# screenshots + logcat, even when tests fail. Also captures the Quick
# Settings panel with the Badban tile added (beta.8) before the tests
# uninstall the app.
set -u
mkdir -p screenshots
adb logcat -c

# --- QS tile screenshot: install debug build, put the Badban tile in
# the panel, expand Quick Settings, capture, collapse. Best effort:
# a failure here never fails the test run, the screenshot shows what
# the panel actually looked like.
if gradle :app:installDebug --stacktrace; then
  # Add the Badban tile to the panel (shell command; falls back to
  # the sysui_qs_tiles setting), then capture every QS page so the
  # tile is visible in one of the screenshots wherever it landed.
  adb shell cmd statusbar add-tile app.windbro/.BadbanTileService || \
    adb shell cmd statusbar add-tile app.windbro/app.windbro.BadbanTileService || true
  adb shell settings get secure sysui_qs_tiles || true
  adb shell cmd statusbar expand-settings || true
  sleep 3
  adb exec-out screencap -p > screenshots/14-qs-tile.png || true
  adb shell input swipe 900 800 200 800 300 || true
  sleep 1
  adb exec-out screencap -p > screenshots/14b-qs-tile-page2.png || true
  adb shell input swipe 900 800 200 800 300 || true
  sleep 1
  adb exec-out screencap -p > screenshots/14c-qs-tile-page3.png || true
  adb shell cmd statusbar collapse || true
  ls -lh screenshots/14*.png || true
else
  echo "installDebug failed; skipping QS tile screenshot"
fi

gradle :app:connectedDebugAndroidTest --stacktrace
TEST_STATUS=$?
adb pull /sdcard/Pictures/WindBroScreenshots/. screenshots/ || echo "no screenshots pulled"
adb logcat -d > logcat.txt || true
ls -lh screenshots/ || true
if grep -E "FATAL EXCEPTION|ANR in app.windbro" logcat.txt; then
  echo "CRASH OR ANR FOUND IN LOGCAT"
  exit 1
fi
echo "logcat clean: no FATAL EXCEPTION / ANR for app.windbro"
exit $TEST_STATUS
