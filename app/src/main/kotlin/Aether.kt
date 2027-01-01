package app.windbro

import android.content.Context
import android.util.Base64
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Aether / MASQUE (beta.12: Badban is a complete Aether client).
 *
 * Default (Aether tab, no account): sing-box TUN -> Aether local
 * SOCKS5 (UDP ASSOCIATE) -> MASQUE CONNECT-IP over HTTP/2 DIRECT to
 * Cloudflare WARP -> internet with UDP. No upstream, no Windscribe.
 * If direct HTTP/2 cannot come up, TunnelService retries once over
 * HTTP/3 (QUIC) and then fails honestly -- it never silently exits
 * through some other path.
 *
 * Combined (Windscribe tab): MASQUE over HTTP/2 -> [ConnectBridge]
 * (in-app, plain CONNECT in) -> Windscribe HTTPS proxy (TLS 443,
 * CONNECT + Proxy-Authorization) -> Cloudflare WARP -> UDP.
 *
 * Aether itself is the UNMODIFIED official binary (CluvexStudio/Aether
 * v2.5.0, AGPL-3.0), shipped as a separate native executable
 * (libaether.so in the native library dir) and run as a separate
 * process. No Aether code is linked into Badban. License text is in
 * LICENSES/aether-LICENSE.txt in the repo and the source link is shown
 * in Settings. See tools/fetch_aether.sh for the pinned download and
 * SHA-256 verification.
 *
 * This app is excluded from its own TUN (addDisallowedApplication),
 * so the bridge dials the Windscribe proxy directly on the real
 * network, exactly like the existing sing-box http outbound does.
 * Aether only ever talks to 127.0.0.1 (bridge + its SOCKS5), so its
 * sockets can never loop into the TUN either.
 *
 * `--noize off` is deliberate for the Windscribe-carried path: the
 * outer leg already looks like HTTPS to Windscribe, and the prototype
 * showed noize fragmentation breaking the TLS handshake through a
 * CONNECT relay. HTTP/2 (TCP) is required because the Windscribe
 * proxy leg is TCP-only CONNECT.
 */
object AetherInfo {
    const val VERSION = "2.5.0"
    const val SOURCE_URL = "https://github.com/CluvexStudio/Aether"
    const val LICENSE = "AGPL-3.0"
}

class AetherException(message: String) : Exception(message)
class AetherCancelled : Exception("cancelled")

/**
 * Selectable Aether protocols (beta.14). Every protocol except
 * Tor/Psiphon is offered, exactly as ordered; the selected protocol
 * is the one that connects — no silent switch to another protocol.
 * MASQUE HTTP/2 is the default (proven on Emad's phone in beta.13).
 * gool (WireGuard inside MASQUE) and mim (MASQUE inside MASQUE) ride
 * the HTTP/2 carrier (`--h2`, supported by the core for both hops)
 * so they stay TCP-based on filtered networks; WireGuard and
 * MASQUE HTTP/3 are UDP-based and need UDP to pass.
 */
enum class AetherProtocol(val key: String) {
    MASQUE_H2("masque_h2"),
    MASQUE_H3("masque_h3"),
    WIREGUARD("wireguard"),
    GOOL("gool"),
    MIM("mim");

    /** Core flags selecting this protocol. */
    fun flags(): List<String> = when (this) {
        MASQUE_H2 -> listOf("--masque", "--h2")
        MASQUE_H3 -> listOf("--masque", "--h3")
        WIREGUARD -> listOf("--wg")
        GOOL -> listOf("--gool", "--h2")
        MIM -> listOf("--mim", "--h2")
    }

    /** Flag that pins a scanned endpoint for the next connect:
     *  MASQUE/gool name the MASQUE gateway with `--peer`, WireGuard
     *  its endpoint with `--wg-peer`, mim its outer hop with
     *  `--mim-outer` (verified against the Aether v2.5.0 source). */
    fun peerFlag(): String = when (this) {
        WIREGUARD -> "--wg-peer"
        MIM -> "--mim-outer"
        else -> "--peer"
    }

    companion object {
        fun fromKey(key: String?): AetherProtocol =
            entries.firstOrNull { it.key == key } ?: MASQUE_H2
    }
}

/** Endpoint scan modes of the core (`--scan <mode>`), fastest to
 *  most certain. `verified` is the real name; `--stealth` is only an
 *  alias in the core. Every mode verifies candidates with a real
 *  handshake + data-plane probe; ironclad additionally opens a full
 *  tunnel and makes a genuine request through each finalist. */
enum class AetherScanMode(val key: String) {
    TURBO("turbo"),
    BALANCED("balanced"),
    THOROUGH("thorough"),
    VERIFIED("verified"),
    IRONCLAD("ironclad");

    companion object {
        fun fromKey(key: String?): AetherScanMode =
            entries.firstOrNull { it.key == key } ?: TURBO
    }
}

/** One scanned endpoint with its real handshake round-trip. */
data class ScanResult(
    val endpoint: String,
    val rttMs: Double,
    val best: Boolean = false,
)

/** One smart-obfuscation attempt (beta.15): a pinned endpoint
 *  (null = let the core scan/pick), an obfuscation profile
 *  (null = core default for the protocol), optional TLS
 *  ClientHello fragmentation (HTTP/2 carriers) and an optional
 *  HTTP/3 opener packet type. Used by strong WireGuard and by
 *  the automatic escalation chain of the other protocols. */
data class WgStrongAttempt(
    val endpoint: String?,
    val noize: String?,
    val fragment: Boolean = false,
    val opener: String? = null,
    val fragmentSize: String? = null,
    val fragmentDelay: String? = null,
) {
    /** Short human combo name for logs/UI, e.g.
     *  "gfw+fragment(4-8,5-15ms)" or "default". */
    fun comboLabel(): String {
        val parts = mutableListOf(noize ?: "default")
        if (fragment) {
            parts += "fragment" +
                if (fragmentSize != null || fragmentDelay != null) {
                    "(${fragmentSize ?: "8-16"},${fragmentDelay ?: "2-10"}ms)"
                } else ""
        }
        if (opener != null) parts += "opener=$opener"
        return parts.joinToString("+")
    }
}

/** Pure policy helpers (unit-tested). */
object AetherPolicy {
    /** After an Aether failure on a given center, skip Aether for
     *  that center for a while so every connect does not pay the
     *  full Aether deadline before falling back to TCP-only.
     *  Toggling the setting or picking another center clears it. */
    const val FAILURE_COOLDOWN_MS = 60 * 60 * 1000L

    fun shouldSkip(
        nowMs: Long,
        lastFailureAtMs: Long,
        lastFailureCenterKey: String?,
        centerKey: String,
    ): Boolean =
        lastFailureCenterKey == centerKey &&
            lastFailureAtMs > 0 &&
            nowMs - lastFailureAtMs in 0 until FAILURE_COOLDOWN_MS

