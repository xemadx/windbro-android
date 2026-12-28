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
            listOf(host("ams-001.windscribe.com"), host("ams-002.windscribe.com")),
            creds, allowLan = false,
            logPath = "/data/engine.log", cachePath = "/data/cache.db",
        )
        val text = config.toString()
        assertFalse(text.contains("process_name"))
        assertFalse(text.contains("package_name"))
        assertFalse(text.contains("\"type\":\"mixed\""))
        assertFalse(text.contains("20808"))
        assertFalse(text.contains("ip_is_private"))
        assertEquals("proxy", config.getJSONObject("route").getString("final"))
        // Original client value; true can loop the proxy outbound
        // into our own TUN (real-phone probe failures on beta.4).
        assertFalse(config.getJSONObject("route").getBoolean("auto_detect_interface"))
        assertEquals(1, config.getJSONArray("inbounds").length())
        assertEquals("tun", config.getJSONArray("inbounds").getJSONObject(0).getString("type"))
        assertTrue(text.contains("hijack-dns"))
        assertTrue(text.contains("fakeip"))
        assertTrue(text.contains("\"network\":\"udp\""))
    }

    @Test fun lanRuleOnlyWhenEnabled() {
        val on = SingBoxConfig.build(
            listOf(host("ams-001.windscribe.com")), creds, true, "/l", "/c"
        ).toString()
        val off = SingBoxConfig.build(
            listOf(host("ams-001.windscribe.com")), creds, false, "/l", "/c"
        ).toString()
        assertTrue(on.contains("ip_is_private"))
        assertFalse(off.contains("ip_is_private"))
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
