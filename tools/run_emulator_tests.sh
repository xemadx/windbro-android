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
  adb shell input swipe 200 800 900 800 300 || true
  sleep 1
  adb exec-out screencap -p > screenshots/14b-qs-tile-page2.png || true
  adb shell input swipe 200 800 900 800 300 || true
  sleep 1
  adb exec-out screencap -p > screenshots/14c-qs-tile-page3.png || true
  adb shell cmd statusbar collapse || true
  ls -lh screenshots/14*.png || true
else
  echo "installDebug failed; skipping QS tile screenshot"
fi

# Install the trafficprobe helper app (separate UID = genuine other
# app inside the VPN) for the real-traffic tunnel test.
gradle :trafficprobe:assembleDebug --stacktrace || exit 1
adb install -r trafficprobe/build/outputs/apk/debug/trafficprobe-debug.apk || exit 1

# Pre-grant VPN permission so the real-traffic tunnel test
# (TunnelTrafficTest) can establish the TUN without a consent dialog.
adb shell appops set app.windbro ACTIVATE_VPN allow || true
adb shell appops get app.windbro ACTIVATE_VPN || true

gradle :app:connectedDebugAndroidTest --stacktrace
TEST_STATUS=$?
adb pull /sdcard/Pictures/WindBroScreenshots/. screenshots/ || echo "no screenshots pulled"
for f in $(adb shell ls /sdcard/Download/protocol-*.txt /sdcard/Download/wg-strong.txt /sdcard/Download/smart-engine.txt /sdcard/Download/auto-scan.txt 2>/dev/null); do adb pull "$f" screenshots/ || true; done
cat screenshots/protocol-*.txt screenshots/wg-strong.txt screenshots/smart-engine.txt screenshots/auto-scan.txt || echo "no protocol results pulled"
adb logcat -d > logcat.txt || true
ls -lh screenshots/ || true
if grep -E "FATAL EXCEPTION|ANR in app.windbro" logcat.txt; then
  echo "CRASH OR ANR FOUND IN LOGCAT"
  exit 1
fi
echo "logcat clean: no FATAL EXCEPTION / ANR for app.windbro"
if [ $TEST_STATUS -ne 0 ]; then exit $TEST_STATUS; fi

# --- Signed release APK: fresh install + upgrade reinstall (beta.9).
# Regression test for "App not installed": the release APK must install
# from zero and upgrade over itself with the fixed signing key.
if [ -z "${BADBAN_KEYSTORE_B64:-}" ]; then echo "keystore secret missing"; exit 1; fi
echo "$BADBAN_KEYSTORE_B64" | base64 -d > /tmp/badban.p12
export KEYSTORE_PATH=/tmp/badban.p12
export KEYSTORE_PASSWORD="${BADBAN_KEYSTORE_PASSWORD:-}"
gradle :app:assembleRelease --stacktrace || exit 1
APK=app/build/outputs/apk/release/app-x86_64-release.apk
# Upgrade over the real previous release (beta.14) with the same
# fixed signing key: install beta.14 first, then upgrade in place.
adb uninstall app.windbro || true
curl -fL --retry 3 -o /tmp/badban-beta14.apk \
  https://github.com/xemadx/windbro-android/releases/download/v2.0.0-beta.14/Badban-2.0.0-beta.14-x86_64.apk \
  || { echo "beta.14 download failed"; exit 1; }
adb install /tmp/badban-beta14.apk || { echo "beta.14 INSTALL FAILED"; exit 1; }
adb shell dumpsys package app.windbro | grep -m1 versionCode
adb install -r "$APK" || { echo "UPGRADE OVER beta.14 FAILED"; exit 1; }
adb shell dumpsys package app.windbro | grep -m1 versionCode
adb shell dumpsys package app.windbro | grep -m1 versionName
echo "signed release APK upgrade over beta.14 OK"
adb uninstall app.windbro || true
adb install "$APK" || { echo "FRESH INSTALL FAILED"; exit 1; }
adb shell dumpsys package app.windbro | grep -m1 versionCode
adb install -r "$APK" || { echo "UPGRADE REINSTALL FAILED"; exit 1; }
echo "signed release APK fresh install + upgrade reinstall OK"
