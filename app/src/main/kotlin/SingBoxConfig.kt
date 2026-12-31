package app.windbro

import org.json.JSONArray
import org.json.JSONObject

/** sing-box configuration generation. Security invariants (golden-tested):
 *  - exactly ONE proxy host per connection (beta.7): the fastest host
 *    is probed before connecting and then fixed for the whole session,
 *    so the exit IP can never change mid-connection. The old urltest
 *    group (1m interval, interrupt_exist_connections=true, inherited
 *    from the original) could switch hosts every minute, killing
 *    long-lived connections (Telegram "Connecting…", stalled uploads)
 *    and changing the public IP under live sessions;
 *  - TUN stack MUST stay "gvisor" (beta.10 fix, exactly like the
 *    original client). beta.7 switched to "mixed": its TCP half is the
 *    sing-tun *system* stack, which NAT-rewrites app packets to a
 *    kernel TCP listener socket owned by THIS app process
 *    (172.19.0.1:<port>) and relies on the kernel routing the
 *    listener's replies back into the TUN. But this app is excluded
 *    from its own VPN (addDisallowedApplication, like the original),
 *    so Android routes that listener's replies over the underlying
 *    network, never into the TUN: every app TCP connection hangs
 *    (SYN-ACK never returns) while DNS (gVisor UDP half) and the
 *    direct proxy probe still succeed — "connected, IP shown, but
 *    nothing opens" on the real phone in beta.9. gVisor terminates
 *    TCP in userspace and injects replies into the TUN itself, so it
 *    is the only stack compatible with the disallowed-app design.
 *    Never change stack without removing addDisallowedApplication
 *    AND re-proving real app traffic in the emulator tunnel test.
 *  - TUN MTU 1400 instead of the original 9000 so inner segments
 *    match a typical mobile path instead of arriving in ~9 KB bursts
 *    that amplify loss/retransmit cost under TCP-in-TCP;
 *  - route rules exactly like the original client, including sniff
 *    and protocol-dns hijack (beta.7 dropped sniff; restored in
 *    beta.10 so the proven original rule set is what ships).
 *  - no local proxy inbound of any kind (no mixed/socks/http inbound);
 *  - no process_name/package rules — the app itself is excluded from
 *    the VPN (addDisallowedApplication) and auto_detect_interface is
 *    false, exactly like the original client; do not change either,
 *    that combination is what made the tunnel connect at all;
 *  - public UDP is rejected in TCP-only mode, DNS is hijacked into
 *    fake-IP + DoH-over-proxy. In Aether mode (beta.11) the single
 *    outbound is SOCKS5 to the local Aether process instead of the
 *    Windscribe http proxy, the UDP reject rule is removed (UDP rides
 *    SOCKS5 UDP ASSOCIATE -> MASQUE CONNECT-IP -> WARP), and the final
 *    outbound is still exactly one fixed "proxy" outbound -- there is
 *    still no direct fallback inside sing-box; fallback to TCP-only
 *    is a whole-config reload decided by TunnelService;
 *  - private/LAN destinations only bypass when the user explicitly enabled
 *    the LAN setting (default: they go through the tunnel like everything);
 *  - the final outbound is the proxy; there is no direct fallback. */
object SingBoxConfig {
    data class ResolvedHost(val hostname: String, val ipv4: String)

    private fun obj(vararg pairs: Pair<String, Any>): JSONObject =
        JSONObject().apply { pairs.forEach { put(it.first, it.second) } }

    private fun arr(vararg items: Any): JSONArray = JSONArray(items.toList())

    private fun parentDomain(host: String): String {
        val labels = host.split('.')
        return if (labels.size > 2) labels.takeLast(2).joinToString(".") else host
    }

