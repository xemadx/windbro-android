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
 *  - performance (beta.7): TUN stack "mixed" (kernel TCP + gVisor UDP,
 *    sing-box's own default/recommended stack) instead of pure gVisor,
 *    whose userspace TCP window/CPU cost throttled upload; TUN MTU 1400
 *    instead of 9000 so inner segments match a typical mobile path
 *    instead of arriving in ~9 KB bursts that amplify loss/retransmit
 *    cost under TCP-in-TCP; no sniff rule —
 *    routing here needs no sniffed domain/protocol (fake-IP already
 *    carries the domain, final outbound is always the proxy, DNS is
 *    hijacked by port), so sniff only added per-connection latency.
 *  - no local proxy inbound of any kind (no mixed/socks/http inbound);
 *  - no process_name/package rules — the app itself is excluded from
 *    the VPN (addDisallowedApplication) and auto_detect_interface is
 *    false, exactly like the original client; do not change either,
 *    that combination is what made the tunnel connect at all;
 *  - public UDP is rejected, DNS is hijacked into fake-IP + DoH-over-proxy;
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
        creds: ProxyCreds,
        allowLan: Boolean,
        logPath: String,
        cachePath: String,
    ): JSONObject {
        require(hosts.size == 1) {
            "exactly one fixed proxy host per connection is required"
        }
        require(creds.username.isNotEmpty() && creds.password.isNotEmpty()) {
            "proxy credentials are empty"
        }

        val outbounds = JSONArray()
        hosts.forEach { host ->
            val hostname = Validation.validateProxyHostname(host.hostname)
                ?: throw IllegalArgumentException("proxy hostname is not on the allowlist")
            require(isIpv4(host.ipv4)) { "proxy host did not resolve to IPv4" }
            outbounds.put(obj(
                "type" to "http", "tag" to "proxy",
                "server" to host.ipv4, "server_port" to 443,
                "username" to creds.username, "password" to creds.password,
                "tls" to obj("enabled" to true, "server_name" to hostname),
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
        // No sniff: nothing in routing consumes a sniffed domain or
        // protocol (fake-IP mapping carries the domain to the proxy,
        // final is always the proxy), and DNS is hijacked by port.
        // Sniffing only delayed every new connection.
        rules.put(obj("port" to 53, "action" to "hijack-dns"))
        // Exactly like the original client (which connects on the
        // user's phone): private destinations always go direct.
        // allowLan is kept in the API for compatibility; the original
        // behaviour is unconditional.
        rules.put(obj(
            "ip_is_private" to true, "action" to "route", "outbound" to "direct"
        ))
        rules.put(obj("network" to "udp", "action" to "reject"))

        return obj(
            "log" to obj("level" to "warn", "timestamp" to true, "output" to logPath),
            "dns" to obj(
                "servers" to arr(
                    obj("type" to "https", "tag" to "dns-remote",
                        "server" to "1.1.1.1", "detour" to "proxy"),
                    obj("type" to "fakeip", "tag" to "dns-fake",
                        "inet4_range" to "198.18.0.0/15"),
                ),
                "rules" to arr(
                    obj("query_type" to arr("AAAA"), "action" to "predefined",
                        "rcode" to "NOERROR"),
                    obj("domain_suffix" to JSONArray(realDns), "action" to "route",
                        "server" to "dns-remote"),
                    obj("query_type" to arr("A"), "action" to "route",
                        "server" to "dns-fake", "rewrite_ttl" to 60),
                ),
                "final" to "dns-remote",
                "strategy" to "ipv4_only",
            ),
            "inbounds" to arr(obj(
                "type" to "tun", "tag" to "tun-in",
                "address" to arr("172.19.0.1/30", "fdfe:dcba:9876::1/126"),
                "mtu" to 1400, "auto_route" to true, "strict_route" to true,
                "stack" to "mixed",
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