    /** First run also provisions a free WARP identity through the
     *  proxy, so it gets a longer deadline than later starts (which
     *  reuse the identity and the last known gateway). */
    fun deadlineMs(hasIdentity: Boolean): Long = if (hasIdentity) 40_000L else 70_000L

    fun buildArgs(
        binaryPath: String,
        bridgePort: Int,
        socksPort: Int,
        configPath: String,
    ): List<String> = listOf(
        binaryPath,
        // --tls-verify is mandatory (beta.12, Aether audit): Aether's
        // TLS verification is OFF by default, so without this flag a
        // MITM on the path after the Windscribe proxy could fake the
        // MASQUE gateway / registration API. ECH stays OFF (never
        // pass --ech / AETHER_ECH): the audit found gateway pinning
        // can be bypassed when ECH is combined with it.
        "--masque", "--h2", "--turbo", "-4", "--tls-verify",
        "--upstream", "http://127.0.0.1:$bridgePort",
        "--bind", "127.0.0.1:$socksPort",
        "--config", configPath,
        "--noize", "off",
        "--quick-reconnect",
        "--startup-secs", "45",
        "--log-level", "info",
    )

    enum class DirectTransport { H2, H3 }

    /** Direct Aether (no upstream). HTTP/2 first, exactly as ordered;
     *  HTTP/3 is only the bounded fallback when h2 cannot come up.
     *  --tls-verify mandatory, ECH never passed. Direct keeps
     *  Aether's default noize profile (firewall) instead of "off":
     *  on a filtered network the obfuscation is the point of Aether,
     *  and unlike the CONNECT-relay path nothing here breaks TLS. */
    fun buildDirectArgs(
        binaryPath: String,
        socksPort: Int,
        configPath: String,
        transport: DirectTransport = DirectTransport.H2,
    ): List<String> = listOf(
        binaryPath,
        "--masque",
        if (transport == DirectTransport.H2) "--h2" else "--h3",
        "--turbo", "-4", "--tls-verify",
        "--bind", "127.0.0.1:$socksPort",
        "--config", configPath,
        "--quick-reconnect",
        "--startup-secs", "45",
        "--log-level", "info",
    )

    /** Direct connect deadlines: first run provisions the free WARP
     *  identity directly; the h3 fallback gets a shorter bounded try
     *  so a dead network fails honestly instead of hanging. */
    fun directDeadlineMs(hasIdentity: Boolean, transport: DirectTransport): Long =
        when (transport) {
            DirectTransport.H2 -> if (hasIdentity) 60_000L else 90_000L
            DirectTransport.H3 -> 45_000L
        }

    /** beta.14: exact selected protocol, direct (no upstream).
     *  --tls-verify mandatory, ECH never passed. A saved scanned
     *  [endpoint] is pinned with the protocol's peer flag so the
     *  next connect really uses that IP and skips the scan; an
     *  invalid endpoint is dropped rather than handed to the core. */
    fun buildProtocolArgs(
        binaryPath: String,
        socksPort: Int,
        configPath: String,
        protocol: AetherProtocol,
        endpoint: String? = null,
        noize: String? = null,
        fragment: Boolean = false,
        opener: String? = null,
        fragmentSize: String? = null,
        fragmentDelay: String? = null,
    ): List<String> {
        val args = mutableListOf(binaryPath)
        args += protocol.flags()
        args += listOf("--scan", "turbo", "-4", "--tls-verify")
        if (!endpoint.isNullOrBlank() && isValidEndpoint(endpoint)) {
            args += listOf(protocol.peerFlag(), endpoint.trim())
        }
        // beta.15 smart obfuscation: explicit profile instead of
        // the core default, TLS ClientHello fragmentation for
        // HTTP/2 carriers, opener packet for HTTP/3. Only known
        // values are ever handed to the core.
        if (noize in NOIZE_PROFILES) {
            args += listOf("--noize", noize!!)
        }
        if (fragment) {
            args += "--fragment"
            if (isValidFragmentRange(fragmentSize)) {
                args += listOf("--fragment-size", fragmentSize!!)
            }
            if (isValidFragmentRange(fragmentDelay)) {
                args += listOf("--fragment-delay", fragmentDelay!!)
            }
        }
        if (opener in OPENER_KINDS) {
            args += listOf("--opener", opener!!)
        }
        args += listOf(
            "--bind", "127.0.0.1:$socksPort",
            "--config", configPath,
            "--quick-reconnect",
            "--startup-secs", "45",
            "--log-level", "info",
        )
        return args
    }

    /** Scanner run: same protocol, the chosen `--scan` mode, fresh
     *  scan (`--no-quick-reconnect`), never a pinned endpoint — the
     *  whole point is a real handshake sweep. The core then goes on
     *  to connect; Badban stops it once the best endpoint is known. */
    fun buildScanArgs(
        binaryPath: String,
        socksPort: Int,
        configPath: String,
        protocol: AetherProtocol,
        mode: AetherScanMode,
    ): List<String> {
        val args = mutableListOf(binaryPath)
        args += protocol.flags()
        args += listOf("--scan", mode.key, "-4", "--tls-verify")
        args += listOf(
            "--bind", "127.0.0.1:$socksPort",
            "--config", configPath,
            "--no-quick-reconnect",
            "--startup-secs", "45",
            "--log-level", "info",
        )
        return args
    }

    /** Per-protocol connect deadline. Nested protocols register a
     *  second identity inside the first tunnel on first run, so
     *  they get more room; a dead network still fails honestly. */
    fun protocolDeadlineMs(hasIdentity: Boolean, protocol: AetherProtocol): Long =
        when (protocol) {
            AetherProtocol.MASQUE_H2 -> if (hasIdentity) 60_000L else 90_000L
            AetherProtocol.MASQUE_H3 -> if (hasIdentity) 60_000L else 90_000L
            AetherProtocol.WIREGUARD -> if (hasIdentity) 60_000L else 90_000L
            AetherProtocol.GOOL -> if (hasIdentity) 90_000L else 150_000L
            AetherProtocol.MIM -> if (hasIdentity) 90_000L else 150_000L
        }

    // ---- beta.15: "strong WireGuard" attempt chain ----
    // On Emad's network every protocol connected except plain
    // WireGuard: raw UDP WG is throttled/killed even to a scanned
    // endpoint (tunnel stale, no peer data, 60s timeout). Strong
    // mode therefore tries, in order, stronger obfuscation
    // profiles, the saved scanned endpoints in turn, and common
    // alternative WG ports on those IPs -- each with a short
    // deadline and a clear Persian log line. It never switches to
    // another protocol silently: if every attempt fails, the
    // failure names WireGuard and suggests MASQUE HTTP/2.
    // (--fragment / --opener / --handshake-via only affect
    // TLS/HTTP3 handshakes, so they cannot help raw UDP WG and
    // are deliberately not used here.)

