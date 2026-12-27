# Architecture

- `Validation.kt` / `ApiParsing.kt` / `WindscribeApi.kt` — ported from
  the Windows Rust redesign (`validation.rs`, `api.rs`): allowlists,
  bounds, signed requests, 2 MiB cap, no redirects.
- `SingBoxConfig.kt` — pure config generation, golden-tested invariants
  (no mixed inbound, no 20808, no process/package rules, UDP reject,
  fake-IP + DoH, LAN rule only when enabled, final = proxy).
- `TunnelService.kt` — VpnService + libbox `PlatformInterface`; app not
  excluded from TUN; public-IP probe gates the Connected state.
- `TunnelBus.kt` — guarded state machine shared by service, UI and the
  fake tunnel used in tests. Connected is only reachable via Probing.
- `Store.kt` — Keystore-encrypted session, prefs, redacted diagnostics,
  sign-out wipe (session/logs/cache).
- `Repository.kt` — real API vs deterministic fake (tests/previews).
- `AppViewModel.kt` + `Ui.kt` + `CaptchaView.kt` — Compose UI, Persian
  RTL default + English, rapid-tap guards, rotation-safe state.
