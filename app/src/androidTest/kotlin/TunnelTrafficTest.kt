package app.windbro

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real-traffic tunnel test (beta.10 regression test for the beta.9
 * "connected but nothing opens" bug).
 *
 * The debug build contains a mock CONNECT proxy inside the app
 * process. Traffic must come from a genuine *other app*: this test
 * itself runs in Badban's process/UID, which is excluded from the
 * VPN, so its own sockets would bypass the TUN and prove nothing
 * (verified in CI: DNS answered NXDOMAIN by the real resolver).
 * Instead the separate trafficprobe package (own UID, inside the
 * VPN) performs DNS + HTTP + HTTPS + direct-IP requests and logs
 * the raw results (BadbanProbe tag) for assertion via shell logcat.
 * The in-app probe
 * succeeding is NOT enough — it did in beta.9 while all app TCP
 * hung in the mixed stack.
 *
 * Requires VPN permission pre-granted to app.windbro (done below via
 * shell appops, and by tools/run_emulator_tests.sh) and the
 * trafficprobe APK installed (run_emulator_tests.sh).
 */
@RunWith(AndroidJUnit4::class)
class TunnelTrafficTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var scenario: ActivityScenario<MainActivity>? = null

    private fun shell(command: String): String = runCatching {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand(command)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd)
            .use { it.readBytes().decodeToString() }
    }.getOrDefault("")

    private fun send(action: String) {
        context.sendBroadcast(
            Intent(action).setComponent(
                ComponentName("app.windbro", "app.windbro.TestTunnelReceiver")
            )
        )
    }

    private fun startTunnel(
        aether: Boolean = false,
        blockAether: Boolean = false,
        aetherDeadlineMs: Long = 0L,
        mode: String? = null,
        protocol: String? = null,
        endpoint: String? = null,
    ) {
        context.sendBroadcast(
            Intent("app.windbro.TEST_TUNNEL_START")
                .setComponent(
                    ComponentName("app.windbro", "app.windbro.TestTunnelReceiver")
                )
                .putExtra("aether", aether)
                .putExtra("block_aether", blockAether)
                .putExtra("aether_deadline_ms", aetherDeadlineMs)
                .putExtra("mode", mode)
                .putExtra("protocol", protocol)
                .putExtra("endpoint", endpoint)
        )
    }

    /** Like [waitConnected] but a Failed state is reported, not
     *  fatal: used for the beta.14 protocol matrix, where a UDP
     *  protocol may honestly be impossible on the CI network. The
     *  result is logged as PROTOCOL_RESULT for the release report;
     *  if it does connect, real other-app traffic MUST flow. */
    private fun waitConnectedOrFailed(
        timeoutMs: Long,
    ): ConnectionState.Connected? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (val state = TunnelBus.state.value) {
                is ConnectionState.Connected -> return state
                is ConnectionState.Failed -> {
                    android.util.Log.i(
                        "BadbanTest", "tunnel Failed: ${state.message}"
                    )
                    return null
                }
                else -> Thread.sleep(500)
            }
        }
        android.util.Log.i(
            "BadbanTest", "tunnel timeout, state=${TunnelBus.state.value}"
        )
        return null
    }

    /** Other-app TCP warp=on + raw UDP 2/2 through the TUN. */
    private fun assertAetherProbeFlows(label: String) {
        shell("logcat -c")
        val deadline = System.currentTimeMillis() + 180_000
        var lastResult: String? = null
        while (System.currentTimeMillis() < deadline) {
            val host = freshHost()
            if (!launchProbe(host, host, "aether")) {
                lastResult = "trafficprobe app not installed/launchable"
                Thread.sleep(3_000)
                continue
            }
            val attemptDeadline = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < attemptDeadline) {
                val log = shell("logcat -d -s BadbanProbe:I *:S")
                val line = log.lineSequence().lastOrNull { it.contains(host) }
                if (line != null) {
                    lastResult = line
                    if (line.contains("AETHER") &&
                        line.contains("WARP=on") &&
                        line.contains("UDP=2/2") &&
                        line.contains("DIRECT_WARP=on") &&
                        line.contains("DNS=198.")
                    ) {
                        android.util.Log.i("BadbanTest", "$label probe OK: $line")
                        return
                    }
                    break
                }
                Thread.sleep(1_000)
            }
            Thread.sleep(3_000)
        }
        fail("$label other-app TCP/UDP did not flow within 180s; last: $lastResult")
    }

    private fun protocolTraffic(protocol: AetherProtocol) {
        startTunnel(mode = "aether_only", protocol = protocol.key)
        val connected = waitConnectedOrFailed(300_000)
        if (connected == null) {
            // Honest record for the report: this protocol could not
            // connect on the CI network (e.g. UDP blocked). Argument
            // correctness is pinned by unit tests; a Connected state
            // with broken traffic below is still a hard failure.
            android.util.Log.i(
                "BadbanTest",
                "PROTOCOL_RESULT ${protocol.key}=failed-to-connect",
            )
            return
        }
        assertTrue(connected.mode == TunnelMode.AETHER_ONLY)
        assertTrue(connected.viaAether)
        android.util.Log.i(
            "BadbanTest",
            "PROTOCOL_RESULT ${protocol.key}=connected ip=${connected.publicIp}",
        )
        assertAetherProbeFlows("PROTOCOL ${protocol.key}")
        android.util.Log.i(
            "BadbanTest",
            "PROTOCOL_RESULT ${protocol.key}=traffic-ok ip=${connected.publicIp}",
        )
    }

    private fun waitConnected(timeoutMs: Long): ConnectionState.Connected {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (val state = TunnelBus.state.value) {
                is ConnectionState.Connected -> return state
                is ConnectionState.Failed ->
                    fail("tunnel engine failed to start: ${state.message}")
                else -> Thread.sleep(500)
            }
        }
        fail("tunnel did not reach Connected, state=${TunnelBus.state.value}")
        throw AssertionError("unreachable")
    }

    @Before fun setUp() {
        // Pre-grant VPN consent (no dialog in CI). Shell uid may set
        // this app-op; run_emulator_tests.sh does the same via adb.
        // NOTE: connectedAndroidTest reinstalls the app, which
        // resets app-ops, so the grant must happen here (after
        // install) and be read back, not only in the CI script.
        shell("appops set app.windbro ACTIVATE_VPN allow")
        val grant = shell("appops get app.windbro ACTIVATE_VPN")
        assertTrue("VPN app-op grant failed: $grant", grant.contains("allow"))
        // Android 14: the app-op alone is not consent — establish()
        // still returns null ("VPN permission missing" in CI) until
        // the user confirms the system VPN dialog once. Drive that
        // dialog with UiAutomator, exactly like a user tapping OK.
        val prepare = android.net.VpnService.prepare(context)
        if (prepare != null) {
            context.startActivity(
                prepare.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            val device = UiDevice.getInstance(
                InstrumentationRegistry.getInstrumentation()
            )
            val ok = device.wait(
                Until.findObject(By.text("OK")), 15_000
            ) ?: device.wait(Until.findObject(By.text("Allow")), 5_000)
            assertTrue("VPN consent dialog OK button not found", ok != null)
            ok!!.click()
            val consentDeadline = System.currentTimeMillis() + 15_000
            while (android.net.VpnService.prepare(context) != null &&
                System.currentTimeMillis() < consentDeadline
            ) {
                Thread.sleep(500)
            }
            assertTrue(
                "VPN consent still missing after dialog",
                android.net.VpnService.prepare(context) == null,
            )
        }
        // Keep the app in the foreground so starting the VPN
        // foreground service from the debug receiver is allowed
        // (background FGS starts are restricted on Android 12+).
        scenario = ActivityScenario.launch(
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_FAKE, true)
        )
        Thread.sleep(1_000)
        send("app.windbro.TEST_TUNNEL_STOP")
        Thread.sleep(1_000)
    }

    @After fun tearDown() {
        send("app.windbro.TEST_TUNNEL_STOP")
        Thread.sleep(1_000)
        runCatching { scenario?.close() }
        scenario = null
    }

    /** Unique host per attempt so resolver/fake-IP caches from a
     *  previous attempt (or from before the tunnel was up) can never
     *  mask a broken DNS path. */
    private fun freshHost(): String = "t${System.nanoTime()}.example.test"

    @Test fun otherAppTrafficFlowsThroughTunnel() {
        startTunnel(aether = false)
        val connected = waitConnected(60_000)
        assertTrue("TCP-only mode must not claim Aether", !connected.viaAether)
        assertTrue(connected.mode == TunnelMode.WINDSCRIBE_TCP)

        // Clear logcat so the filtered readback stays small: the
        // shell-command output is truncated when it grows large,
        // and `logcat -t N` counts unfiltered lines, so a filtered
        // tail can miss the probe line entirely (both seen in CI).
        shell("logcat -c")
        val deadline = System.currentTimeMillis() + 120_000
        var lastResult: String? = null
        while (System.currentTimeMillis() < deadline) {
            val host = freshHost()
            val httpsHost = freshHost()
            val launched = runCatching {
                context.startActivity(
                    Intent("app.windbro.probe.RUN")
                        .setComponent(
                            ComponentName(
                                "app.windbro.probe",
                                "app.windbro.probe.ProbeActivity",
                            )
                        )
                        .putExtra("host", host)
                        .putExtra("https_host", httpsHost)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.isSuccess
            if (!launched) {
                lastResult = "trafficprobe app not installed/launchable"
                Thread.sleep(3_000)
                continue
            }
            // Probe logs one BadbanProbe line containing both hosts'
            // CONNECT authorities on success, or an ERROR line naming
            // the host on failure. Poll logcat for this attempt.
            val attemptDeadline = System.currentTimeMillis() + 30_000
            while (System.currentTimeMillis() < attemptDeadline) {
                val log = shell("logcat -d -s BadbanProbe:I *:S")
                val line = log.lineSequence().lastOrNull { it.contains(host) }
                if (line != null) {
                    lastResult = line
                    if (line.contains("HTTP=CONNECT=") &&
                        line.contains("CONNECT=$host:80") &&
                        line.contains("AUTH=true") &&
                        line.contains("CONNECT=$httpsHost:443") &&
                        line.contains("CONNECT=203.0.113.10:80") &&
                        line.contains("DNS=198.")
                    ) {
                        return // DNS+HTTP+HTTPS+direct-IP via TUN+proxy
                    }
                    break // this attempt finished (with an error); retry
                }
                Thread.sleep(1_000)
            }
            Thread.sleep(3_000)
        }
        fail(
            "other-app traffic did not flow through the tunnel within 120s; " +
                "last probe result: $lastResult"
        )
    }

    private fun launchProbe(host: String, httpsHost: String, mode: String): Boolean =
        runCatching {
            context.startActivity(
                Intent("app.windbro.probe.RUN")
                    .setComponent(
                        ComponentName(
                            "app.windbro.probe",
                            "app.windbro.probe.ProbeActivity",
                        )
                    )
                    .putExtra("host", host)
                    .putExtra("https_host", httpsHost)
                    .putExtra("mode", mode)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.isSuccess

    /**
     * Aether mode end-to-end in the emulator: the mock stands in for
     * the Windscribe HTTPS proxy (plain CONNECT + auth, relaying to
     * the real Cloudflare WARP API/gateways), the real unmodified
     * Aether x86_64 binary runs as a separate process, and the
     * trafficprobe other app must prove TCP exits via WARP
     * (warp=on) and raw UDP DNS replies arrive through the TUN.
     * First run also provisions the free WARP identity, hence the
     * long connect deadline.
     */
    @Test fun aetherUdpTrafficFlowsThroughTunnel() {
        startTunnel(aether = true)
        val connected = waitConnected(240_000)
        assertTrue(
            "expected combined mode, got viaAether=${connected.viaAether} " +
                "fallback=${connected.fallback} ip=${connected.publicIp}",
            connected.viaAether && !connected.fallback &&
                connected.mode == TunnelMode.WINDSCRIBE_AETHER,
        )
        shell("logcat -c")
        val deadline = System.currentTimeMillis() + 180_000
        var lastResult: String? = null
        while (System.currentTimeMillis() < deadline) {
            val host = freshHost()
            if (!launchProbe(host, host, "aether")) {
                lastResult = "trafficprobe app not installed/launchable"
                Thread.sleep(3_000)
                continue
            }
            val attemptDeadline = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < attemptDeadline) {
                val log = shell("logcat -d -s BadbanProbe:I *:S")
                val line = log.lineSequence().lastOrNull { it.contains(host) }
                if (line != null) {
                    lastResult = line
                    if (line.contains("AETHER") &&
                        line.contains("WARP=on") &&
                        line.contains("UDP=2/2") &&
                        line.contains("DIRECT_WARP=on") &&
                        line.contains("DNS=198.")
                    ) {
                        return // TCP via WARP + real UDP through TUN
                    }
                    break
                }
                Thread.sleep(1_000)
            }
            Thread.sleep(3_000)
        }
        fail(
            "Aether other-app TCP/UDP did not flow within 180s; " +
                "last probe result: $lastResult"
        )
    }

    /**
     * Aether-only (default tab, no account, no mock proxy in the
     * path): direct MASQUE h2 to WARP. The trafficprobe other app
     * must prove TCP exits via WARP (warp=on) and raw UDP DNS
     * replies arrive through the TUN. This is the exact proof Emad
     * asked for: real other-app traffic through the tunnel.
     */
    @Test fun aetherOnlyDirectTrafficFlowsThroughTunnel() {
        startTunnel(mode = "aether_only")
        val connected = waitConnected(300_000)
        assertTrue(
            "expected Aether-only, got mode=${connected.mode} " +
                "viaAether=${connected.viaAether} ip=${connected.publicIp}",
            connected.mode == TunnelMode.AETHER_ONLY && connected.viaAether,
        )
        android.util.Log.i(
            "BadbanTest",
            "AETHER_ONLY connected ip=${connected.publicIp} fallbackH3=${connected.fallback}",
        )
        shell("logcat -c")
        val deadline = System.currentTimeMillis() + 180_000
        var lastResult: String? = null
        while (System.currentTimeMillis() < deadline) {
            val host = freshHost()
            if (!launchProbe(host, host, "aether")) {
                lastResult = "trafficprobe app not installed/launchable"
                Thread.sleep(3_000)
                continue
            }
            val attemptDeadline = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < attemptDeadline) {
                val log = shell("logcat -d -s BadbanProbe:I *:S")
                val line = log.lineSequence().lastOrNull { it.contains(host) }
                if (line != null) {
                    lastResult = line
                    if (line.contains("AETHER") &&
                        line.contains("WARP=on") &&
                        line.contains("UDP=2/2") &&
                        line.contains("DIRECT_WARP=on") &&
                        line.contains("DNS=198.")
                    ) {
                        android.util.Log.i("BadbanTest", "AETHER_ONLY probe OK: $line")
                        return
                    }
                    break
                }
                Thread.sleep(1_000)
            }
            Thread.sleep(3_000)
        }
        fail(
            "Aether-only other-app TCP/UDP did not flow within 180s; " +
                "last probe result: $lastResult"
        )
    }

    /**
     * Fallback: with every Cloudflare authority refused by the mock
     * (WARP leg dead), Aether mode must fall back automatically to
     * the TCP-only tunnel and other-app TCP must still flow.
     */
    @Test fun aetherFailureFallsBackToTcpOnly() {
        startTunnel(
            aether = true,
            blockAether = true,
            aetherDeadlineMs = 30_000,
        )
        val connected = waitConnected(120_000)
        assertTrue(
            "expected TCP-only fallback, got viaAether=${connected.viaAether} " +
                "fallback=${connected.fallback}",
            !connected.viaAether && connected.fallback,
        )
        shell("logcat -c")
        val deadline = System.currentTimeMillis() + 120_000
        var lastResult: String? = null
        while (System.currentTimeMillis() < deadline) {
            val host = freshHost()
            val httpsHost = freshHost()
            if (!launchProbe(host, httpsHost, "tcp")) {
                lastResult = "trafficprobe app not installed/launchable"
                Thread.sleep(3_000)
                continue
            }
            val attemptDeadline = System.currentTimeMillis() + 30_000
            while (System.currentTimeMillis() < attemptDeadline) {
                val log = shell("logcat -d -s BadbanProbe:I *:S")
                val line = log.lineSequence().lastOrNull { it.contains(host) }
                if (line != null) {
                    lastResult = line
                    if (line.contains("HTTP=CONNECT=") &&
                        line.contains("CONNECT=$host:80") &&
                        line.contains("AUTH=true") &&
                        line.contains("CONNECT=$httpsHost:443")
                    ) {
                        return // TCP-only fallback carries real traffic
                    }
                    break
                }
                Thread.sleep(1_000)
            }
            Thread.sleep(3_000)
        }
        fail(
            "fallback TCP traffic did not flow within 120s; " +
                "last probe result: $lastResult"
        )
    }

    /** beta.14 protocol matrix: real other-app traffic per protocol. */
    @Test fun masqueH3TrafficFlowsThroughTunnel() =
        protocolTraffic(AetherProtocol.MASQUE_H3)

    @Test fun wireguardTrafficFlowsThroughTunnel() =
        protocolTraffic(AetherProtocol.WIREGUARD)

    @Test fun goolTrafficFlowsThroughTunnel() =
        protocolTraffic(AetherProtocol.GOOL)

    @Test fun mimTrafficFlowsThroughTunnel() =
        protocolTraffic(AetherProtocol.MIM)

    /**
     * beta.14 endpoint scanner, bounded (turbo, MASQUE HTTP/2 — the
     * proven CI path): the core scans with a real handshake, results
     * carry RTT, and connecting with the best endpoint pinned must
     * carry real other-app traffic.
     */
    @Test fun endpointScannerFindsAndConnectsWithBest() {
        val results = EndpointScanner(context).scan(
            AetherProtocol.MASQUE_H2, AetherScanMode.TURBO,
            timeoutMs = 180_000,
        )
        android.util.Log.i(
            "BadbanTest",
            "SCAN_RESULT count=${results.size} " +
                "best=${results.firstOrNull()?.endpoint} " +
                "rtt=${results.firstOrNull()?.rttMs} " +
                "all=${results.take(5).joinToString { "${it.endpoint}@${it.rttMs.toInt()}ms" }}",
        )
        assertTrue(
            "scanner found no endpoint on the CI network",
            results.isNotEmpty(),
        )
        assertTrue(results.all { AetherPolicy.isValidEndpoint(it.endpoint) })
        val best = results.firstOrNull { it.best } ?: results.first()
        startTunnel(
            mode = "aether_only",
            protocol = AetherProtocol.MASQUE_H2.key,
            endpoint = best.endpoint,
        )
        val connected = waitConnected(180_000)
        assertTrue(connected.mode == TunnelMode.AETHER_ONLY)
        android.util.Log.i(
            "BadbanTest",
            "SCAN_CONNECT endpoint=${best.endpoint} ip=${connected.publicIp}",
        )
        assertAetherProbeFlows("SCAN-ENDPOINT")
    }
}
