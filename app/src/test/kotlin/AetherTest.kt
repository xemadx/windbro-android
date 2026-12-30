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

/** beta.14: protocol selection + endpoint scanner policy. */
class AetherProtocolTest {
    private fun args(
        protocol: AetherProtocol, endpoint: String? = null,
    ) = AetherPolicy.buildProtocolArgs(
        "/data/app/lib/libaether.so", 1819, "/data/files/aether/aether.toml",
        protocol, endpoint,
    )

    @Test fun everyProtocolArgsTlsVerifyNoEchNoTorNoPsiphon() {
        val expected = mapOf(
            AetherProtocol.MASQUE_H2 to listOf("--masque", "--h2"),
            AetherProtocol.MASQUE_H3 to listOf("--masque", "--h3"),
            AetherProtocol.WIREGUARD to listOf("--wg"),
            AetherProtocol.GOOL to listOf("--gool", "--h2"),
            AetherProtocol.MIM to listOf("--mim", "--h2"),
        )
        for ((protocol, flags) in expected) {
            val a = args(protocol)
            assertTrue("$protocol flags", a.containsAll(flags))
            assertTrue("$protocol tls-verify", a.contains("--tls-verify"))
            assertFalse("$protocol ech", a.contains("--ech"))
            assertFalse("$protocol tor", a.any { it.contains("tor") })
            assertFalse("$protocol psiphon", a.any { it.contains("psiphon") })
            assertFalse("$protocol upstream", a.contains("--upstream"))
            val bind = a.indexOf("--bind")
            assertEquals("127.0.0.1:1819", a[bind + 1])
        }
        // Default is MASQUE HTTP/2 (beta.13 behaviour).
        assertEquals(AetherProtocol.MASQUE_H2, AetherProtocol.fromKey(null))
        assertEquals(AetherProtocol.MASQUE_H2, AetherProtocol.fromKey("bogus"))
    }

    @Test fun savedEndpointPinnedWithProtocolPeerFlag() {
        val endpoint = "162.159.198.2:443"
        val peerFlags = mapOf(
            AetherProtocol.MASQUE_H2 to "--peer",
            AetherProtocol.MASQUE_H3 to "--peer",
            AetherProtocol.WIREGUARD to "--wg-peer",
            AetherProtocol.GOOL to "--peer",
            AetherProtocol.MIM to "--mim-outer",
        )
        for ((protocol, flag) in peerFlags) {
            val a = args(protocol, endpoint)
            val idx = a.indexOf(flag)
            assertTrue("$protocol peer flag", idx >= 0)
            assertEquals(endpoint, a[idx + 1])
        }
        // Invalid endpoints are never handed to the core.
        val bad = args(AetherProtocol.MASQUE_H2, "not-an-ip")
        assertFalse(bad.contains("--peer"))
        assertFalse(AetherPolicy.isValidEndpoint("162.159.198.2"))
        assertFalse(AetherPolicy.isValidEndpoint("162.159.198.2:0"))
        assertTrue(AetherPolicy.isValidEndpoint("162.159.198.2:2408"))
        assertTrue(AetherPolicy.isValidEndpoint("[2606:4700::1]:443"))
    }

    @Test fun scanArgsFiveModesFreshScanNoPeer() {
        assertEquals(
            listOf("turbo", "balanced", "thorough", "verified", "ironclad"),
            AetherScanMode.entries.map { it.key },
        )
        for (mode in AetherScanMode.entries) {
            val a = AetherPolicy.buildScanArgs(
                "/data/app/lib/libaether.so", 1819,
                "/data/files/aether/aether.toml",
                AetherProtocol.WIREGUARD, mode,
            )
            assertTrue(a.containsAll(listOf("--wg", "--scan", mode.key, "--tls-verify")))
            assertTrue(a.contains("--no-quick-reconnect"))
            assertFalse(a.contains("--wg-peer"))
            assertFalse(a.contains("--ech"))
        }
        assertEquals(AetherScanMode.TURBO, AetherScanMode.fromKey(null))
    }

    @Test fun scanLogParsingRealFormats() {
        val candidate = AetherPolicy.parseScanLine(
            "[2026-12-30T00:00:00Z INFO aether::prober] [+] candidate ok 162.159.198.2:443 rtt=42.31ms"
        )
        assertEquals("162.159.198.2:443", candidate?.endpoint)
        assertEquals(42.31, candidate!!.rttMs, 0.001)
        assertFalse(candidate.best)
        val best = AetherPolicy.parseScanLine(
            "[+] best gateway 188.114.96.1:8443 rtt=1.25s"
        )
        assertEquals("188.114.96.1:8443", best?.endpoint)
        assertEquals(1250.0, best!!.rttMs, 0.001)
        assertTrue(best.best)
        val wg = AetherPolicy.parseScanLine(
            "[+] wg candidate ok 162.159.192.1:2408 rtt=38ms"
        )
        assertEquals("162.159.192.1:2408", wg?.endpoint)
        assertFalse(wg!!.best)
        val wgBest = AetherPolicy.parseScanLine(
            "[+] wg endpoint 162.159.192.1:2408 rtt=38.5ms"
        )
        assertTrue(wgBest!!.best)
        val selected = AetherPolicy.parseScanLine(
            "[+] selected WireGuard endpoint 162.159.195.1:500 using aethernoize profile 'x'"
        )
        assertEquals("162.159.195.1:500", selected?.endpoint)
        assertTrue(selected!!.best)
        assertNull(AetherPolicy.parseScanLine("[*] scanning gateways..."))
        assertNull(AetherPolicy.parseScanLine("[+] candidate ok garbage rtt=1ms"))
    }

    @Test fun scanResultsMergedFastestFirstBestKept() {
        val merged = AetherPolicy.mergeScanResults(
            listOf(
                ScanResult("162.159.198.2:443", 80.0),
                ScanResult("162.159.192.1:443", 57.0),
                ScanResult("162.159.198.2:443", 42.0),
                ScanResult("162.159.192.1:443", 57.0, best = true),
            )
        )
        assertEquals(2, merged.size)
        assertEquals("162.159.198.2:443", merged[0].endpoint)
        assertEquals(42.0, merged[0].rttMs, 0.001)
        assertTrue(merged[1].best)
    }
}
