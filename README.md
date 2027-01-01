# Badban (بادبان) — Android

<p align="center"><img src="docs/logo.png" alt="Badban logo" width="160"></p>

Native Kotlin + Jetpack Compose (Material 3) redesign (formerly WindBro):
a complete personal client with two tabs on the main screen — **Aether**
(default, direct MASQUE/WARP, no account) and **Windscribe** (your own
account, HTTPS proxy on port 443, optional Aether combination for UDP) —
using sing-box (`libbox`) behind Android's `VpnService` TUN. Persian RTL
UI by default, English toggle, Vazirmatn font, real country flags. One
shared Settings for both tabs; whichever tab you are on is the client
that connects.

> Personal testing build. Use your own Windscribe account. This is an
> unofficial client; Windscribe's terms may restrict it and the private
> API can change. No real-account testing is done in CI — tests use a
> deterministic fake repository and fake tunnel.

## Version

- App: **2.0.0-beta.20** (versionCode 20020), branch `compose-redesign`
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

## beta.20 — server load badge (beta)

- Minimal three-bars + percent load badge (green/amber/red) in
  the server list, on the selected-server card and on the
  reverse-chain server row, from the API `health` field when the
  payload carries it; hidden when it does not (no fabricated
  numbers). Upgrade beta.19 -> beta.20 proven in the emulator.

## beta.19 — stability, MASQUE HTTP/2, tab lock, quality check (beta)

- Stability first: the session IP is pinned; no urltest, no
  periodic reselection/reconnect, no mid-session fallback that
  changes the exit. The watchdog rides out transient probe
  failures on the same tunnel (~3 minutes of consecutive
  two-target failures required), logs provider-side IP rotation
  without reconnecting, and auto-reconnects only the same
  host/endpoint/combo/chain when a leg truly dies.
- MASQUE HTTP/2: first smart attempts stay on the best scanned
  endpoint with a deadline covering the core startup budget;
  the whole connect ladder has a hard time budget (elapsed shown
  live) and failure is a clear Persian error box with the next
  step instead of minutes of silent waiting.
- Tab lock: while connected/connecting on one tab, the opposite
  tab is dimmed and disabled until disconnect.
- Settings: «بررسی کیفیت اینترنت» measures DNS, TCP/UDP
  ping/jitter/loss and all five transports + answered ports,
  grades the network, and applies the best protocol+endpoint in
  one tap. Blocked with a warning while connected.
- Emulator proof: 4-minute MASQUE HTTP/2 stability (other-app
  traffic every 30s, same IP, zero reconnects), killed-leg
  auto-reconnect of the same reverse chain, tab lock both ways,
  quality report/apply, error box, upgrade beta.18 -> beta.19.

## beta.18 — reverse-chain fix (beta)