    /** Obfuscation profiles strong mode is allowed to pass. */
    val WG_STRONG_NOIZE_PROFILES = listOf("gfw", "aggressive")

    /** Common alternative WireGuard/WARP UDP ports tried on the
     *  saved endpoint IPs when the scanned port is throttled. */
    val WG_ALT_PORTS = listOf(4500, 2408, 500, 1701, 4443, 8443)

    /** Hard cap on chain length so a dead network fails honestly
     *  in bounded time instead of trying forever. */
    const val WG_STRONG_MAX_ATTEMPTS = 10

    /** Per-attempt deadline: much shorter than the plain 60s WG
     *  deadline, so rotation actually happens. First run also
     *  provisions the WARP identity, so it gets a little more. */
    fun wgStrongAttemptDeadlineMs(hasIdentity: Boolean): Long =
        if (hasIdentity) 20_000L else 30_000L

    /** Env for strong attempts: declare a silent tunnel stale a
     *  bit sooner and do not park a failed endpoint for the core's
     *  default 300s cooldown while Badban is rotating endpoints
     *  itself (each attempt is a fresh core process anyway). */
    val WG_STRONG_ENV = mapOf(
        "AETHER_WG_STALE_SECS" to "15",
        "AETHER_WG_ENDPOINT_COOLDOWN_SECS" to "30",
    )

    /**
     * Builds the ordered strong-WireGuard attempt chain from the
     * saved scanned endpoints (fastest first, may be empty).
     * Order: best endpoint with gfw, then aggressive; next saved
     * endpoints with gfw; then alternative ports (4500 first) on
     * the saved IPs alternating profiles. Duplicates removed,
     * invalid endpoints dropped, capped at [WG_STRONG_MAX_ATTEMPTS].
     * With no saved endpoint the core scans by itself, so the
     * chain is just gfw then aggressive on its own pick.
     */
    fun buildWgStrongAttempts(savedEndpoints: List<String>): List<WgStrongAttempt> {
        val endpoints = savedEndpoints
            .map { it.trim() }
            .filter { isValidEndpoint(it) }
            .distinct()
        if (endpoints.isEmpty()) {
            return WG_STRONG_NOIZE_PROFILES.map { WgStrongAttempt(null, it) }
        }
        val attempts = mutableListOf<WgStrongAttempt>()
        fun add(endpoint: String?, noize: String) {
            val attempt = WgStrongAttempt(endpoint, noize)
            if (attempt !in attempts && attempts.size < WG_STRONG_MAX_ATTEMPTS) {
                attempts += attempt
            }
        }
        // 1) Best scanned endpoint, both strong profiles.
        add(endpoints[0], "gfw")
        add(endpoints[0], "aggressive")
        // 2) Rotate through the other saved scanned endpoints.
        for (endpoint in endpoints.drop(1).take(3)) add(endpoint, "gfw")
        // 3) Lighter profiles on the best endpoint: some networks
        // throttle the heavy obfuscation fingerprint itself.
        add(endpoints[0], "light")
        add(endpoints[0], "off")
        // 4) Alternative ports on the saved IPs (4500 first).
        var profileIndex = 0
        for (port in WG_ALT_PORTS) {
            for (endpoint in endpoints.take(2)) {
                val host = parseConnectAuthority(endpoint)?.first ?: continue
                val alt = if (host.contains(':')) "[$host]:$port" else "$host:$port"
                if (alt == endpoint) continue
                add(alt, WG_STRONG_NOIZE_PROFILES[profileIndex % 2])
                profileIndex++
                if (attempts.size >= WG_STRONG_MAX_ATTEMPTS) break
            }
            if (attempts.size >= WG_STRONG_MAX_ATTEMPTS) break
        }
        return attempts
    }

    /** Every obfuscation profile the core accepts. */
    val NOIZE_PROFILES =
        listOf("off", "light", "firewall", "balanced", "gfw", "aggressive")

    /** HTTP/3 opener packet kinds the core accepts. */
    val OPENER_KINDS = listOf("auto", "stun", "quic-v2", "off")

    /**
     * beta.15 smart obfuscation for the non-WireGuard protocols:
     * start with the profile that is proven on a normal network
     * (core default), and only if that cannot come up escalate
     * automatically to the hard-network settings -- gfw profile
     * plus TLS ClientHello fragmentation on HTTP/2 carriers
     * (MASQUE h2 / gool / mim), gfw plus a different opener
     * packet on HTTP/3. Escalation is failure-driven, so a
     * network where the default works pays nothing.
     * (--handshake-via needs a helper country/URL the user has
     * not configured, so it is deliberately not invented here.)
     */
    fun buildSmartAttempts(
        protocol: AetherProtocol,
        endpoint: String?,
        scanEndpoints: List<String> = emptyList(),
    ): List<WgStrongAttempt> {
        // beta.18: when the endpoint came from auto-scan (never a
        // manual pin), rotate through the other scanned endpoints
        // as the ladder escalates. Retrying one dead gateway six
        // times with different obfuscation cannot fix a gateway
        // failure (e.g. the mim inner-hop TLS pin mismatch seen on
        // the phone: outer connect-ip 200, inner pin rejected) --
        // a different scanned gateway can. The best endpoint is
        // still tried first, exactly as before.
        val rotation = scanEndpoints
            .map { it.trim() }
            .filter { isValidEndpoint(it) }
            .distinct()
        fun ep(index: Int): String? =
            if (rotation.isEmpty()) endpoint else rotation[index % rotation.size]
        return when (protocol) {
            // HTTP/3: opener packet + profile combinations.
            AetherProtocol.MASQUE_H3 -> listOf(
                WgStrongAttempt(ep(0), null),
                WgStrongAttempt(ep(1), "gfw", opener = "stun"),
                WgStrongAttempt(ep(2), "gfw", opener = "quic-v2"),
                WgStrongAttempt(ep(3), "aggressive", opener = "stun"),
                WgStrongAttempt(ep(4), "light", opener = "auto"),
                WgStrongAttempt(ep(5), "gfw", opener = "off"),
            )
            AetherProtocol.WIREGUARD -> listOf(WgStrongAttempt(endpoint, null))
            // HTTP/2 carriers (MASQUE h2 / gool / mim): profile x
            // fragmentation combinations, escalating only on failure.
            // ECH is never used (audit: it can bypass gateway
            // pinning) and --masque-sni values are not invented.
            // beta.19: the first TWO attempts stay on the best
            // scanned endpoint (default, then gfw+fragment -- the
            // combination that defeats SNI filtering). beta.18
            // rotated to a different endpoint on every attempt and
            // killed each attempt at 30s, before the core's own
            // 45s startup budget finished, so on Emad's network
            // MASQUE HTTP/2 never got one full chance on its best
            // gateway and he waited minutes with no error.
            else -> listOf(
                WgStrongAttempt(ep(0), null),
                WgStrongAttempt(ep(0), "gfw", fragment = true),
                WgStrongAttempt(ep(1), "gfw"),
                WgStrongAttempt(
                    ep(2), "gfw", fragment = true,
                    fragmentSize = "4-8", fragmentDelay = "5-15",
                ),
                WgStrongAttempt(
                    ep(3), "aggressive", fragment = true,
                    fragmentSize = "2-4", fragmentDelay = "10-20",
                ),
                WgStrongAttempt(ep(4), "light", fragment = true),
            )
        }
    }

