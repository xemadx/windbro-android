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

/** beta.15: strong WireGuard + auto-scan + smart obfuscation engine. */
class SmartEngineTest {
    @Test fun wgStrongChainOrderProfilesRotationAltPorts() {
        val attempts = AetherPolicy.buildWgStrongAttempts(
            listOf("188.114.96.100:955", "162.159.192.1:2408", "162.159.195.1:500")
        )
        // Best endpoint first with both strong profiles.
        assertEquals(WgStrongAttempt("188.114.96.100:955", "gfw"), attempts[0])
        assertEquals(WgStrongAttempt("188.114.96.100:955", "aggressive"), attempts[1])
        // Then rotation through the other saved scanned endpoints.
        assertEquals(WgStrongAttempt("162.159.192.1:2408", "gfw"), attempts[2])
        assertEquals(WgStrongAttempt("162.159.195.1:500", "gfw"), attempts[3])
        // Lighter profiles, then alternative ports incl. 4500.
        assertTrue(attempts.contains(WgStrongAttempt("188.114.96.100:955", "light")))
        assertTrue(attempts.any { it.endpoint == "188.114.96.100:4500" })
        assertTrue(attempts.size <= AetherPolicy.WG_STRONG_MAX_ATTEMPTS)
        assertEquals(attempts.size, attempts.distinct().size)
        // Per-attempt deadline is much shorter than plain WG 60s.
        assertTrue(
            AetherPolicy.wgStrongAttemptDeadlineMs(true) <
                AetherPolicy.protocolDeadlineMs(true, AetherProtocol.WIREGUARD)
        )
    }

    @Test fun wgStrongChainSingleEndpointAndEmptyAndInvalid() {
        val single = AetherPolicy.buildWgStrongAttempts(listOf("188.114.96.100:955"))
        assertEquals("gfw", single[0].noize)
        assertEquals("aggressive", single[1].noize)
        assertTrue(single.any { it.endpoint == "188.114.96.100:4500" })
        assertTrue(single.any { it.endpoint == "188.114.96.100:2408" })
        // No saved endpoint: core scans itself, profiles escalate.
        val empty = AetherPolicy.buildWgStrongAttempts(emptyList())
        assertEquals(
            listOf(WgStrongAttempt(null, "gfw"), WgStrongAttempt(null, "aggressive")),
            empty,
        )
        // Invalid endpoints never reach the core.
        val invalid = AetherPolicy.buildWgStrongAttempts(listOf("garbage", "1.2.3.4"))
        assertEquals(empty, invalid)
    }

    @Test fun wgStrongArgsNoizeTlsVerifyNoEch() {
        val args = AetherPolicy.buildProtocolArgs(
            "/data/app/lib/libaether.so", 1819, "/data/files/aether/aether.toml",
            AetherProtocol.WIREGUARD, "188.114.96.100:4500", noize = "aggressive",
        )
        assertTrue(args.containsAll(listOf("--wg", "--tls-verify")))
        assertFalse(args.contains("--ech"))
        val noize = args.indexOf("--noize")
        assertEquals("aggressive", args[noize + 1])
        val peer = args.indexOf("--wg-peer")
        assertEquals("188.114.96.100:4500", args[peer + 1])
        // Unknown profiles are dropped, never handed to the core.
        val bad = AetherPolicy.buildProtocolArgs(
            "/x", 1, "/y", AetherProtocol.WIREGUARD, null, noize = "bogus",
        )
        assertFalse(bad.contains("--noize"))
    }

    @Test fun smartLaddersPerProtocol() {
        val ep = "162.159.192.1:443"
        val h2 = AetherPolicy.buildSmartAttempts(AetherProtocol.MASQUE_H2, ep)
        assertEquals(null, h2[0].noize) // proven default first
        assertEquals("gfw", h2[1].noize)
        assertTrue(h2.any { it.noize == "gfw" && it.fragment })
        assertTrue(h2.any { it.fragmentSize == "4-8" && it.fragmentDelay == "5-15" })
        assertTrue(h2.any { it.fragmentSize == "2-4" })
        assertTrue(h2.all { it.endpoint == ep && it.opener == null })
        val h3 = AetherPolicy.buildSmartAttempts(AetherProtocol.MASQUE_H3, ep)
        assertEquals(null, h3[0].noize)
        assertTrue(h3.any { it.opener == "stun" })
        assertTrue(h3.any { it.opener == "quic-v2" })
        assertTrue(h3.all { !it.fragment })
        // gool/mim ride HTTP/2: same fragment ladder as h2.
        assertEquals(
            h2, AetherPolicy.buildSmartAttempts(AetherProtocol.GOOL, ep),
        )
        assertEquals(
            h2, AetherPolicy.buildSmartAttempts(AetherProtocol.MIM, ep),
        )
    }