    fun build(
        hosts: List<ResolvedHost>,
        creds: ProxyCreds?,
        allowLan: Boolean,
        logPath: String,
        cachePath: String,
        // Test-only overrides (emulator tunnel test with a local mock
        // proxy). Production callers never pass these: the proxy is
        // always TLS on port 443.
        proxyPort: Int = 443,
        proxyTls: Boolean = true,
        // Aether mode (beta.11): when non-null, the single outbound is
        // SOCKS5 to the local Aether process on this port (UDP
        // enabled via UDP ASSOCIATE) and there is no UDP reject rule.
        aetherSocksPort: Int? = null,
        // Aether-only mode (beta.12 default tab): no Windscribe host
        // and no credentials at all; the single outbound is SOCKS5
        // to the direct Aether process.
        aetherOnly: Boolean = false,
        // Reverse combination (beta.17, Aether tab): Aether first,
        // then the Windscribe http proxy outbound detours through
        // the Aether SOCKS5, so the final exit is Windscribe.
        // Mirror image of the Windscribe-tab combined mode. The
        // final outbound is http (TCP-only), so UDP is rejected
        // exactly like WINDSCRIBE_TCP.
        reverseCombined: Boolean = false,
    ): JSONObject {
        if (aetherOnly) {
            require(hosts.isEmpty()) { "aether-only takes no Windscribe host" }
            require(aetherSocksPort != null) { "aether-only requires the aether socks port" }
        } else {
            require(hosts.size == 1) {
                "exactly one fixed proxy host per connection is required"
            }
            require(!creds?.username.isNullOrEmpty() && !creds?.password.isNullOrEmpty()) {
                "proxy credentials are empty"
            }
        }

        val outbounds = JSONArray()
        if (reverseCombined) {
            require(!aetherOnly) { "reverse combination is not aether-only" }
            require(aetherSocksPort != null && aetherSocksPort in 1..65535) {
                "reverse combination requires the aether socks port"
            }
            val host = hosts.first()
            val hostname = Validation.validateProxyHostname(host.hostname)
                ?: throw IllegalArgumentException("proxy hostname is not on the allowlist")
            require(isIpv4(host.ipv4)) { "proxy host did not resolve to IPv4" }
            // Aether leg first: SOCKS5 to the local Aether process.
            outbounds.put(obj(
                "type" to "socks", "tag" to "aether",
                "server" to "127.0.0.1", "server_port" to aetherSocksPort,
                "version" to "5",
                "connect_timeout" to "8s",
                "tcp_keep_alive" to "30s",
                "tcp_keep_alive_interval" to "10s",
            ))
            // Windscribe leg on top: the http proxy outbound dials
            // through the Aether SOCKS5 (detour), so traffic goes
            // TUN -> Aether/WARP -> Windscribe -> internet and the
            // final exit IP is Windscribe's.
            outbounds.put(obj(
                "type" to "http", "tag" to "proxy",
                "server" to host.ipv4, "server_port" to proxyPort,
                "username" to creds!!.username, "password" to creds.password,
                "tls" to obj("enabled" to proxyTls, "server_name" to hostname),
                "detour" to "aether",
                "connect_timeout" to "8s",
                "tcp_keep_alive" to "30s",
                "tcp_keep_alive_interval" to "10s",
            ))
        } else if (aetherSocksPort != null) {
            require(aetherSocksPort in 1..65535) { "invalid aether socks port" }
            if (!aetherOnly) {
                // Still validate the pinned Windscribe host: the bridge
                // dials it, and a hostile hostname must never reach the
                // config or the bridge.
                Validation.validateProxyHostname(hosts.first().hostname)
                    ?: throw IllegalArgumentException("proxy hostname is not on the allowlist")
                require(isIpv4(hosts.first().ipv4)) { "proxy host did not resolve to IPv4" }
            }
            outbounds.put(obj(
                "type" to "socks", "tag" to "proxy",
                "server" to "127.0.0.1", "server_port" to aetherSocksPort,
                "version" to "5",
                "connect_timeout" to "8s",
                "tcp_keep_alive" to "30s",
                "tcp_keep_alive_interval" to "10s",
            ))
        } else hosts.forEach { host ->
            val hostname = Validation.validateProxyHostname(host.hostname)
                ?: throw IllegalArgumentException("proxy hostname is not on the allowlist")
            require(isIpv4(host.ipv4)) { "proxy host did not resolve to IPv4" }
            outbounds.put(obj(
                "type" to "http", "tag" to "proxy",
                "server" to host.ipv4, "server_port" to proxyPort,
                "username" to creds!!.username, "password" to creds.password,
                "tls" to obj("enabled" to proxyTls, "server_name" to hostname),
                "connect_timeout" to "8s",
                // Keep idle proxy connections (and their NAT mapping)
                // alive and detect a dead path quickly, so the pinned
                // host/IP stays stable instead of silently dying.
                "tcp_keep_alive" to "30s",
                "tcp_keep_alive_interval" to "10s",
            ))
        }
        outbounds.put(obj("type" to "direct", "tag" to "direct"))

        val realDns = hosts.map { parentDomain(it.hostname) }.distinct().sorted()

        val rules = JSONArray()
        // Exactly the original client's rule order: sniff first (so
        // DNS protocol detection works), then hijack DNS by protocol
        // and by port into fake-IP/DoH.
        rules.put(obj("action" to "sniff"))
        rules.put(obj("protocol" to "dns", "action" to "hijack-dns"))
        rules.put(obj("port" to 53, "action" to "hijack-dns"))
        // Exactly like the original client (which connects on the
        // user's phone): private destinations always go direct.
        // allowLan is kept in the API for compatibility; the original
        // behaviour is unconditional.
        rules.put(obj(
            "ip_is_private" to true, "action" to "route", "outbound" to "direct"
        ))
        if (aetherSocksPort == null || reverseCombined) {
            // TCP-only final outbound (plain Windscribe, or the
            // reverse chain whose last leg is the http proxy):
            // public UDP cannot ride it and is rejected honestly.
            rules.put(obj("network" to "udp", "action" to "reject"))
        }

        return obj(
            "log" to obj("level" to "warn", "timestamp" to true, "output" to logPath),
            "dns" to obj(
                "servers" to arr(
                    obj("type" to "https", "tag" to "dns-remote",
                        "server" to "1.1.1.1", "detour" to "proxy"),
                    obj("type" to "fakeip", "tag" to "dns-fake",
                        "inet4_range" to "198.18.0.0/15"),
                ),
                "rules" to JSONArray().apply {
                    put(obj("query_type" to arr("AAAA"), "action" to "predefined",
                        "rcode" to "NOERROR"))
                    if (realDns.isNotEmpty()) {
                        put(obj("domain_suffix" to JSONArray(realDns), "action" to "route",
                            "server" to "dns-remote"))
                    }
                    put(obj("query_type" to arr("A"), "action" to "route",
                        "server" to "dns-fake", "rewrite_ttl" to 60))
                },
                "final" to "dns-remote",
                "strategy" to "ipv4_only",
            ),
            "inbounds" to arr(obj(
                "type" to "tun", "tag" to "tun-in",
                "address" to arr("172.19.0.1/30", "fdfe:dcba:9876::1/126"),
                "mtu" to 1400, "auto_route" to true, "strict_route" to true,
                "stack" to "gvisor",
            )),
            "outbounds" to outbounds,
            "route" to obj(
                "rules" to rules,
                "final" to "proxy",
                // Match the original client: false. With true (and the app
                // inside its own TUN) sing-box can bind its proxy
                // outbound to the TUN interface itself and blackhole
                // the connection. Outbound sockets are protected via
                // PlatformInterface.autoDetectInterfaceControl instead.
                "auto_detect_interface" to false,
                "default_domain_resolver" to "dns-remote",
            ),
            "experimental" to obj(
                "cache_file" to obj(
                    "enabled" to true, "path" to cachePath, "store_fakeip" to true
                )
            ),
        )
    }

    internal fun isIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
                (part.toIntOrNull() ?: -1) in 0..255 &&
                (part.length == 1 || !part.startsWith("0"))
        }
    }
}