    /** Winner-first ordering: the combo that worked last time on
     *  this network/protocol is tried first (fast reconnect); if
     *  it fails now, the rest of the ladder is the re-search.
     *  The current manual/auto endpoint replaces the winner's
     *  endpoint when one is known, except for WireGuard where
     *  the winning endpoint/port itself is part of the win and
     *  no manual endpoint overrides it. */
    fun orderAttemptsWithWinner(
        ladder: List<WgStrongAttempt>,
        winner: WgStrongAttempt?,
        currentEndpoint: String?,
        manualEndpoint: String?,
        protocol: AetherProtocol,
    ): List<WgStrongAttempt> {
        if (winner == null) return ladder
        val winnerAttempt = when {
            manualEndpoint != null -> winner.copy(endpoint = manualEndpoint)
            protocol == AetherProtocol.WIREGUARD && winner.endpoint != null ->
                winner
            currentEndpoint != null -> winner.copy(endpoint = currentEndpoint)
            else -> winner
        }
        return (listOf(winnerAttempt) + ladder).distinct()
    }

    /** `n` or `a-b` with sane bounds, for fragment size/delay. */
    fun isValidFragmentRange(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        val parts = value.trim().split("-")
        if (parts.size !in 1..2) return false
        val numbers = parts.map { it.toIntOrNull() ?: return false }
        return numbers.all { it in 1..200 } &&
            (numbers.size == 1 || numbers[0] <= numbers[1])
    }

    /** Persisted winning combo, pipe-encoded; validated on load
     *  so a corrupt value can never reach the core. */
    fun encodeWinner(attempt: WgStrongAttempt): String = listOf(
        attempt.endpoint ?: "",
        attempt.noize ?: "",
        if (attempt.fragment) "1" else "0",
        attempt.opener ?: "",
        attempt.fragmentSize ?: "",
        attempt.fragmentDelay ?: "",
    ).joinToString("|")

    fun decodeWinner(raw: String?): WgStrongAttempt? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split("|")
        if (parts.size != 6) return null
        val endpoint = parts[0].takeIf { it.isNotBlank() }
        if (endpoint != null && !isValidEndpoint(endpoint)) return null
        val noize = parts[1].takeIf { it.isNotBlank() }
        if (noize != null && noize !in NOIZE_PROFILES) return null
        val opener = parts[3].takeIf { it.isNotBlank() }
        if (opener != null && opener !in OPENER_KINDS) return null
        val size = parts[4].takeIf { it.isNotBlank() }
        val delay = parts[5].takeIf { it.isNotBlank() }
        if (size != null && !isValidFragmentRange(size)) return null
        if (delay != null && !isValidFragmentRange(delay)) return null
        return WgStrongAttempt(
            endpoint = endpoint,
            noize = noize,
            fragment = parts[2] == "1",
            opener = opener,
            fragmentSize = size,
            fragmentDelay = delay,
        )
    }

    /** Per-attempt deadline inside a smart-escalation chain:
     *  shorter than the plain single-attempt deadline so the
     *  stronger profile is actually reached on a hard network,
     *  still generous for first-run identity provisioning. */
    fun smartAttemptDeadlineMs(
        protocol: AetherProtocol,
        hasIdentity: Boolean,
        firstAttempt: Boolean = false,
    ): Long = when {
        // beta.19: the first attempt gets the full protocol
        // deadline. The core's own MASQUE startup budget is 45s
        // (--startup-secs), so beta.18's 30s per-attempt kill
        // could abort a slow-but-working HTTP/2 handshake on a
        // filtered network before it ever completed.
        firstAttempt -> protocolDeadlineMs(hasIdentity, protocol)
        protocol == AetherProtocol.GOOL || protocol == AetherProtocol.MIM ->
            if (hasIdentity) 45_000L else 60_000L
        else -> if (hasIdentity) 40_000L else 50_000L
    }

    /** beta.19: hard overall budget for one connect ladder
     *  (after auto-scan). Connecting must never wait without
     *  bound or without an error: when the budget is spent the
     *  ladder stops and the user gets a clear Persian error with
     *  the next step, instead of minutes of silent probing. */
    fun connectBudgetMs(protocol: AetherProtocol): Long = when (protocol) {
        AetherProtocol.GOOL, AetherProtocol.MIM -> 240_000L
        else -> 150_000L
    }

    /** beta.15 auto-scan rule: scan automatically on connect
     *  exactly when the user has NOT saved a manual endpoint for
     *  this protocol. A manual endpoint always wins and no
     *  auto-scan runs; clearing it returns to automatic. */
    fun shouldAutoScan(manualEndpoint: String?): Boolean =
        manualEndpoint.isNullOrBlank()

    /** Auto-scan budget on connect: turbo mode, bounded so
     *  connecting never hangs on the scan itself. */
    const val AUTO_SCAN_TIMEOUT_MS = 75_000L

    /** Overall scanner budget per mode (the core has its own inner
     *  deadlines; this is Badban's outer bound). */
    fun scanTimeoutMs(mode: AetherScanMode): Long = when (mode) {
        AetherScanMode.TURBO -> 120_000L
        AetherScanMode.BALANCED -> 240_000L
        AetherScanMode.THOROUGH -> 360_000L
        AetherScanMode.VERIFIED -> 360_000L
        AetherScanMode.IRONCLAD -> 600_000L
    }

    /** `ip:port` (or `[ipv6]:port`) with a real port. The port is
     *  required: which port passes is exactly what differs between
     *  networks, so Badban never invents one. */
    fun isValidEndpoint(endpoint: String): Boolean {
        val parsed = parseConnectAuthority(endpoint.trim()) ?: return false
        val host = parsed.first
        return SingBoxConfig.isIpv4(host) || host.contains(':')
    }

    private val scanLineRegex = Regex(
        """(candidate ok|best gateway|wg candidate ok|wg endpoint)\s+(\S+)\s+rtt=([0-9]+(?:\.[0-9]+)?)(ns|µs|us|ms|s)\b"""
    )
    private val wgSelectedRegex = Regex(
        """selected WireGuard endpoint\s+(\S+)"""
    )

    /**
     * Parses one core scanner log line (formats verified against
     * the Aether v2.5.0 source and the earlier prototype run):
     * `[+] candidate ok <IP:port> rtt=...`,
     * `[+] best gateway <IP:port> rtt=...`,
     * `[+] wg candidate ok ...`, `[+] wg endpoint ...`.
     * RTT is a Rust Duration debug value (ns/µs/ms/s).
     */
    fun parseScanLine(line: String): ScanResult? {
        scanLineRegex.find(line)?.let { match ->
            val endpoint = match.groupValues[2]
            if (!isValidEndpoint(endpoint)) return null
            val value = match.groupValues[3].toDoubleOrNull() ?: return null
            val rttMs = when (match.groupValues[4]) {
                "ns" -> value / 1_000_000.0
                "µs", "us" -> value / 1_000.0
                "ms" -> value
                "s" -> value * 1_000.0
                else -> return null
            }
            val kind = match.groupValues[1]
            return ScanResult(
                endpoint = endpoint,
                rttMs = rttMs,
                best = kind == "best gateway" || kind == "wg endpoint",
            )
        }
        wgSelectedRegex.find(line)?.let { match ->
            val endpoint = match.groupValues[1]
            if (isValidEndpoint(endpoint)) {
                return ScanResult(endpoint = endpoint, rttMs = 0.0, best = true)
            }
        }
        return null
    }

    /** Dedup by endpoint (keep the fastest sighting), fastest first;
     *  a `best` sighting marks the endpoint as the core's pick. */
    fun mergeScanResults(results: List<ScanResult>): List<ScanResult> {
        val byEndpoint = linkedMapOf<String, ScanResult>()
        for (result in results) {
            val current = byEndpoint[result.endpoint]
            byEndpoint[result.endpoint] = when {
                current == null -> result
                result.rttMs > 0 && (current.rttMs == 0.0 || result.rttMs < current.rttMs) ->
                    result.copy(best = result.best || current.best)
                else -> current.copy(best = current.best || result.best)
            }
        }
        return byEndpoint.values.sortedWith(
            compareBy<ScanResult> { if (it.rttMs > 0) it.rttMs else Double.MAX_VALUE }
        )
    }
}

