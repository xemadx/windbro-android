#!/usr/bin/env bash
# Fetches the UNMODIFIED official Aether binary (CluvexStudio/Aether,
# AGPL-3.0) for arm64 + x86_64 and installs it as libaether.so in the
# jniLibs folders, so Android extracts it to the native library dir
# where Badban runs it as a separate process (never linked in).
#
# Pinned version + SHA-256 of both the release tarballs and the
# extracted binaries. Any mismatch fails the build loudly. The
# binaries are not committed to this repo; CI fetches them here.
# Source: https://github.com/CluvexStudio/Aether (tag v2.5.0)
# License: LICENSES/aether-LICENSE.txt
set -euo pipefail

AETHER_VERSION="v2.5.0"
BASE="https://github.com/CluvexStudio/Aether/releases/download/${AETHER_VERSION}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fetch() {
  local asset="$1" tar_sha="$2" bin_sha="$3" abi_dir="$4"
  echo "== $asset"
  curl -fsSL -o "$TMP/$asset" "$BASE/$asset"
  echo "$tar_sha  $TMP/$asset" | sha256sum -c -
  mkdir -p "$TMP/extract-$abi_dir"
  tar xzf "$TMP/$asset" -C "$TMP/extract-$abi_dir" aether
  echo "$bin_sha  $TMP/extract-$abi_dir/aether" | sha256sum -c -
  mkdir -p "$ROOT/app/src/main/jniLibs/$abi_dir"
  cp "$TMP/extract-$abi_dir/aether" "$ROOT/app/src/main/jniLibs/$abi_dir/libaether.so"
  chmod 755 "$ROOT/app/src/main/jniLibs/$abi_dir/libaether.so"
  ls -lh "$ROOT/app/src/main/jniLibs/$abi_dir/libaether.so"
}

fetch "aether-android-arm64.tar.gz" \
  "24e5ada7cab528da4c876c6686c3b67f3500a70e4a146139f18a620800c12c5f" \
  "116ba398d5fd83fd95732293a233ba5a5c25753620f1678ccbd096501cef72a1" \
  "arm64-v8a"

fetch "aether-android-x86_64.tar.gz" \
  "5e821701ff77fb083f36101e3a7ed8417a38c407e204e5ff4b270c08221652df" \
  "a58d55fbb3d0bf518783bc8705b14095a6596aeee13cecb14db17b0061bef6b0" \
  "x86_64"

echo "Aether ${AETHER_VERSION} installed (arm64-v8a + x86_64), hashes verified."
