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
        // beta.7 performance: kernel TCP via mixed stack, mobile-sized
        // MTU (was gvisor + 9000, which throttled upload).
        assertEquals("mixed", tun.getString("stack"))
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
        // Keepalive pins idle proxy connections / NAT mapping.
        assertEquals("30s", proxyOutbounds[0].getString("tcp_keep_alive"))
        // No sniff rule: routing consumes no sniffed metadata.
        assertFalse(text.contains("\"action\":\"sniff\""))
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

    @Test fun ipv4Validation() {
        assertTrue(SingBoxConfig.isIpv4("203.0.113.10"))
        assertFalse(SingBoxConfig.isIpv4("999.1.1.1"))
        assertFalse(SingBoxConfig.isIpv4("01.2.3.4"))
        assertFalse(SingBoxConfig.isIpv4("example.com"))
    }
}