/** Parsed Cloudflare trace (exit IP + warp status). */
data class WarpTrace(val ip: String, val warpOn: Boolean, val loc: String?)

fun parseWarpTrace(body: String): WarpTrace? {
    val fields = body.lineSequence()
        .mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }
        .toMap()
    val ip = fields["ip"] ?: return null
    if (!SingBoxConfig.isIpv4(ip) && !ip.contains(':')) return null
    val warp = fields["warp"] ?: return null
    return WarpTrace(ip = ip, warpOn = warp == "on" || warp == "plus", loc = fields["loc"])
}

/** Reads HTTP headers byte-wise (no buffering, so no tunnel bytes are
 *  prefetched past the header terminator). Returns header text. */
internal fun readHttpHeaders(input: InputStream, cap: Int = 16_384): String {
    val sb = StringBuilder()
    var prev = 0
    while (sb.length < cap) {
        val b = input.read()
        if (b < 0) break
        sb.append(b.toChar())
        if (prev == '\r'.code && sb.endsWith("\n\r\n")) break
        prev = b
    }
    return sb.toString()
}

/** Parses a CONNECT authority "host:port" (host may be [ipv6]). */
internal fun parseConnectAuthority(authority: String): Pair<String, Int>? {
    val trimmed = authority.trim()
    val host: String
    val portText: String
    if (trimmed.startsWith("[")) {
        val close = trimmed.indexOf(']')
        if (close < 0 || close + 1 >= trimmed.length || trimmed[close + 1] != ':') return null
        host = trimmed.substring(1, close)
        portText = trimmed.substring(close + 2)
    } else {
        val idx = trimmed.lastIndexOf(':')
        if (idx <= 0) return null
        host = trimmed.substring(0, idx)
        portText = trimmed.substring(idx + 1)
    }
    val port = portText.toIntOrNull() ?: return null
    if (host.isBlank() || host.any { it.isWhitespace() } || port !in 1..65535) return null
    return host to port
}

/**
 * Local CONNECT bridge inside the app: plain HTTP CONNECT in (from
 * Aether's `--upstream http://127.0.0.1:<port>`), TLS + CONNECT +
 * Proxy-Authorization out to the pinned Windscribe proxy host.
 * Credentials live only in memory; they are never logged.
 *
 * In the debug emulator test [useTls] is false and the "proxy" is the
 * local mock CONNECT proxy; production always uses TLS on 443 with
 * hostname verification against the pinned host's name.
 */
class ConnectBridge(
    private val proxyIp: String,
    private val proxyPort: Int,
    private val proxyHostname: String?,
    private val useTls: Boolean,
    private val creds: ProxyCreds,
    private val onEvent: (String) -> Unit = {},
) {
    @Volatile private var server: ServerSocket? = null
    private val sockets: MutableSet<Socket> =
        Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())

    val port: Int get() = server?.localPort ?: 0

    fun start(): Int {
        stop()
        val socket = ServerSocket(0, 64, java.net.InetAddress.getByName("127.0.0.1"))
        server = socket
        Thread {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                sockets += client
                Thread { handle(client) }
                    .apply { isDaemon = true; name = "badban-bridge-conn" }.start()
            }
        }.apply { isDaemon = true; name = "badban-bridge" }.start()
        return socket.localPort
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }

    private fun handle(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = 20_000
            client.tcpNoDelay = true
            client.keepAlive = true
            val clientIn = client.getInputStream()
            val headers = readHttpHeaders(clientIn)
            val requestLine = headers.lineSequence().firstOrNull() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2 || !parts[0].equals("CONNECT", ignoreCase = true)) {
                client.getOutputStream().write(
                    "HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII)
                )
                return
            }
            val authority = parts[1]
            if (parseConnectAuthority(authority) == null) {
                client.getOutputStream().write(
                    "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII)
                )
                return
            }
            val raw = Socket()
            sockets += raw
            raw.tcpNoDelay = true
            raw.keepAlive = true
            raw.connect(InetSocketAddress(proxyIp, proxyPort), 12_000)
            val up: Socket = if (useTls) {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = factory.createSocket(
                    raw, proxyHostname ?: proxyIp, proxyPort, true
                ) as SSLSocket
                sockets += ssl
                ssl.soTimeout = 15_000
                ssl.sslParameters = ssl.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                }
                ssl.startHandshake()
                ssl
            } else {
                raw
            }
            upstream = up
            val auth = Base64.encodeToString(
                "${creds.username}:${creds.password}".toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP,
            )
            up.getOutputStream().write(
                ("CONNECT $authority HTTP/1.1\r\n" +
                    "Host: $authority\r\n" +
                    "Proxy-Authorization: Basic $auth\r\n" +
                    "Proxy-Connection: keep-alive\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            up.getOutputStream().flush()
            val responseHeaders = readHttpHeaders(up.getInputStream())
            val statusLine = responseHeaders.lineSequence().firstOrNull() ?: ""
            onEvent("bridge CONNECT $authority -> $statusLine")
            if (!statusLine.contains(" 200")) {
                client.getOutputStream().write(
                    "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII)
                )
                return
            }
            client.getOutputStream().write(
                "HTTP/1.1 200 Connection Established\r\n\r\n"
                    .toByteArray(Charsets.US_ASCII)
            )
            client.getOutputStream().flush()
            // Long-lived MASQUE HTTP/2 stream: no read timeouts from
            // here on; teardown closes the tracked sockets.
            client.soTimeout = 0
            up.soTimeout = 0
            relay(client, up)
        } catch (e: Exception) {
            onEvent("bridge error ${e.javaClass.simpleName}: ${Redact.text(e.message ?: "")}")
        } finally {
            sockets -= client
            runCatching { client.close() }
            upstream?.let {
                sockets -= it
                runCatching { it.close() }
            }
        }
    }

    private fun relay(a: Socket, b: Socket) {
        val up = Thread {
            runCatching { copy(a.getInputStream(), b.getOutputStream()) }
            runCatching { b.shutdownOutput() }
        }.apply { isDaemon = true; name = "badban-bridge-relay" }
        up.start()
        runCatching { copy(b.getInputStream(), a.getOutputStream()) }
        runCatching { a.shutdownOutput() }
        runCatching { up.join(5_000) }
    }

    private fun copy(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(32_768)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            output.flush()
        }
    }
}

