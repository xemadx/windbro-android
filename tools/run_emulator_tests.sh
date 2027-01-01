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

# --- beta.17/beta.18 reverse tests (all five protocols): public mock Windscribe endpoint.
# The reverse chain dials Windscribe THROUGH WARP, so the mock
# must be reachable from the internet: run it on this runner and
# expose raw TCP via a pinggy SSH tunnel. The
# endpoint IP:port is pushed to the emulator for the test.
openssl req -x509 -newkey rsa:2048 -keyout /tmp/mock-key.pem \
  -out /tmp/mock-cert.pem -days 2 -nodes \
  -subj "/CN=example.test" \
  -addext "subjectAltName=DNS:*.example.test,DNS:example.test" \
  >/dev/null 2>&1 || exit 1
python3 tools/mock_connect_proxy.py 18080 /tmp/mock-cert.pem \
  /tmp/mock-key.pem > screenshots/reverse-mock.log 2>&1 &
MOCK_PID=$!
# Raw-TCP public tunnel via pinggy SSH (free, 60 min; the suite
# takes ~11). bore.pub was unreachable from the dev VM, pinggy
# verified working there.
ssh -o StrictHostKeyChecking=no -o ServerAliveInterval=15 \
  -o ExitOnForwardFailure=yes -p 443 -R0:127.0.0.1:18080 \
  tcp@free.pinggy.io > /tmp/pinggy.log 2>&1 &
BORE_PID=$!
BORE_HOST=""; BORE_PORT=""
for i in $(seq 1 30); do
  LINE=$(grep -oE "tcp://[^:[:space:]]+:[0-9]+" /tmp/pinggy.log | head -1)
  if [ -n "$LINE" ]; then
    BORE_HOST=$(echo "$LINE" | sed -E 's|tcp://([^:]+):[0-9]+|\1|')
    BORE_PORT=$(echo "$LINE" | sed -E 's|.*:([0-9]+)|\1|')
    break
  fi
  sleep 2
done
cat /tmp/pinggy.log
if [ -z "$BORE_PORT" ]; then echo "pinggy tunnel failed"; exit 1; fi
BORE_IP=$(getent ahostsv4 "$BORE_HOST" | awk '{print $1}' | head -1)
if [ -z "$BORE_IP" ]; then echo "pinggy host resolve failed"; exit 1; fi
echo "reverse mock endpoint: $BORE_IP:$BORE_PORT"
# Prove the public endpoint answers as a CONNECT proxy before tests.
curl -sk --max-time 20 -x "http://testuser:testpass@$BORE_IP:$BORE_PORT" \
  https://probe.example.test/ | grep -q "BADBAN-TUNNEL-OK" || {
  echo "public mock proxy self-check FAILED"; cat screenshots/reverse-mock.log; exit 1; }
echo "public mock proxy self-check OK"
echo "$BORE_IP $BORE_PORT" > /tmp/reverse-mock.txt
adb push /tmp/reverse-mock.txt /sdcard/Download/reverse-mock.txt || exit 1

gradle :app:connectedDebugAndroidTest --stacktrace
TEST_STATUS=$?
kill $BORE_PID $MOCK_PID 2>/dev/null || true
cat screenshots/reverse-mock.log || true
adb pull /sdcard/Pictures/WindBroScreenshots/. screenshots/ || echo "no screenshots pulled"
for f in $(adb shell ls /sdcard/Download/protocol-*.txt /sdcard/Download/wg-strong.txt /sdcard/Download/smart-engine.txt /sdcard/Download/auto-scan.txt /sdcard/Download/reverse-*.txt 2>/dev/null); do adb pull "$f" screenshots/ || true; done
cat screenshots/protocol-*.txt screenshots/wg-strong.txt screenshots/smart-engine.txt screenshots/auto-scan.txt screenshots/reverse-*.txt || echo "no protocol results pulled"
adb logcat -d > logcat.txt || true
ls -lh screenshots/ || true
if grep -E "FATAL EXCEPTION|ANR in app.windbro" logcat.txt; then
  echo "CRASH OR ANR FOUND IN LOGCAT"
  exit 1
