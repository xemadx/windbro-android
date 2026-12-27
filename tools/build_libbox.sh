#!/usr/bin/env bash
# Builds libbox.aar from the official sing-box source at a pinned tag and
# verifies the checked-out commit. No prebuilt AAR is downloaded and no
# unverified cache is trusted for release builds (see workflow).
set -euo pipefail

SING_BOX_TAG="v1.14.11"
# Short commit of the v1.14.11 release (verified on the release page).
SING_BOX_COMMIT_PREFIX="dd41fd809165ededc39f55d8017713cc7a223b30"
NDK_VERSION="28.0.13004108"
WORK="${1:-/tmp/sing-box-src}"
OUT="${2:-$PWD/app/libs/libbox.aar}"

export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/$NDK_VERSION"
if [ ! -d "$ANDROID_NDK_HOME" ]; then
  # pipefail + `yes` dies on SIGPIPE once sdkmanager stops reading.
  ( set +o pipefail; yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "ndk;$NDK_VERSION" > /dev/null ) || true
  test -d "$ANDROID_NDK_HOME"
fi

rm -rf "$WORK"
git clone --depth 1 --branch "$SING_BOX_TAG" https://github.com/SagerNet/sing-box "$WORK"
cd "$WORK"
COMMIT="$(git rev-parse HEAD)"
echo "sing-box $SING_BOX_TAG commit $COMMIT"
case "$COMMIT" in
  "$SING_BOX_COMMIT_PREFIX"*) ;;
  *) echo "ERROR: unexpected sing-box commit $COMMIT" >&2; exit 1 ;;
esac

export PATH="$PATH:$(go env GOPATH)/bin"
make lib_install
# arm64 for real phones, amd64 (x86_64) for the CI emulator.
go run ./cmd/internal/build_libbox -target android -platform android/arm64,android/amd64

mkdir -p "$(dirname "$OUT")"
cp libbox.aar "$OUT"
echo "libbox.aar built from sing-box $SING_BOX_TAG ($COMMIT)"
sha256sum "$OUT"
ls -lh "$OUT"
