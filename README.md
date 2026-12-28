# Badban (بادبان) — Android

<p align="center"><img src="docs/logo.png" alt="Badban logo" width="160"></p>

Native Kotlin + Jetpack Compose (Material 3) redesign (formerly WindBro): a
personal client that routes traffic through Windscribe's HTTPS proxy
servers (port 443) using sing-box (`libbox`) behind Android's
`VpnService` TUN. Persian RTL UI by default, English toggle, Vazirmatn
font, real country flags.

> Personal testing build. Use your own Windscribe account. This is an
> unofficial client; Windscribe's terms may restrict it and the private
> API can change. No real-account testing is done in CI — tests use a
> deterministic fake repository and fake tunnel.

## Version

- App: **2.0.0-beta.5** (versionCode 20005), branch `compose-redesign`
- Engine: **sing-box 1.14.11** `libbox.aar`, built in CI from the
  official source at the pinned release tag/commit (`dd41fd809165ededc39f55d8017713cc7a223b30`),
  NDK 28, Go 1.25.5, `android/arm64` + `android/amd64`. No prebuilt AAR
  is downloaded. Branch builds may reuse a CI-built cache keyed by
  tag+commit+toolchain with SHA-256 verification on restore; tag
  (release) builds always rebuild from source. See
  `tools/build_libbox.sh` and `.github/workflows/android.yml`.
- Signing: debug/test key unless `KEYSTORE_PATH`/`KEYSTORE_PASSWORD`
  secrets are configured. That is fine for personal sideloading, it is
  **not** a production signing identity.

## Security notes (vs the old Android build)

- Proxy hostnames are allowlisted (windscribe.com, totallyacdn.com,
  whiskergalaxy.com, deepstateplatypus.com, staticnetcontent.com) with
  strict DNS-label validation; hostile hosts are dropped from the
  server list and re-checked at config time.
- API domains are hardcoded (`api.`/`assets.` on windscribe.com and
  totallyacdn.com), redirects refused, responses capped at 2 MiB,
  strict parsing, captcha images/solutions bounds-checked.
- The app itself is **not** excluded from the tunnel: API/ping traffic
  goes through the VPN (libbox protects its own sockets). "Connected"
  is only shown after a real HTTPS public-IP probe through the tunnel
  succeeds; otherwise the tunnel is torn down and the state is Failed.
- No local proxy inbound, no process/package bypass rules, public UDP
  rejected, DNS hijacked to fake-IP + DoH-over-proxy, IPv6 routed.
  Private/LAN destinations only bypass with the explicit LAN setting
  (default off).
- Session hash only, AES-GCM with an Android Keystore key. Password and
  2FA are never stored or logged. Logs/diagnostics are redacted.
  Sign-out deletes the server session and wipes local session, logs and
  the fake-IP cache. Backup is disabled.
- Kill switch: Android does not allow a true in-app kill switch. Use
  system VPN settings → Always-on VPN + "Block connections without
  VPN" (the app links there). If the system restarts the service with
  no configuration (no stored proxy credentials), it reports honestly
  instead of pretending to be connected.

## Build & test (CI)

GitHub Actions (`.github/workflows/android.yml`, pinned action SHAs,
minimal permissions) on `compose-redesign`, tags `v*`, and manual
dispatch:

1. Build libbox from pinned source.
2. Unit tests (allowlist, captcha bounds, API parsing, config
   invariants, state machine, redaction), lint, `assembleRelease`
   (R8 + resource shrinking), APK SHA-256.
3. Emulator (API 34, x86_64) instrumented Compose tests: login form,
   mock captcha drag, server list with flags, search, ping mock,
   connect/disconnect with fake tunnel, rapid taps, rotation/process
   recreation, back navigation, sign-out; logcat crash/ANR check;
   screenshots uploaded as artifacts.
4. On tags: GitHub release with APK + `SHA256SUMS` + screenshots.

## Assets

- Flags: flag-icons 7.5.0 (MIT, `tools/LICENSE-flag-icons`),
  pre-rendered PNGs; regenerate with `tools/make_flags.py`.
- Font: Vazirmatn (SIL OFL 1.1, `tools/LICENSE-vazirmatn`).

## Honest limits

- Not yet tested with a real account or on a real phone by the owner;
  CI evidence is emulator + fake tunnel. The real tunnel path
  (VpnService + libbox + probe) compiles and is wired, but only a
  device test proves it end to end.
- "Zero known bugs" is the claim, never "100% bug-free".
