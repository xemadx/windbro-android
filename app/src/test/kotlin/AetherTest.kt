package app.windbro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AetherTest {
    @Test fun parseWarpTraceOn() {
        val trace = parseWarpTrace(
            "fl=123\nh=www.cloudflare.com\nip=104.28.236.176\nloc=US\nwarp=on\n"
        )
        assertEquals("104.28.236.176", trace?.ip)
        assertTrue(trace?.warpOn == true)
        assertEquals("US", trace?.loc)
    }

    @Test fun parseWarpTraceOffAndGarbage() {
        val off = parseWarpTrace("ip=203.0.113.9\nwarp=off\n")
        assertFalse(off?.warpOn == true)
        assertNull(parseWarpTrace("hello world"))
        assertNull(parseWarpTrace("warp=on\n"))
        assertNull(parseWarpTrace("ip=not-an-ip\nwarp=on\n"))
    }

    @Test fun aetherArgsAreMasqueH2NoizeOffUpstreamBridge() {
        val args = AetherPolicy.buildArgs(
            binaryPath = "/data/app/lib/libaether.so",
            bridgePort = 18080,
            socksPort = 1819,
            configPath = "/data/files/aether/aether.toml",
        )
        assertEquals("/data/app/lib/libaether.so", args.first())
        assertTrue(args.containsAll(listOf("--masque", "--h2", "--turbo", "-4")))
        // Audit fix (beta.12): TLS verification is off by default in
        // Aether, so --tls-verify is mandatory; ECH must stay off
        // because it can bypass gateway pinning.
        assertTrue(args.contains("--tls-verify"))
        assertFalse(args.contains("--ech"))
        // Windscribe-carried path: noize fragmentation broke the TLS
        // handshake through a CONNECT relay in the prototype.
        val noizeIndex = args.indexOf("--noize")
        assertTrue(noizeIndex >= 0 && args[noizeIndex + 1] == "off")
        val upstreamIndex = args.indexOf("--upstream")
        assertEquals("http://127.0.0.1:18080", args[upstreamIndex + 1])
        val bindIndex = args.indexOf("--bind")
        assertEquals("127.0.0.1:1819", args[bindIndex + 1])
        // Never a direct/WireGuard/QUIC path: the Windscribe leg is
        // TCP CONNECT only, so MASQUE must ride HTTP/2.
        assertFalse(args.contains("--wg"))
        assertFalse(args.contains("--h3"))
    }

    @Test fun directAetherArgsH2FirstNoUpstreamTlsVerifyNoEch() {
        val h2 = AetherPolicy.buildDirectArgs(
            "/data/app/lib/libaether.so", 1819, "/data/files/aether/aether.toml",
            AetherPolicy.DirectTransport.H2,
        )
        assertTrue(h2.containsAll(listOf("--masque", "--h2", "--turbo", "-4", "--tls-verify")))
        assertFalse(h2.contains("--upstream"))
        assertFalse(h2.contains("--ech"))
        assertFalse(h2.contains("--h3"))
        val h3 = AetherPolicy.buildDirectArgs(
            "/data/app/lib/libaether.so", 1819, "/data/files/aether/aether.toml",
            AetherPolicy.DirectTransport.H3,
        )
        assertTrue(h3.contains("--h3"))
        assertTrue(h3.contains("--tls-verify"))
        assertFalse(h3.contains("--upstream"))
        assertFalse(h3.contains("--ech"))
        // h2 gets the longer first try; h3 fallback is bounded.
        assertTrue(
            AetherPolicy.directDeadlineMs(true, AetherPolicy.DirectTransport.H2) >
                AetherPolicy.directDeadlineMs(true, AetherPolicy.DirectTransport.H3)
        )
    }

    @Test fun connectAuthorityParsing() {
        assertEquals("162.159.198.2" to 443, parseConnectAuthority("162.159.198.2:443"))
        assertEquals(
            "api.devices.cloudflare.com" to 443,
            parseConnectAuthority("api.devices.cloudflare.com:443"),
        )
        assertEquals("2606:4700::1" to 443, parseConnectAuthority("[2606:4700::1]:443"))
        assertNull(parseConnectAuthority("no-port"))
        assertNull(parseConnectAuthority("host:0"))
        assertNull(parseConnectAuthority("host:99999"))
        assertNull(parseConnectAuthority("ho st:443"))
        assertNull(parseConnectAuthority(":443"))
    }

    @Test fun failureCooldownOnlySameCenterAndBounded() {
        val now = 10_000_000L
        assertTrue(
            AetherPolicy.shouldSkip(now, now - 60_000, "center-a", "center-a")
        )
        assertFalse(
            AetherPolicy.shouldSkip(now, now - 60_000, "center-a", "center-b")
        )
        assertFalse(
            AetherPolicy.shouldSkip(
                now, now - AetherPolicy.FAILURE_COOLDOWN_MS - 1, "center-a", "center-a"
            )
        )
        assertFalse(AetherPolicy.shouldSkip(now, 0L, null, "center-a"))
    }

    @Test fun firstRunDeadlineLongerThanLaterStarts() {
        assertTrue(AetherPolicy.deadlineMs(hasIdentity = false) >
            AetherPolicy.deadlineMs(hasIdentity = true))
    }
}