/** SOCKS5 probe through Aether: CONNECT www.cloudflare.com:443, TLS,
 *  GET /cdn-cgi/trace. Proves the SOCKS5 leg carries real TCP and the
 *  exit really is WARP (warp=on), and returns the WARP exit IP. */
object SocksProbe {
    /** Domain trace first; if that fails, the IP-literal trace
     *  (SOCKS CONNECT 1.1.1.1:443, TLS SNI www.cloudflare.com, no
     *  DNS inside Aether at all). beta.19: a hanging in-tunnel
     *  DNS lookup must never look like a dead tunnel to the
     *  watchdog and trigger a reconnect / IP change. */
    fun warpTraceStable(
        socksPort: Int,
        timeoutMs: Int,
        socketRegistry: MutableSet<Socket>? = null,
    ): WarpTrace = runCatching {
        warpTrace(socksPort, timeoutMs, socketRegistry)
    }.getOrElse {
        warpTrace(socksPort, timeoutMs, socketRegistry, ipLiteral = true)
    }

    fun warpTrace(
        socksPort: Int,
        timeoutMs: Int,
        socketRegistry: MutableSet<Socket>? = null,
        ipLiteral: Boolean = false,
    ): WarpTrace {
        val socket = Socket()
        socketRegistry?.add(socket)
        try {
            socket.connect(InetSocketAddress("127.0.0.1", socksPort), timeoutMs)
            socket.soTimeout = timeoutMs
            val out = socket.getOutputStream()
            val input = socket.getInputStream()
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greeting = readExact(input, 2)
            check(greeting[0].toInt() == 0x05 && greeting[1].toInt() == 0x00) {
                "socks greeting refused"
            }
            if (ipLiteral) {
                // 1.1.1.1:443 as IPv4 literal: no DNS anywhere.
                out.write(
                    byteArrayOf(0x05, 0x01, 0x00, 0x01, 1, 1, 1, 1) +
                        byteArrayOf(0x01, 0xBB.toByte())
                )
            } else {
                val host = "www.cloudflare.com".toByteArray(Charsets.US_ASCII)
                out.write(
                    byteArrayOf(0x05, 0x01, 0x00, 0x03, host.size.toByte()) +
                        host + byteArrayOf(0x01, 0xBB.toByte()) // 443
                )
            }
            out.flush()
            val head = readExact(input, 4)
            check(head[0].toInt() == 0x05 && head[1].toInt() == 0x00) {
                "socks CONNECT refused code=${head[1].toInt() and 0xFF}"
            }
            val addrLen = when (head[3].toInt() and 0xFF) {
                0x01 -> 4
                0x04 -> 16
                0x03 -> readExact(input, 1)[0].toInt() and 0xFF
                else -> error("socks CONNECT bad address type")
            }
            readExact(input, addrLen + 2)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(socket, "www.cloudflare.com", 443, true)
                as SSLSocket
            socketRegistry?.add(ssl)
            try {
                ssl.soTimeout = timeoutMs
                ssl.sslParameters = ssl.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                }
                ssl.startHandshake()
                ssl.outputStream.write(
                    ("GET /cdn-cgi/trace HTTP/1.1\r\nHost: www.cloudflare.com\r\n" +
                        "User-Agent: Badban/2.0\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.US_ASCII)
                )
                ssl.outputStream.flush()
                val body = ssl.inputStream.bufferedReader().use { it.readText() }
                    .take(8192)
                val traceBody = body.substringAfter("\r\n\r\n", body)
                return parseWarpTrace(traceBody)
                    ?: error("bad trace body")
            } finally {
                socketRegistry?.remove(ssl)
                runCatching { ssl.close() }
            }
        } finally {
            socketRegistry?.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(buffer, read, count - read)
            if (n < 0) error("socks connection closed early")
            read += n
        }
        return buffer
    }
}

/**
 * One running Aether chain: bridge + Aether process + its SOCKS5.
 * [start] blocks until the WARP exit is verified through the SOCKS5
 * or the deadline passes; on any failure everything is torn down and
 * [AetherException] carries the reason for the TCP-only fallback.
 */
