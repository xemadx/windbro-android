package app.windbro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigTest {
    private val creds = ProxyCreds("user", "pass")

    private fun host(name: String) = SingBoxConfig.ResolvedHost(name, "203.0.113.10")

    @Test fun goldenConfigInvariants() {
        val config = SingBoxConfig.build(
            listOf(host("ams-001.windscribe.com")),
            creds, allowLan = false,
            logPath = "/data/engine.log", cachePath = "/data/cache.db",
        )
        val text = config.toString()
        assertFalse(text.contains("process_name"))
        assertFalse(text.contains("package_name"))
        assertFalse(text.contains("\"type\":\"mixed\""))
        assertFalse(text.contains("20808"))
                assertEquals("proxy", config.getJSONObject("route").getString("final"))
        // Original client value; true can loop the proxy outbound
        // into our own TUN (real-phone probe failures on beta.4).
        assertFalse(config.getJSONObject("route").getBoolean("auto_detect_interface"))
        assertEquals(1, config.getJSONArray("inbounds").length())
        val tun = config.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("tun", tun.getString("type"))
        // beta.10: stack MUST be gvisor. "mixed" (beta.7-beta.9) puts
        // TCP on the sing-tun system stack, whose kernel listener
        // socket lives in this app process; since the app is excluded
        // from its own VPN, Android routes the listener's replies
        // outside the TUN and every app TCP connection hangs while
        // DNS and the proxy probe still succeed ("connected but
        // nothing opens"). MTU stays mobile-sized 1400.
        assertEquals("gvisor", tun.getString("stack"))
        assertEquals(1400, tun.getInt("mtu"))
        // No urltest group at all: one fixed host per connection, so
        // the exit IP cannot change mid-session and live connections
        // (Telegram, uploads) are never interrupted by a host switch.
        assertFalse(text.contains("urltest"))
        assertFalse(text.contains("interrupt_exist_connections"))
        val proxyOutbounds = config.getJSONArray("outbounds").let { outbounds ->
            (0 until outbounds.length()).map { outbounds.getJSONObject(it) }
                .filter { it.getString("type") == "http" }
        }
        assertEquals(1, proxyOutbounds.size)
        assertEquals(443, proxyOutbounds[0].getInt("server_port"))
        assertTrue(proxyOutbounds[0].getJSONObject("tls").getBoolean("enabled"))
        // Keepalive pins idle proxy connections / NAT mapping.
        assertEquals("20s", proxyOutbounds[0].getString("tcp_keep_alive"))
        // Original client's rule set, restored in beta.10: sniff,
        // then hijack DNS by protocol and by port.
        assertTrue(text.contains("\"action\":\"sniff\""))
        assertTrue(text.contains("\"protocol\":\"dns\""))
        assertTrue(text.contains("hijack-dns"))
        assertTrue(text.contains("fakeip"))
        assertTrue(text.contains("\"network\":\"udp\""))
    }

    @Test fun privateDirectAlwaysLikeOriginal() {
        for (allowLan in listOf(true, false)) {
            val text = SingBoxConfig.build(
                listOf(host("ams-001.windscribe.com")), creds, allowLan, "/l", "/c"
            ).toString()
            assertTrue(text.contains("ip_is_private"))
        }
    }

    @Test fun multipleHostsRejectedFixedIpPerConnection() {
        assertThrows(IllegalArgumentException::class.java) {
            SingBoxConfig.build(
                listOf(host("ams-001.windscribe.com"), host("ams-002.windscribe.com")),
                creds, false, "/l", "/c",
            )
        }
    }

    @Test fun hostileHostnameRejectedAtConfigTime() {
        assertThrows(IllegalArgumentException::class.java) {
            SingBoxConfig.build(listOf(host("evil.example.com")), creds, false, "/l", "/c")
        }
    }

    @Test fun emptyHostsAndCredsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            SingBoxConfig.build(emptyList(), creds, false, "/l", "/c")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingBoxConfig.build(
                listOf(host("ams-001.windscribe.com")), ProxyCreds("", ""), false, "/l", "/c"
            )
        }
    }

    @Test fun aetherConfigSocksOutboundNoUdpReject() {
        val config = SingBoxConfig.build(
            listOf(host("ams-001.windscribe.com")),
            creds, allowLan = false,
            logPath = "/data/engine.log", cachePath = "/data/cache.db",
            aetherSocksPort = 1819,
        )
        val text = config.toString()
        // Single SOCKS5 outbound to local Aether, still final=proxy,
        // still gVisor TUN, still no urltest/direct fallback.
        assertEquals("proxy", config.getJSONObject("route").getString("final"))
        assertFalse(config.getJSONObject("route").getBoolean("auto_detect_interface"))
        val tun = config.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("gvisor", tun.getString("stack"))
        assertEquals(1400, tun.getInt("mtu"))
        val outbounds = config.getJSONArray("outbounds").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }
        }
        val socks = outbounds.filter { it.getString("type") == "socks" }
        assertEquals(1, socks.size)
        assertEquals("127.0.0.1", socks[0].getString("server"))
        assertEquals(1819, socks[0].getInt("server_port"))
        assertEquals("5", socks[0].getString("version"))
        assertTrue(outbounds.none { it.getString("type") == "http" })
        // UDP must NOT be rejected in Aether mode (it rides SOCKS5
        // UDP ASSOCIATE -> MASQUE), DNS hijack stays.
        assertFalse(text.contains("\"network\":\"udp\""))
        assertTrue(text.contains("hijack-dns"))
        assertTrue(text.contains("fakeip"))
        assertFalse(text.contains("urltest"))
        // Proxy credentials must not leak into the Aether config:
        // they belong to the in-app bridge, in memory only.
        assertFalse(text.contains("\"password\""))
    }

    @Test fun aetherConfigHostileHostnameStillRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            SingBoxConfig.build(
                listOf(host("evil.example.com")), creds, false, "/l", "/c",
                aetherSocksPort = 1819,
            )
        }
    }

    @Test fun aetherOnlyConfigNoHostNoCredsNoUdpReject() {
        val config = SingBoxConfig.build(
            emptyList(), null, allowLan = false,
            logPath = "/data/engine.log", cachePath = "/data/cache.db",
            aetherSocksPort = 1819, aetherOnly = true,
        )
        val text = config.toString()
        assertEquals("proxy", config.getJSONObject("route").getString("final"))
        val tun = config.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("gvisor", tun.getString("stack"))
        assertEquals(1400, tun.getInt("mtu"))
        val outbounds = config.getJSONArray("outbounds").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }
        }
        assertEquals(1, outbounds.count { it.getString("type") == "socks" })
        assertTrue(outbounds.none { it.getString("type") == "http" })
        assertFalse(text.contains("\"network\":\"udp\""))
        assertFalse(text.contains("password"))
        assertFalse(text.contains("windscribe"))
        assertTrue(text.contains("hijack-dns"))
        // Aether-only with a host, or without socks, is rejected.
        assertThrows(IllegalArgumentException::class.java) {
            SingBoxConfig.build(
                listOf(host("ams-001.windscribe.com")), null, false, "/l", "/c",
                aetherSocksPort = 1819, aetherOnly = true,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingBoxConfig.build(
                emptyList(), null, false, "/l", "/c", aetherOnly = true,
            )
        }
    }

    @Test fun reverseCombinedConfigAetherFirstWindscribeExit() {
        val config = SingBoxConfig.build(
            listOf(host("ams-001.windscribe.com")),
            creds, allowLan = false,
            logPath = "/data/engine.log", cachePath = "/data/cache.db",
            aetherSocksPort = 1819, reverseCombined = true,
        )
        val text = config.toString()
        assertEquals("proxy", config.getJSONObject("route").getString("final"))
        assertFalse(config.getJSONObject("route").getBoolean("auto_detect_interface"))
        val tun = config.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("gvisor", tun.getString("stack"))
        assertEquals(1400, tun.getInt("mtu"))
        val outbounds = config.getJSONArray("outbounds").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }
        }
        // Aether leg: SOCKS5 to the local Aether process.
        val socks = outbounds.filter { it.getString("type") == "socks" }
        assertEquals(1, socks.size)
        assertEquals("aether", socks[0].getString("tag"))
        assertEquals("127.0.0.1", socks[0].getString("server"))
        assertEquals(1819, socks[0].getInt("server_port"))
        // Windscribe leg on top: http proxy detouring through
        // Aether, so the final exit is Windscribe.
        val http = outbounds.filter { it.getString("type") == "http" }
        assertEquals(1, http.size)
        assertEquals("proxy", http[0].getString("tag"))
        assertEquals("aether", http[0].getString("detour"))
        assertEquals(443, http[0].getInt("server_port"))
        assertTrue(http[0].getJSONObject("tls").getBoolean("enabled"))
        assertEquals(
            "ams-001.windscribe.com",
            http[0].getJSONObject("tls").getString("server_name"),
        )
        // Final leg is TCP-only http: UDP honestly rejected,
        // DNS hijack + fake-IP stay, no urltest.
        assertTrue(text.contains("\"network\":\"udp\""))
        assertTrue(text.contains("hijack-dns"))
        assertTrue(text.contains("fakeip"))
        assertFalse(text.contains("urltest"))
        // Reverse without the Aether socks port, or hostile host,
        // is rejected.
        assertThrows(IllegalArgumentException::class.java) {
            SingBoxConfig.build(
                listOf(host("ams-001.windscribe.com")), creds, false,
                "/l", "/c", reverseCombined = true,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingBoxConfig.build(
                listOf(host("evil.example.com")), creds, false, "/l", "/c",
                aetherSocksPort = 1819, reverseCombined = true,
            )
        }
    }

    @Test fun ipv4Validation() {
        assertTrue(SingBoxConfig.isIpv4("203.0.113.10"))
        assertFalse(SingBoxConfig.isIpv4("999.1.1.1"))
        assertFalse(SingBoxConfig.isIpv4("01.2.3.4"))
        assertFalse(SingBoxConfig.isIpv4("example.com"))
    }
}