    @Test fun smartArgsFragmentSizeDelayOpenerValidated() {
        val args = AetherPolicy.buildProtocolArgs(
            "/x", 1819, "/y", AetherProtocol.MASQUE_H2, "162.159.192.1:443",
            noize = "gfw", fragment = true,
            fragmentSize = "4-8", fragmentDelay = "5-15",
        )
        assertTrue(args.containsAll(listOf("--fragment", "--fragment-size", "4-8")))
        assertTrue(args.containsAll(listOf("--fragment-delay", "5-15")))
        assertFalse(args.contains("--ech"))
        val h3 = AetherPolicy.buildProtocolArgs(
            "/x", 1819, "/y", AetherProtocol.MASQUE_H3, null,
            noize = "gfw", opener = "stun",
        )
        val opener = h3.indexOf("--opener")
        assertEquals("stun", h3[opener + 1])
        // Garbage fragment ranges / openers are dropped.
        val bad = AetherPolicy.buildProtocolArgs(
            "/x", 1819, "/y", AetherProtocol.MASQUE_H2, null,
            fragment = true, fragmentSize = "9999", fragmentDelay = "a-b",
            opener = "bogus",
        )
        assertFalse(bad.contains("--fragment-size"))
        assertFalse(bad.contains("--fragment-delay"))
        assertFalse(bad.contains("--opener"))
        assertTrue(AetherPolicy.isValidFragmentRange("8-16"))
        assertFalse(AetherPolicy.isValidFragmentRange("16-8"))
        assertFalse(AetherPolicy.isValidFragmentRange(null))
    }

    @Test fun autoScanRuleManualPriorityClearReturnsAuto() {
        // No manual endpoint -> auto-scan on connect.
        assertTrue(AetherPolicy.shouldAutoScan(null))
        assertTrue(AetherPolicy.shouldAutoScan(""))
        // Manual endpoint saved -> priority, no auto-scan.
        assertFalse(AetherPolicy.shouldAutoScan("188.114.96.100:955"))
        // Clearing it (null again) returns to automatic: same rule.
        assertTrue(AetherPolicy.shouldAutoScan(null))
    }

    @Test fun winnerFirstOrderingAndManualOverride() {
        val ep = "162.159.192.1:443"
        val ladder = AetherPolicy.buildSmartAttempts(AetherProtocol.MASQUE_H2, ep)
        val winner = WgStrongAttempt(
            ep, "gfw", fragment = true,
            fragmentSize = "4-8", fragmentDelay = "5-15",
        )
        val ordered = AetherPolicy.orderAttemptsWithWinner(
            ladder, winner, currentEndpoint = ep, manualEndpoint = null,
            protocol = AetherProtocol.MASQUE_H2,
        )
        assertEquals(winner, ordered[0])
        assertEquals(ladder.size, ordered.size) // dedup, re-search rest
        // Manual endpoint overrides the winner's endpoint.
        val manual = "188.114.96.100:443"
        val orderedManual = AetherPolicy.orderAttemptsWithWinner(
            ladder, winner, currentEndpoint = manual, manualEndpoint = manual,
            protocol = AetherProtocol.MASQUE_H2,
        )
        assertEquals(manual, orderedManual[0].endpoint)
        assertEquals("gfw", orderedManual[0].noize)
        // WireGuard winner keeps its winning endpoint/port.
        val wgWinner = WgStrongAttempt("188.114.96.100:4500", "aggressive")
        val wgLadder = AetherPolicy.buildWgStrongAttempts(listOf("188.114.96.100:955"))
        val wgOrdered = AetherPolicy.orderAttemptsWithWinner(
            wgLadder, wgWinner, currentEndpoint = "188.114.96.100:955",
            manualEndpoint = null, protocol = AetherProtocol.WIREGUARD,
        )
        assertEquals(wgWinner, wgOrdered[0])
        // No winner: ladder unchanged.
        assertEquals(
            ladder,
            AetherPolicy.orderAttemptsWithWinner(
                ladder, null, ep, null, AetherProtocol.MASQUE_H2,
            ),
        )
    }

    @Test fun winnerEncodeDecodeRoundTripAndValidation() {
        val attempt = WgStrongAttempt(
            "188.114.96.100:4500", "aggressive", fragment = true,
            opener = null, fragmentSize = "4-8", fragmentDelay = "5-15",
        )
        assertEquals(
            attempt,
            AetherPolicy.decodeWinner(AetherPolicy.encodeWinner(attempt)),
        )
        assertEquals(
            WgStrongAttempt(null, null),
            AetherPolicy.decodeWinner(
                AetherPolicy.encodeWinner(WgStrongAttempt(null, null))
            ),
        )
        assertNull(AetherPolicy.decodeWinner(null))
        assertNull(AetherPolicy.decodeWinner("garbage"))
        assertNull(AetherPolicy.decodeWinner("bad|gfw|0|||"))
        assertNull(AetherPolicy.decodeWinner("1.2.3.4:443|bogus|0|||"))
        assertEquals("gfw+fragment(4-8,5-15ms)", attempt.copy(
            noize = "gfw", endpoint = null,
        ).comboLabel())
        assertEquals("default", WgStrongAttempt(null, null).comboLabel())
    }
}