fi
echo "logcat clean: no FATAL EXCEPTION / ANR for app.windbro"
if [ $TEST_STATUS -ne 0 ]; then exit $TEST_STATUS; fi

# --- Signed release APK: fresh install + upgrade chain (beta.18).
# Regression test for "App not installed" (beta.15 on a real phone):
# install the REAL published beta.14, upgrade through the REAL
# published beta.15/beta.16/beta.17, then to this beta.18 build,
# launch the app, then fresh install beta.18 and launch again.
# Every step must succeed.
if [ -z "${BADBAN_KEYSTORE_B64:-}" ]; then echo "keystore secret missing"; exit 1; fi
echo "$BADBAN_KEYSTORE_B64" | base64 -d > /tmp/badban.p12
export KEYSTORE_PATH=/tmp/badban.p12
export KEYSTORE_PASSWORD="${BADBAN_KEYSTORE_PASSWORD:-}"
gradle :app:assembleRelease --stacktrace || exit 1
APK=app/build/outputs/apk/release/app-x86_64-release.apk
# Match the published release signing exactly: v1+v2+v3, same key.
APKSIGNER="$(ls -d "$ANDROID_HOME"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1)"
if [ -n "$APKSIGNER" ]; then
  "$APKSIGNER" sign --min-sdk-version 21 --ks /tmp/badban.p12 --ks-pass env:KEYSTORE_PASSWORD \
    --ks-key-alias badban --v1-signing-enabled true --v2-signing-enabled true \
    --v3-signing-enabled true --v4-signing-enabled false --out "$APK.signed" "$APK" || exit 1
  mv "$APK.signed" "$APK"
  "$APKSIGNER" verify --min-sdk-version 21 --verbose --print-certs "$APK" || exit 1
fi

launch_app() {
  adb shell monkey -p app.windbro -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
  sleep 5
  adb shell pidof app.windbro || { echo "APP DID NOT LAUNCH"; adb logcat -d | tail -100; exit 1; }
  adb shell dumpsys package app.windbro | grep -m1 versionCode
  adb shell dumpsys package app.windbro | grep -m1 versionName
}

adb uninstall app.windbro || true
for v in 14 15 16 17; do
  curl -fL --retry 3 -o /tmp/badban-beta$v.apk \
    https://github.com/xemadx/windbro-android/releases/download/v2.0.0-beta.$v/Badban-2.0.0-beta.$v-x86_64.apk \
    || { echo "beta.$v download failed"; exit 1; }
done
adb install /tmp/badban-beta14.apk || { echo "beta.14 INSTALL FAILED"; exit 1; }
adb shell dumpsys package app.windbro | grep -m1 versionCode
adb install -r /tmp/badban-beta15.apk || { echo "UPGRADE beta.14 -> beta.15 FAILED"; exit 1; }
adb shell dumpsys package app.windbro | grep -m1 versionCode
echo "upgrade beta.14 -> beta.15 (real published APKs) OK"
adb install -r /tmp/badban-beta16.apk || { echo "UPGRADE beta.15 -> beta.16 FAILED"; exit 1; }
adb shell dumpsys package app.windbro | grep -m1 versionCode
echo "upgrade beta.15 -> beta.16 (real published APKs) OK"
adb install -r /tmp/badban-beta17.apk || { echo "UPGRADE beta.16 -> beta.17 FAILED"; exit 1; }
adb shell dumpsys package app.windbro | grep -m1 versionCode
echo "upgrade beta.16 -> beta.17 (real published APKs) OK"
adb install -r "$APK" || { echo "UPGRADE beta.17 -> beta.18 FAILED"; exit 1; }
launch_app
adb exec-out screencap -p > screenshots/15-release-beta18-after-upgrade.png || true
echo "signed release APK upgrade chain + launch OK"
adb uninstall app.windbro || true
adb install "$APK" || { echo "FRESH INSTALL FAILED"; exit 1; }
launch_app
adb exec-out screencap -p > screenshots/16-release-beta18-fresh.png || true
adb install -r "$APK" || { echo "UPGRADE REINSTALL FAILED"; exit 1; }
launch_app
echo "signed release APK fresh install + launch + upgrade reinstall OK"