class AetherChain(
    private val context: Context,
    private val onEvent: (String) -> Unit = {},
) {
    @Volatile private var bridge: ConnectBridge? = null
    @Volatile private var process: Process? = null
    @Volatile var socksPort: Int = 0
        private set
    @Volatile var trace: WarpTrace? = null
        private set
    private val lastLogLines = ArrayDeque<String>()

    fun isAlive(): Boolean = process?.isAlive == true

    /** Any provisioned identity (MASQUE, WireGuard, gool inner…)
     *  counts: first-run registration is the slow part. */
    fun hasIdentity(): Boolean {
        val dir = File(context.filesDir, "aether")
        return dir.listFiles()?.any { file ->
            file.name.startsWith("aether") && file.name.endsWith(".toml") &&
                !file.name.contains("lastconn")
        } == true
    }

    /** Combined mode: Aether through the Windscribe proxy bridge. */
    fun start(
        proxyIp: String,
        proxyPort: Int,
        proxyHostname: String?,
        proxyTls: Boolean,
        creds: ProxyCreds,
        deadlineMs: Long,
        isCurrent: () -> Boolean,
        socketRegistry: MutableSet<Socket>? = null,
    ): WarpTrace {
        val binary = binaryFile()
        val workDir = File(context.filesDir, "aether").apply { mkdirs() }
        val bridge = ConnectBridge(
            proxyIp = proxyIp,
            proxyPort = proxyPort,
            proxyHostname = proxyHostname,
            useTls = proxyTls,
            creds = creds,
            onEvent = onEvent,
        )
        this.bridge = bridge
        try {
            val bridgePort = bridge.start()
            socksPort = freePort()
            val args = AetherPolicy.buildArgs(
                binaryPath = binary.absolutePath,
                bridgePort = bridgePort,
                socksPort = socksPort,
                configPath = File(workDir, "aether.toml").absolutePath,
            )
            onEvent(
                "aether starting v${AetherInfo.VERSION} combined bridge=127.0.0.1:$bridgePort " +
                    "socks=127.0.0.1:$socksPort identity=${hasIdentity()}"
            )
            return launch(args, workDir, deadlineMs, isCurrent, socketRegistry)
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    /** Aether-only mode (default tab): direct MASQUE, no upstream,
     *  no account. This app is excluded from its own TUN, so the
     *  Aether process (same UID) dials Cloudflare on the real
     *  network and can never loop into the tunnel. */
    fun startDirect(
        transport: AetherPolicy.DirectTransport,
        deadlineMs: Long,
        isCurrent: () -> Boolean,
        socketRegistry: MutableSet<Socket>? = null,
    ): WarpTrace {
        val binary = binaryFile()
        val workDir = File(context.filesDir, "aether").apply { mkdirs() }
        try {
            socksPort = freePort()
            val args = AetherPolicy.buildDirectArgs(
                binaryPath = binary.absolutePath,
                socksPort = socksPort,
                configPath = File(workDir, "aether.toml").absolutePath,
                transport = transport,
            )
            onEvent(
                "aether starting v${AetherInfo.VERSION} direct transport=$transport " +
                    "socks=127.0.0.1:$socksPort identity=${hasIdentity()}"
            )
            return launch(args, workDir, deadlineMs, isCurrent, socketRegistry)
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    /** beta.14: direct connect with the exact selected protocol
     *  and, when saved, the scanned endpoint pinned for it. */
    fun startProtocol(
        protocol: AetherProtocol,
        endpoint: String?,
        deadlineMs: Long,
        isCurrent: () -> Boolean,
        socketRegistry: MutableSet<Socket>? = null,
        noize: String? = null,
        extraEnv: Map<String, String> = emptyMap(),
        fragment: Boolean = false,
        opener: String? = null,
        fragmentSize: String? = null,
        fragmentDelay: String? = null,
    ): WarpTrace {
        val binary = binaryFile()
        val workDir = File(context.filesDir, "aether").apply { mkdirs() }
        try {
            socksPort = freePort()
            val args = AetherPolicy.buildProtocolArgs(
                binaryPath = binary.absolutePath,
                socksPort = socksPort,
                configPath = File(workDir, "aether.toml").absolutePath,
                protocol = protocol,
                endpoint = endpoint,
                noize = noize,
                fragment = fragment,
                opener = opener,
                fragmentSize = fragmentSize,
                fragmentDelay = fragmentDelay,
            )
            onEvent(
                "aether starting v${AetherInfo.VERSION} protocol=${protocol.key} " +
                    "endpoint=${endpoint ?: "scan"} noize=${noize ?: "default"} " +
                    "fragment=$fragment opener=${opener ?: "auto"} " +
                    "socks=127.0.0.1:$socksPort identity=${hasIdentity()}"
            )
            return launch(
                args, workDir, deadlineMs, isCurrent, socketRegistry, extraEnv,
            )
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    private fun binaryFile(): File {
        val binary = File(context.applicationInfo.nativeLibraryDir, "libaether.so")
        if (!binary.exists()) {
            throw AetherException("aether binary missing from native library dir")
        }
        return binary
    }

    private fun launch(
        args: List<String>,
        workDir: File,
        deadlineMs: Long,
        isCurrent: () -> Boolean,
        socketRegistry: MutableSet<Socket>?,
        extraEnv: Map<String, String> = emptyMap(),
    ): WarpTrace {
        try {
            val builder = ProcessBuilder(args)
                .directory(workDir)
                .redirectErrorStream(true)
            builder.environment()["HOME"] = workDir.absolutePath
            builder.environment()["TMPDIR"] = context.cacheDir.absolutePath
            // Belt and braces with --tls-verify; ECH explicitly off.
            builder.environment()["AETHER_TLS_VERIFY"] = "1"
            builder.environment().remove("AETHER_ECH")
            // beta.19 stability tuning (documented core env):
            // HTTP/2 keepalive every 10s keeps the NAT mapping /
            // filtered-path flow warm, and a 45s answer window
            // rides out transient loss instead of the core
            // declaring the tunnel dead at 20s and reconnecting
            // (which changes the WARP exit IP mid-session). TCP
            // keepalive 30s does the same for tunnelled TCP.
            builder.environment()["AETHER_MASQUE_H2_KEEPALIVE_SECS"] = "10"
            builder.environment()["AETHER_MASQUE_H2_KEEPALIVE_TIMEOUT_SECS"] = "45"
            builder.environment()["AETHER_TCP_KEEPALIVE_SECS"] = "30"
            // beta.15 strong-WG tuning (stale/cooldown); empty for
            // every other path, so their behaviour is unchanged.
            extraEnv.forEach { (key, value) -> builder.environment()[key] = value }
            val proc = builder.start()
            process = proc
            Thread {
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        val clean = Redact.text(line)
                        synchronized(lastLogLines) {
                            lastLogLines.addLast(clean)
                            while (lastLogLines.size > 24) lastLogLines.removeFirst()
                        }
                        android.util.Log.i("BadbanAether", clean)
                    }
                }
            }.apply { isDaemon = true; name = "badban-aether-log" }.start()

            val deadlineAt = System.currentTimeMillis() + deadlineMs
            var lastError = "no attempt"
            while (System.currentTimeMillis() < deadlineAt) {
                if (!isCurrent()) throw AetherCancelled()
                if (!proc.isAlive) {
                    throw AetherException(
                        "aether exited code=${runCatching { proc.exitValue() }.getOrNull()} " +
                            "last=${lastLogSummary()}"
                    )
                }
                val remaining = (deadlineAt - System.currentTimeMillis()).toInt()
                try {
                    val result = SocksProbe.warpTrace(
                        socksPort = socksPort,
                        timeoutMs = minOf(10_000, remaining.coerceAtLeast(1_000)),
                        socketRegistry = socketRegistry,
                    )
                    if (!result.warpOn) {
                        throw AetherException("socks exit is not WARP (warp=off ip=${result.ip})")
                    }
                    trace = result
                    onEvent("aether ready warp ip=${result.ip} loc=${result.loc ?: "?"}")
                    return result
                } catch (e: AetherException) {
                    throw e
                } catch (e: Exception) {
                    lastError = "${e.javaClass.simpleName}: ${Redact.text(e.message ?: "")}"
                }
                var slept = 0L
                while (slept < 1_500L) {
                    if (!isCurrent()) throw AetherCancelled()
                    Thread.sleep(150)
                    slept += 150
                }
            }
            throw AetherException(
                "aether not ready within ${deadlineMs}ms last=$lastError log=${lastLogSummary()}"
            )
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    private fun lastLogSummary(): String = synchronized(lastLogLines) {
        lastLogLines.lastOrNull { it.contains("WARN") || it.contains("ERROR") }
            ?: lastLogLines.lastOrNull()
            ?: ""
    }.take(240)

    fun stop() {
        val proc = process
        process = null
        if (proc != null) {
            runCatching { proc.destroy() }
            val waiter = Thread { runCatching { proc.waitFor() } }
                .apply { isDaemon = true }
            waiter.start()
            runCatching { waiter.join(2_000) }
            if (proc.isAlive) runCatching { proc.destroyForcibly() }
        }
        runCatching { bridge?.stop() }
        bridge = null
        trace = null
    }

    private fun freePort(): Int =
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use {
            it.localPort
        }
}

/**
 * Endpoint scanner (beta.14): runs the unmodified core with
 * `--scan <mode>` for the selected protocol and reads its log —
 * the same approach PattNG uses, written from scratch here (no
 * GPL code copied). Candidates are verified by the core with a
 * real handshake + data-plane probe, so every result is an
 * endpoint that actually answered, with its real RTT.
 *
 * The core goes on to connect after scanning; Badban stops the
 * process as soon as the best endpoint is known (plus a short
 * grace to collect late candidates). Scanning is blocked by the
 * UI while a tunnel is live: a scan inside a live tunnel would
 * measure the tunnel, not the network.
 */
class EndpointScanner(
    private val context: Context,
    private val onLog: (String) -> Unit = {},
    private val onResult: (ScanResult) -> Unit = {},
) {
    @Volatile private var process: Process? = null
    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        val proc = process
        if (proc != null) {
            runCatching { proc.destroy() }
            Thread {
                runCatching { proc.waitFor() }
                if (proc.isAlive) runCatching { proc.destroyForcibly() }
            }.apply { isDaemon = true; name = "badban-scan-kill" }.start()
        }
    }

    /**
     * Blocking scan. Returns merged results fastest-first (empty
     * when nothing answered). Throws [AetherCancelled] on cancel,
     * [AetherException] when the core cannot even start.
     */
    fun scan(
        protocol: AetherProtocol,
        mode: AetherScanMode,
        timeoutMs: Long = AetherPolicy.scanTimeoutMs(mode),
    ): List<ScanResult> {
        cancelled = false
        val binary = File(context.applicationInfo.nativeLibraryDir, "libaether.so")
        if (!binary.exists()) {
            throw AetherException("aether binary missing from native library dir")
        }
        val workDir = File(context.filesDir, "aether").apply { mkdirs() }
        val socksPort = ServerSocket(
            0, 1, java.net.InetAddress.getByName("127.0.0.1")
        ).use { it.localPort }
        val args = AetherPolicy.buildScanArgs(
            binaryPath = binary.absolutePath,
            socksPort = socksPort,
            configPath = File(workDir, "aether.toml").absolutePath,
            protocol = protocol,
            mode = mode,
        )
        val builder = ProcessBuilder(args)
            .directory(workDir)
            .redirectErrorStream(true)
        builder.environment()["HOME"] = workDir.absolutePath
        builder.environment()["TMPDIR"] = context.cacheDir.absolutePath
        builder.environment()["AETHER_TLS_VERIFY"] = "1"
        builder.environment().remove("AETHER_ECH")
        val proc = builder.start()
        process = proc
        onLog("scan start protocol=${protocol.key} mode=${mode.key}")
        val found = mutableListOf<ScanResult>()
        val deadlineAt = System.currentTimeMillis() + timeoutMs
        var bestAtMs = 0L
        // Watchdog: outer timeout + stop shortly after the best
        // endpoint is known (the core would otherwise connect).
        val watchdog = Thread {
            while (proc.isAlive) {
                val now = System.currentTimeMillis()
                val bestAt = bestAtMs
                if (cancelled || now >= deadlineAt ||
                    (bestAt > 0 && now - bestAt >= BEST_GRACE_MS)
                ) {
                    runCatching { proc.destroy() }
                    val waiter = Thread { runCatching { proc.waitFor() } }
                        .apply { isDaemon = true }
                    waiter.start()
                    runCatching { waiter.join(2_000) }
                    if (proc.isAlive) runCatching { proc.destroyForcibly() }
                    break
                }
                Thread.sleep(200)
            }
        }.apply { isDaemon = true; name = "badban-scan-watchdog" }
        watchdog.start()
        try {
            try {
                proc.inputStream.bufferedReader().forEachLine { line ->
                val clean = Redact.text(line)
                onLog(clean)
                android.util.Log.i("BadbanScan", clean)
                AetherPolicy.parseScanLine(clean)?.let { result ->
                    synchronized(found) { found += result }
                    onResult(result)
                    if (result.best && bestAtMs == 0L) {
                        bestAtMs = System.currentTimeMillis()
                    }
                    }
                }
            } catch (e: java.io.IOException) {
                // Android interrupts the blocking pipe read when we
                // destroy the core ourselves (best found / timeout /
                // cancel). Results already collected stay valid;
                // only a read failure with the process still alive
                // and no stop requested is a real error.
                if (!cancelled && proc.isAlive && bestAtMs == 0L &&
                    System.currentTimeMillis() < deadlineAt
                ) {
                    throw e
                }
            }
        } finally {
            runCatching { proc.waitFor() }
            process = null
        }
        if (cancelled) throw AetherCancelled()
        val merged = synchronized(found) { AetherPolicy.mergeScanResults(found) }
        onLog(
            "scan done protocol=${protocol.key} mode=${mode.key} " +
                "results=${merged.size} best=${merged.firstOrNull()?.endpoint ?: "none"}"
        )
        return merged
    }

    companion object {
        /** Collect late candidates briefly after the best is known. */
        const val BEST_GRACE_MS = 2_500L
    }
}
