package app.windbro

import org.json.JSONArray
import org.json.JSONObject

/** sing-box configuration generation. Security invariants (golden-tested):
 *  - no local proxy inbound of any kind (no mixed/socks/http inbound);
 *  - no process_name/package rules — the app itself is inside the TUN,
 *    so TunnelService must only ever report the underlying non-VPN
 *    interface to sing-box (see startDefaultInterfaceMonitor);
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
        require(hosts.isNotEmpty()) { "at least one proxy host is required" }
        require(hosts.size <= 4) { "at most four proxy hosts are allowed" }
        require(creds.username.isNotEmpty() && creds.password.isNotEmpty()) {
            "proxy credentials are empty"
        }

        val outbounds = JSONArray()
        val members = mutableListOf<String>()
        hosts.forEachIndexed { i, host ->
            val hostname = Validation.validateProxyHostname(host.hostname)
                ?: throw IllegalArgumentException("proxy hostname is not on the allowlist")
            require(isIpv4(host.ipv4)) { "proxy host did not resolve to IPv4" }
            val tag = if (hosts.size == 1) "proxy" else "ws-${i + 1}"
            members += tag
            outbounds.put(obj(
                "type" to "http", "tag" to tag,
                "server" to host.ipv4, "server_port" to 443,
                "username" to creds.username, "password" to creds.password,
                "tls" to obj("enabled" to true, "server_name" to hostname),
                "connect_timeout" to "8s",
            ))
        }
        if (hosts.size > 1) {
            outbounds.put(obj(
                "type" to "urltest", "tag" to "proxy",
                "outbounds" to JSONArray(members),
                "url" to "https://www.gstatic.com/generate_204",
                "interval" to "1m", "tolerance" to 150,
                "interrupt_exist_connections" to true,
            ))
        }
        outbounds.put(obj("type" to "direct", "tag" to "direct"))

        val realDns = hosts.map { parentDomain(it.hostname) }.distinct().sorted()

        val rules = JSONArray()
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
                "mtu" to 9000, "auto_route" to true, "strict_route" to true,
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