- Root cause of the beta.17 reverse failure ("Aether alone
  connects, with Combine on even Aether does not"): credentials
  were fetched and the Windscribe hostname was resolved on the
  raw network BEFORE Aether started, and the center hosts were
  probed one by one. On a filtered network the first leg never
  began.
- beta.18: Aether truly connects first; credentials are fetched
  through the Aether SOCKS5 (direct only as fallback), Windscribe
  hosts are probed in parallel by hostname (remote DNS inside
  WARP), the pinned host IP is resolved via DoH through Aether,
  and the smart ladder rotates auto-scanned endpoints instead of
  retrying one dead gateway six times. Emulator proof:
  reverse-chain other-app traffic for all five Aether protocols,
  DoH-through-Aether, upgrade beta.17 -> beta.18, fresh install.
- UI fixes: «بهترین» scan badge is a horizontal pill (never
  vertical), the manual-endpoint chip on the Aether page is a
  compact one-liner, connecting explanations are short and boxed
  under the button, and picking a server from the Aether reverse
  card only sets the chain server -- the button reads
  «اتصال ترکیبی Aether → Windscribe» and runs the reverse chain,
  never a direct Windscribe connect.

## beta.17 — reverse combination in the Aether tab (beta)

- Only after a Windscribe account is signed in, a clear
  **"Combine with Windscribe"** switch appears in the Aether tab,
  mirroring the Windscribe tab's combine switch. On: Aether
  connects first with the selected protocol, then Windscribe
  rides on top of it (sing-box `detour`), final exit IP is
  Windscribe, TCP only in this mode. The selected Windscribe
  server is shown on the card; failure names the leg that
  failed, no silent fallback. Default off.
- Emulator proof: switch absent without account, present with a
  mock account, reverse-chain other-app traffic
  (TUN -> Aether -> Windscribe mock, CONNECT auth marker),
  upgrade beta.16 -> beta.17 and fresh install.

## beta.16 — install-fix release (beta)

- beta.15 failed to install on a real phone ("App not installed")
  although the published APK verifies cleanly (same fixed
  certificate as beta.14, package `app.windbro`, versionCode
  20014 -> 20015, minSdk 26, arm64-v8a, valid v2 signature,
  manifest identical except version). CI had upgrade-tested a
  locally rebuilt x86_64 APK and never verified the exact
  published arm64 asset with apksigner/aapt2.
- beta.16: same fixed signing key, now v1+v2+v3 signing for
  installer compatibility, versionCode 20016, all beta.15
  features kept. CI verifies both release APKs (apksigner
  schemes + certificate fingerprint, aapt2 identity, zipalign)
  and emulator-tests fresh install, the real upgrade chain
  beta.14 -> beta.15 -> beta.16, app launch, and the full
  connection/traffic instrumented suite.

## beta.15 — strong WireGuard + smart obfuscation engine + auto-scan (beta)

- **Strong WireGuard switch** (Aether tab, shown when WireGuard is
  selected, default on): automatically tests obfuscation combos
  (`gfw`/`aggressive`/`light`/`off`), rotates through the saved
  scanned endpoints and alternative ports (4500 first), short
  deadline per attempt, clear live Persian log line naming the
  endpoint/combo being tried. No silent protocol switch; honest
  failure names WireGuard and suggests MASQUE HTTP/2. On a network
  that fully blocks WireGuard UDP it may still not connect.
- **Smart obfuscation engine (all Aether protocols, nothing to
  configure):** tests combinations itself — noize profiles × TLS
  fragment size/delay on HTTP/2 carriers (MASQUE h2/gool/mim),
  opener kinds (stun/quic-v2/off) on HTTP/3 — escalating only on
  failure, connecting with the first combo that really works
  (verified WARP exit). The winning combo is saved per
  network+protocol (transport + DNS fingerprint, no SSID/location
  permission) and tried first next time; if it fails, the ladder
  re-searches and the new winner replaces it. ECH stays off.
- **Auto-scan on connect:** with no manual endpoint saved,
  connecting auto-scans (turbo, real handshakes), shows the stage
  in the UI, and connects to the best endpoint. A manually saved
  endpoint always has priority and no auto-scan runs; clearing it
  returns to automatic. Auto-found endpoints never become manual.
- CI emulator proves WireGuard per booster (gfw, aggressive),
  rotation past a deliberately broken first endpoint, escalation
  to `gfw+fragment(4-8,5-15ms)`, auto-scan/manual-priority/
  clear-returns-to-auto through the real production path, real
  other-app TCP+UDP traffic, screenshots, fixed signing key, and
  upgrade over the real beta.14 APK.

## beta.14 — all Aether protocols + endpoint scanner (beta)

- **Protocol selector (Aether tab):** every Aether protocol except
  Tor/Psiphon — MASQUE HTTP/2 (default), MASQUE HTTP/3, WireGuard,
  gool (WireGuard in MASQUE, HTTP/2 carrier), mim (MASQUE in
  MASQUE, HTTP/2 carrier). The selected protocol is exactly the
  one that connects (no silent switching), the choice is saved,
  `--tls-verify` is mandatory and ECH stays off.
- **Endpoint scanner (shared Settings):** runs the core with
  `--scan turbo|balanced|thorough|verified|ironclad` for the
  selected protocol — real handshake verification, live log,
  results with RTT. Saving an endpoint pins exactly that IP for
  the next connect with the same protocol (`--peer` / `--wg-peer`
  / `--mim-outer`); it can be cleared any time. Scanning is
  blocked while a tunnel is live.
- CI emulator proves real other-app traffic per protocol (where
  the CI network allows it; `PROTOCOL_RESULT` in logcat), a bounded
  turbo scan + connect with the scanned endpoint, and upgrade over
  the real beta.13 APK.

## beta.13 — complete app: Aether tab + Windscribe tab (beta)

- **Aether tab (default):** direct Aether client, no sign-in. MASQUE
  CONNECT-IP over HTTP/2 to Cloudflare WARP, UDP active, WARP exit IP
  shown. If HTTP/2 cannot come up, one bounded HTTP/3 retry, then an
  honest failure — never a silent exit through another path.
- **Windscribe tab:** sign in / add account (captcha, 2FA), flagged
  server list with ping, pinned fastest host. The Windscribe+Aether
  combined mode for UDP stays, with a clear toggle in this tab
  (default on; automatic TCP-only fallback). TCP-only shows the
  Windscribe exit IP.
- Switching tabs never kills a live tunnel; the active client is
  labelled. QS tile follows the active tab. One shared Settings.
- `--tls-verify` is always passed to Aether (its TLS verification is
  off by default; audit finding), with `AETHER_TLS_VERIFY=1` in the
  child environment. ECH stays off (never `--ech`/`AETHER_ECH`):
  gateway pinning can be bypassed when ECH is combined with it.
- CI emulator proves real other-app traffic through the TUN in all
  three modes (Aether-only, Windscribe-only mock, combined) plus
  fallback, and verifies upgrade over the real beta.11 APK.

## beta.11 — Aether / MASQUE mode (UDP)

- Chain: sing-box TUN -> Aether local SOCKS5 (UDP ASSOCIATE) ->
  MASQUE CONNECT-IP over HTTP/2 -> in-app CONNECT bridge (plain
  CONNECT in, TLS + CONNECT + Proxy-Authorization out) -> Windscribe
  HTTPS proxy (443) -> Cloudflare WARP -> internet **with UDP**
  (Telegram calls, games). `--noize off` on the Windscribe-carried
  path (the outer leg already looks like HTTPS; noize fragmentation
  broke the TLS handshake through a CONNECT relay in the prototype).
- Aether is the **unmodified official binary**
  (CluvexStudio/Aether v2.5.0, **AGPL-3.0**), run as a separate
  process from the native library dir (`libaether.so`); no Aether
  code is linked into Badban. CI downloads the arm64 + x86_64
  Android release tarballs with pinned SHA-256 (tarball and binary)
  via `tools/fetch_aether.sh`; the binaries are not committed.
  License: `LICENSES/aether-LICENSE.txt`; source:
  https://github.com/CluvexStudio/Aether (also linked in Settings).
- **On by default**, toggle in Settings. The exit IP becomes the
  WARP exit (shown in the UI as such, with UDP-active state); the
  selected Windscribe location still decides the first leg. First
  connect also provisions a free WARP identity through the proxy,
  so it can take longer (bounded deadline: 70s first run, 40s
  later); the TUN only starts after the WARP exit is verified
  through Aether's SOCKS5 (`warp=on` trace).
- **Automatic fallback**: any Aether/WARP failure — at connect time
  or mid-session (watchdog probes the SOCKS5/WARP path) — falls
  back to the exact beta.10 TCP-only tunnel, live where possible,
  and the UI says so. A 1-hour per-server failure cooldown (cleared
  by toggling the setting or picking another server) keeps later
  connects from paying the Aether deadline again. Turning the
  toggle off restores exact beta.10 behaviour.
- CI emulator proof (mock Windscribe proxy relaying to real
  Cloudflare): other-app TCP exits via WARP (`warp=on`), raw UDP
  DNS replies arrive through the TUN, TCP-only regression still
  passes, and with the WARP leg blocked the fallback carries real
  other-app TCP. The real Windscribe leg (CONNECT to Cloudflare
  gateways, long-lived HTTP/2) is only proven on-device.

## beta.8 (mirroring Windows beta.8)

- Circular power button like Windows — no slider/toggle and no logo
  on the button (logo stays on the app icon and the Quick Settings
  tile); green check / red cross badge on the circle, spinner ring
  while busy, instant touch feedback.
- Quick Settings tile with the Badban logo mark: one tap
  connects with the last selected server or disconnects; subtitle is
  the server name; busy stays tappable so disconnect always wins;
  no session / no selected server / missing VPN consent opens the
  app instead. Tile state syncs from the real connection state on
  every transition (`requestListeningState`). Settings has an
  "add tile" prompt (Android 13+).
- Non-blocking, cancellable connect with an epoch guard: disconnect
  always wins even mid-connect (credential fetch, host probe, engine
  start, watchdog reconnect); probe sockets are closed on disconnect
  and teardown never queues behind a blocking connect. Rapid taps
  mint newer epochs; only the newest can take effect.
- No false "Connected": still only after the real CONNECT+TLS probe
  through the proxy returns a public IP (pinned host, fixed exit IP,
  keepalive, watchdog reconnect to the same host — all preserved).
- Wrong captcha stays on the captcha step with a fresh challenge
  (plus a manual fresh-captcha button); wrong 2FA code highlights
  the 2FA field without clearing username/password.
- Selecting a server never auto-connects; an explicit connect
  button on the server screen (and the power button) connects.
  Free servers first for a free account, Pro after.
- Ping: bounded parallelism (16), hard per-host timeout (3s),
  progressive results, UI never locks.
- Clear Persian errors for common failures (captcha, 2FA,
  credentials, expired session, rate limit, traffic limit, Pro-only
  server, timeout, network, server, VPN permission, probe failure).
- Windows-only beta.8 items have no Android equivalent: WFP kill
  switch, UAC elevation, system tray, installer, DPAPI credential
  storage (Android uses VpnService always-on/block settings, the QS
  tile instead of tray, sideload APK, Android Keystore).

## Security notes (vs the old Android build)

- Proxy hostnames are allowlisted (windscribe.com, totallyacdn.com,
  whiskergalaxy.com, deepstateplatypus.com, staticnetcontent.com) with
  strict DNS-label validation; hostile hosts are dropped from the
  server list and re-checked at config time.
- API domains are hardcoded (`api.`/`assets.` on windscribe.com and
  totallyacdn.com), redirects refused, responses capped at 2 MiB,
  strict parsing, captcha images/solutions bounds-checked.
- The app itself is excluded from the tunnel
  (`addDisallowedApplication`, `auto_detect_interface=false`, exactly
  like the original client — that is what made it connect). Before
  connecting, every candidate host is probed in parallel with a real
  CONNECT+TLS request through the proxy; the fastest host is then
  fixed for the whole session (no urltest group), so the exit IP
  cannot change mid-connection and long-lived sessions (Telegram,
  uploads) are never interrupted by a host switch. "Connected" is
  only shown after that probe returns a public IP. A watchdog then
  probes the same pinned host every 30s (fresh CONNECT+TLS, existing
  connections untouched): if Windscribe rotates the exit IP
  server-side the displayed IP updates in place; if two probes in a
  row fail the tunnel is declared dead and reconnected to the same
  pinned host with backoff (max 5 attempts, "reconnecting" shown),
  never a false "Connected". TCP keepalive (30s) on the proxy
  outbound keeps idle connections and their NAT mapping alive.
- TUN stack is `gvisor`, exactly like the original client. beta.7
  switched to `mixed` and beta.9 showed why that cannot work here:
  the mixed/system TCP stack NAT-rewrites app packets to a kernel
  listener socket owned by this app process, but the app is excluded
  from its own VPN, so Android routed the listener's replies outside
  the TUN — DNS and the proxy probe succeeded ("connected", IP
  shown) while every app TCP connection hung and nothing opened.
  beta.10 restores gVisor (userspace TCP, replies injected into the
  TUN), the original sniff + DNS-hijack rule order and the original
  default-network monitor, keeping TUN MTU 1400 instead of 9000 and
  a live download/upload rate on the connected screen sampled
  once a second from `TrafficStats` for the app's own UID (libbox
  runs in-process, so that UID carries all tunneled bytes).
- Connection path: apps → sing-box TUN (this app) → HTTPS proxy
  (HTTP CONNECT over TLS, port 443) on a Windscribe server directly →
  internet. There is no intermediate server of ours. Each app TCP
  connection becomes its own TLS+CONNECT connection to the Windscribe
  proxy (TCP-in-TCP), which is inherently slower and more loss-
  sensitive than a UDP-based VPN protocol — that ceiling is the
  proxy protocol's, not the config's.
- No local proxy inbound, no process/package bypass rules, public UDP
  rejected in TCP-only mode (carried via Aether/WARP in Aether mode),
  DNS hijacked to fake-IP + DoH-over-proxy, IPv6 routed.
  Private/LAN destinations go direct, exactly like the original.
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
   recreation, and a real-traffic tunnel test: a mock CONNECT proxy
   in the app process (debug source set only) with DNS, HTTP and
   HTTPS requests from the separate test-app process travelling
   through the actual TUN/sing-box/proxy path,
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
