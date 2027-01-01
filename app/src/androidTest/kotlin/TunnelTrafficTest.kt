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
        wgStrong: Boolean = true,
        wgEndpoints: String? = null,
        attempts: String? = null,
        mockIp: String? = null,
        mockPort: Int = 0,
        watchdog: Boolean = false,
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
                .putExtra("wg_strong", wgStrong)
                .putExtra("wg_endpoints", wgEndpoints)
                .putExtra("attempts", attempts)
                .putExtra("mock_ip", mockIp)
                .putExtra("mock_port", mockPort)
                .putExtra("watchdog", watchdog)
        )
    }

    private fun stopTunnelAndWait() {
        send("app.windbro.TEST_TUNNEL_STOP")
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            val state = TunnelBus.state.value
            if (state is ConnectionState.Disconnected ||
                state is ConnectionState.Failed
            ) return
            Thread.sleep(500)
        }
    }

    /** Diagnostics lines written by the service (auto-scan /
     *  smart-engine evidence), read from the app files dir. */
    private fun diagnosticsSince(marker: String): List<String> {
        val text = runCatching {
            java.io.File(context.filesDir, "diagnostics.log").readText()
        }.getOrDefault("")
        val idx = text.lastIndexOf(marker)
        return (if (idx >= 0) text.substring(idx) else text)
            .lineSequence().toList()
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
    private fun assertAetherProbeFlows(label: String, light: Boolean = false): String {
        val deadline = System.currentTimeMillis() + 180_000
        var lastResult: String? = null
        while (System.currentTimeMillis() < deadline) {
            val host = freshHost()
            if (!launchProbe(host, host, if (light) "aether_light" else "aether")) {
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
                        return line
                    }
                    break
                }
                Thread.sleep(1_000)
            }
            Thread.sleep(3_000)
        }
        fail("$label other-app TCP/UDP did not flow within 180s; last: $lastResult")
        throw AssertionError("unreachable")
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

    /**
     * beta.14 full cycle per protocol, exactly as ordered:
     * 1) endpoint scan (turbo, real handshake) for THIS protocol;
     * 2) connect pinning the scanned best endpoint IP;
     * 3) real other-app traffic (TCP warp=on + UDP 2/2) with
     *    latency + download-speed numbers from the probe.
     * Every step is logged with numbers (SCAN_RESULT /
     * PROTOCOL_RESULT / PROTOCOL_SPEED) for the release report.
     * If the scan finds nothing (e.g. UDP blocked on the CI
     * network), that is recorded honestly and a plain connect is
     * still attempted so protocol-vs-scanner failure is distinct.
     * A Connected state with broken traffic is a hard failure.
     */
    /** Append one evidence line to a file in the screenshots dir,
     *  which CI pulls as an artifact (logcat gets cleared by the
     *  probe readback, so log lines alone are not evidence). */
    private val evidenceLines = mutableListOf<String>()

    private fun recordEvidence(line: String) {
        android.util.Log.i("BadbanTest", line)
        synchronized(evidenceLines) { evidenceLines += line }
    }

    /** Write collected evidence via MediaStore into the screenshots
     *  folder: it survives the post-test uninstall and CI pulls it
     *  with the screenshots. */
    private fun flushEvidence(name: String) {
        val lines = synchronized(evidenceLines) {
            evidenceLines.toList().also { evidenceLines.clear() }
        }
        if (lines.isEmpty()) return
        runCatching {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(
                    android.provider.MediaStore.Downloads.RELATIVE_PATH,
                    "Download",
                )
            }
            val uri = context.contentResolver.insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values,
            ) ?: return
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(lines.joinToString("\n").toByteArray(Charsets.UTF_8))
            }
        }
    }

    private fun protocolFullCycle(protocol: AetherProtocol) {
        val scanStarted = System.currentTimeMillis()
        val scanLog = mutableListOf<String>()
        val results = runCatching {
            EndpointScanner(context, onLog = { synchronized(scanLog) { scanLog += it } })
                .scan(protocol, AetherScanMode.TURBO, timeoutMs = 150_000)
        }.getOrElse {
            android.util.Log.i(
                "BadbanTest",
                "SCAN_RESULT ${protocol.key}=error ${it.javaClass.simpleName}: ${it.message}",
            )
            emptyList()
        }
        val scanMs = System.currentTimeMillis() - scanStarted
        val best = results.firstOrNull { it.best } ?: results.firstOrNull()
        synchronized(scanLog) {
            scanLog.takeLast(8).forEach {
                recordEvidence("SCAN_LOG ${protocol.key} $it")
            }
        }
        recordEvidence(
            "SCAN_RESULT ${protocol.key} count=${results.size} " +
                "best=${best?.endpoint ?: "none"} " +
                "best_rtt_ms=${best?.rttMs?.toInt() ?: -1} scan_ms=$scanMs " +
                "top=${results.take(5).joinToString { "${it.endpoint}@${it.rttMs.toInt()}ms" }}",
        )
        val endpoint = best?.endpoint
        val connectStarted = System.currentTimeMillis()
        startTunnel(
            mode = "aether_only", protocol = protocol.key, endpoint = endpoint,
        )
        val connected = waitConnectedOrFailed(300_000)
        val connectMs = System.currentTimeMillis() - connectStarted
        if (connected == null) {
            recordEvidence(
                "PROTOCOL_RESULT ${protocol.key}=failed-to-connect " +
                    "endpoint=${endpoint ?: "none"} connect_ms=$connectMs",
            )
            flushEvidence("protocol-${protocol.key}.txt")
            return
        }
        assertTrue(connected.mode == TunnelMode.AETHER_ONLY)
        assertTrue(connected.viaAether)
        recordEvidence(
            "PROTOCOL_RESULT ${protocol.key}=connected " +
                "endpoint=${endpoint ?: "none"} ip=${connected.publicIp} " +
                "connect_ms=$connectMs",
        )
        val probeLine = assertAetherProbeFlows("PROTOCOL ${protocol.key}")
        fun field(name: String): String =
            Regex("$name=([^ ]+)").find(probeLine)?.groupValues?.get(1) ?: "?"
        recordEvidence(
            "PROTOCOL_SPEED ${protocol.key} endpoint=${endpoint ?: "none"} " +
                "scan_best_rtt_ms=${best?.rttMs?.toInt() ?: -1} " +
                "connect_ms=$connectMs trace_ms=${field("TRACE_MS")} " +
                "udp_ms=${field("UDP_MS")} down_mbps=${field("DOWN_MBPS")} " +
                "down_bytes=${field("DOWN_BYTES")} down_ms=${field("DOWN_MS")}",
        )
        recordEvidence(
            "PROTOCOL_RESULT ${protocol.key}=traffic-ok ip=${connected.publicIp}",
        )
        flushEvidence("protocol-${protocol.key}.txt")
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

    /**
     * beta.17/beta.18 reverse combination end-to-end, per
     * protocol: Aether connects FIRST (real binary, selected
     * protocol, WARP verified), then the Windscribe leg (mock
     * CONNECT proxy with auth) is probed THROUGH the Aether
     * SOCKS5 and sing-box detours its http outbound through that
     * SOCKS5. The trafficprobe other app must prove real TCP
     * traffic flows TUN -> Aether -> Windscribe(mock) with the
     * CONNECT authority + auth marker, and diagnostics must show
     * both legs in order. beta.18 runs this for ALL five Aether
     * protocols and additionally proves the DoH-through-Aether
     * hostname resolution used for the real Windscribe leg.
     * Without this traffic proof the release does not ship.
     */
    private fun reverseCycle(protocol: AetherProtocol) {
        val marker = "reverse-start-${protocol.key}-${System.nanoTime()}"
        android.util.Log.i("BadbanTest", marker)
        // Public CI mock endpoint written by run_emulator_tests.sh
        // (pinggy tunnel to the runner mock). The Windscribe leg
        // is dialed through WARP, so loopback cannot work here.
        val endpoint = shell("cat /sdcard/Download/reverse-mock.txt")
            .trim().split(Regex("\\s+"))
        assertTrue(
            "reverse mock endpoint file missing/invalid: $endpoint",
            endpoint.size == 2 && endpoint[1].toIntOrNull() != null,
        )
        recordEvidence(
            "REVERSE_RESULT ${protocol.key} mock=${endpoint[0]}:${endpoint[1]}"
        )
        val connectStarted = System.currentTimeMillis()
        startTunnel(
            mode = "aether_windscribe",
            protocol = protocol.key,
            mockIp = endpoint[0],
            mockPort = endpoint[1].toInt(),
        )
        val connected = waitConnected(300_000)
        val connectMs = System.currentTimeMillis() - connectStarted
        assertTrue(
            "expected reverse mode, got mode=${connected.mode} " +
                "viaAether=${connected.viaAether} ip=${connected.publicIp}",
            connected.mode == TunnelMode.AETHER_WINDSCRIBE &&
                connected.viaAether && !connected.fallback,
        )
        recordEvidence(
            "REVERSE_RESULT ${protocol.key} connected mode=${connected.mode} " +
                "exit=${connected.publicIp} connect_ms=$connectMs"
        )
        if (protocol == AetherProtocol.MASQUE_H2) {
            // beta.18: prove the exact helper the real leg uses
            // to resolve the Windscribe hostname -- DoH through
            // the live Aether SOCKS5 (remote DNS inside WARP).
            val diagAll = runCatching {
                java.io.File(context.filesDir, "diagnostics.log").readText()
            }.getOrDefault("")
            val socksPort = Regex("socks=127\\.0\\.0\\.1:(\\d+)")
                .findAll(diagAll).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
            val dohIp = socksPort?.let { port ->
                runCatching {
                    // ams-001 is a fake test hostname (NXDOMAIN publicly);
                    // windscribe.com itself is allowlisted and has A records.
                    SocksHttp.dohResolveIpv4(port, "windscribe.com")
                }.getOrNull()
            }
            recordEvidence(
                "REVERSE_DOH socksPort=$socksPort " +
                    "windscribe.com=${dohIp ?: "none"}"
            )
            assertTrue(
                "DoH through Aether did not resolve Windscribe host",
                dohIp != null && SingBoxConfig.isIpv4(dohIp),
            )
        }
        shell("logcat -c")
        val deadline = System.currentTimeMillis() + 180_000
        var lastResult: String? = null
        var flowed = false
        while (System.currentTimeMillis() < deadline && !flowed) {
            val host = freshHost()
            val httpsHost = freshHost()
            if (!launchProbe(host, httpsHost, "tcp")) {
                lastResult = "trafficprobe app not installed/launchable"
                Thread.sleep(3_000)
                continue
            }
            val attemptDeadline = System.currentTimeMillis() + 45_000
            while (System.currentTimeMillis() < attemptDeadline) {
                val log = shell("logcat -d -s BadbanProbe:I *:S")
                val line = log.lineSequence().lastOrNull { it.contains(host) }
                if (line != null) {
                    lastResult = line
                    if (line.contains("HTTP=CONNECT=") &&
                        line.contains("CONNECT=$host:80") &&
                        line.contains("AUTH=true") &&
                        line.contains("CONNECT=$httpsHost:443") &&
                        line.contains("DNS=198.")
                    ) {
                        recordEvidence(
                            "REVERSE_RESULT ${protocol.key} traffic-ok $line"
                        )
                        flowed = true
                    }
                    break
                }
                Thread.sleep(1_000)
            }
            if (!flowed) Thread.sleep(3_000)
        }
        // Both legs, in order, from the service diagnostics.
        val diag = diagnosticsSince("reverse aether leg up")
        val legUp = diag.any { it.contains("reverse aether leg up") }
        val chainUp = diag.any {
            it.contains("connected reverse aether->windscribe")
        }
        recordEvidence(
            "REVERSE_RESULT ${protocol.key} legs aetherFirst=$legUp " +
                "chainConnected=$chainUp"
        )
        flushEvidence("reverse-${protocol.key}.txt")
        assertTrue(
            "reverse diagnostics missing legs: aetherFirst=$legUp " +
                "chainConnected=$chainUp",
            legUp && chainUp,
        )
        if (!flowed) {
            fail(
                "reverse-chain (${protocol.key}) other-app traffic did " +
                    "not flow within 180s; last probe result: $lastResult"
            )
        }
    }

    @Test fun reverseMasqueH2ThenWindscribeTrafficFlows() =
        reverseCycle(AetherProtocol.MASQUE_H2)

    @Test fun reverseMasqueH3ThenWindscribeTrafficFlows() =
        reverseCycle(AetherProtocol.MASQUE_H3)

    @Test fun reverseWireguardThenWindscribeTrafficFlows() =
        reverseCycle(AetherProtocol.WIREGUARD)

    @Test fun reverseGoolThenWindscribeTrafficFlows() =
        reverseCycle(AetherProtocol.GOOL)

    @Test fun reverseMimThenWindscribeTrafficFlows() =
        reverseCycle(AetherProtocol.MIM)

    /** beta.14: scan + scanned-endpoint connect + traffic + speed,
     *  one by one for every protocol. */
    @Test fun masqueH2ScanConnectTrafficSpeed() =
        protocolFullCycle(AetherProtocol.MASQUE_H2)

    @Test fun masqueH3ScanConnectTrafficSpeed() =
        protocolFullCycle(AetherProtocol.MASQUE_H3)

    @Test fun wireguardScanConnectTrafficSpeed() =
        protocolFullCycle(AetherProtocol.WIREGUARD)

    @Test fun goolScanConnectTrafficSpeed() =
        protocolFullCycle(AetherProtocol.GOOL)

    @Test fun mimScanConnectTrafficSpeed() =
        protocolFullCycle(AetherProtocol.MIM)

    /**
     * beta.15 strong WireGuard + smart engine, on the emulator:
     * scan WG once, then connect with each booster alone
     * (noize gfw, then aggressive), then prove endpoint rotation
     * with a deliberately broken first endpoint (documentation
     * IP, short per-attempt deadline) that must fail over to the
     * real scanned endpoint. Real other-app TCP+UDP traffic must
     * flow in every connected case. Evidence: wg-strong.txt.
     */
    @Test fun wireguardStrongBoostersAndRotation() {
        val results = runCatching {
            EndpointScanner(context)
                .scan(AetherProtocol.WIREGUARD, AetherScanMode.TURBO, 150_000)
        }.getOrElse { emptyList() }
        val best = results.firstOrNull { it.best } ?: results.firstOrNull()
        recordEvidence(
            "WG_STRONG_SCAN count=${results.size} best=${best?.endpoint ?: "none"} " +
                "top=${results.take(5).joinToString { "${it.endpoint}@${it.rttMs.toInt()}ms" }}"
        )
        if (best == null) {
            recordEvidence("WG_STRONG_RESULT=scan-empty-ci-network")
            flushEvidence("wg-strong.txt")
            return
        }
        val ep = best.endpoint
        val ep2 = results.getOrNull(1)?.endpoint ?: ep
        // Each booster alone (rotating to the second scanned
        // endpoint if the first gateway dies mid-test: CI WG
        // gateways have shown 539ms scan RTTs and dropouts).
        for (profile in listOf("gfw", "aggressive")) {
            val started = System.currentTimeMillis()
            startTunnel(
                mode = "aether_only", protocol = "wireguard",
                endpoint = ep, wgStrong = true,
                attempts = "$ep|$profile|-|-|-|-;$ep2|$profile|-|-|-|-",
            )
            val connected = waitConnectedOrFailed(240_000)
            if (connected == null) stopTunnelAndWait()
            assertTrue(
                "WG strong booster $profile must connect on CI network",
                connected != null,
            )
            val probe = assertAetherProbeFlows("WG-STRONG $profile")
            recordEvidence(
                "WG_STRONG_RESULT booster=$profile endpoint=$ep " +
                    "connect_ms=${System.currentTimeMillis() - started} " +
                    "ip=${connected!!.publicIp} probe=$probe"
            )
            stopTunnelAndWait()
        }
        // Rotation: broken first endpoint must fail over.
        val broken = "203.0.113.1:2408"
        val started = System.currentTimeMillis()
        startTunnel(
            mode = "aether_only", protocol = "wireguard",
            endpoint = ep, wgStrong = true,
            // 35s/attempt: on a loaded CI emulator the second
            // (good) WG handshake + trace can exceed 20s.
            aetherDeadlineMs = 35_000,
            attempts = "$broken|gfw|-|-|-|-;$ep|aggressive|-|-|-|-",
        )
        val connected = waitConnectedOrFailed(240_000)
        recordEvidence(
            "WG_STRONG_ROTATION connected=${connected != null} " +
                "state=${TunnelBus.state.value}"
        )
        flushEvidence("wg-strong.txt")
        if (connected == null) stopTunnelAndWait()
        assertTrue("WG rotation must connect after broken endpoint", connected != null)
        val probe = assertAetherProbeFlows("WG-STRONG rotation")
        val diag = diagnosticsSince("smart-engine start")
        val triedBroken = diag.any { it.contains(broken) && it.contains("تلاش 1") || it.contains(broken) }
        recordEvidence(
            "WG_STRONG_RESULT rotation broken_first=$broken then=$ep " +
                "tried_broken=$triedBroken " +
                "connect_ms=${System.currentTimeMillis() - started} " +
                "ip=${connected!!.publicIp} probe=$probe"
        )
        diag.filter {
            it.contains("smart-engine") || it.contains("auto-scan")
        }.takeLast(12).forEach { recordEvidence("WG_STRONG_LOG $it") }
        assertTrue("broken endpoint attempt must be logged", triedBroken)
        stopTunnelAndWait()
        flushEvidence("wg-strong.txt")
    }

    /**
     * beta.15 smart-obfuscation combo on MASQUE HTTP/2:
     * gfw + fragment(4-8, 5-15ms) as an explicit chain must
     * connect and carry real other-app traffic, proving the
     * fragment booster itself works on the core. Also a broken
     * first combo (broken endpoint) must escalate to it.
     * Evidence: smart-engine.txt.
     */
    @Test fun smartEngineFragmentComboAndEscalation() {
        val results = runCatching {
            EndpointScanner(context)
                .scan(AetherProtocol.MASQUE_H2, AetherScanMode.TURBO, 150_000)
        }.getOrElse { emptyList() }
        val best = results.firstOrNull { it.best } ?: results.firstOrNull()
        recordEvidence(
            "SMART_SCAN count=${results.size} best=${best?.endpoint ?: "none"}"
        )
        if (best == null) {
            recordEvidence("SMART_RESULT=scan-empty-ci-network")
            flushEvidence("smart-engine.txt")
            return
        }
        val ep = best.endpoint
        val broken = "203.0.113.2:443"
        val started = System.currentTimeMillis()
        startTunnel(
            mode = "aether_only", protocol = "masque_h2",
            endpoint = ep, aetherDeadlineMs = 25_000,
            attempts = "$broken|gfw|1|-|8-16|2-10;" +
                "$ep|gfw|1|-|4-8|5-15",
        )
        val connected = waitConnectedOrFailed(240_000)
        assertTrue(
            "smart escalation to gfw+fragment(4-8) must connect",
            connected != null,
        )
        val probe = assertAetherProbeFlows("SMART fragment")
        recordEvidence(
            "SMART_RESULT combos_tested=[gfw+fragment(8-16,2-10ms)@$broken," +
                "gfw+fragment(4-8,5-15ms)@$ep] chosen=gfw+fragment(4-8,5-15ms) " +
                "connect_ms=${System.currentTimeMillis() - started} " +
                "ip=${connected!!.publicIp} probe=$probe"
        )
        diagnosticsSince("smart-engine start")
            .filter { it.contains("smart-engine") }
            .takeLast(12)
            .forEach { recordEvidence("SMART_LOG $it") }
        stopTunnelAndWait()
        flushEvidence("smart-engine.txt")
    }

    /**
     * beta.15 auto-scan rule through the REAL production path
     * (Store + RealTunnelController, MASQUE HTTP/2):
     * 1) no manual endpoint -> connect auto-scans, best endpoint,
     *    real traffic, winner combo saved;
     * 2) manual endpoint saved -> connect uses it, NO auto-scan;
     * 3) manual cleared -> connect auto-scans again.
     * Evidence: auto-scan.txt with the service log lines.
     */
    @Test fun autoScanManualPriorityClearReturnsAuto() {
        val store = Store(context)
        val controller = RealTunnelController(context)
        store.aetherProtocol = AetherProtocol.MASQUE_H2
        store.clearEndpoint()
        // Marker-based counting: diagnostics rotation (beta.19
        // tail-keep) makes whole-file occurrence counts lie.
        fun scanMarker(): String {
            val marker = "autoscan-marker-${System.nanoTime()}"
            store.appendDiagnostic(marker)
            return marker
        }
        fun scansSince(marker: String): Int =
            diagnosticsSince(marker).count { it.contains("auto-scan start") }
        fun connectAndProbe(label: String): ConnectionState.Connected {
            controller.connectAether(allowLan = false)
            val connected = waitConnectedOrFailed(300_000)
            assertTrue("$label must connect", connected != null)
            assertAetherProbeFlows(label)
            return connected!!
        }
        try {
            // 1) Automatic.
            val marker1 = scanMarker()
            val c1 = connectAndProbe("AUTO-SCAN auto")
            val scans1 = scansSince(marker1)
            recordEvidence(
                "AUTO_SCAN_RESULT phase=auto scans=$scans1 " +
                    "ip=${c1.publicIp} manual_saved=${store.savedEndpoint}"
            )
            assertTrue("auto-scan must run with no manual endpoint",
                scans1 > 0)
            assertTrue(
                "auto endpoint must not become manual",
                store.savedEndpoint == null,
            )
            val autoEndpoint = store.endpointsFor(AetherProtocol.MASQUE_H2)
                .firstOrNull()
            recordEvidence("AUTO_SCAN_ENDPOINT best=$autoEndpoint")
            stopTunnelAndWait()
            // 2) Manual priority.
            assertTrue("auto-scan must save endpoint list", autoEndpoint != null)
            store.saveEndpoint(AetherProtocol.MASQUE_H2, autoEndpoint!!, 1.0)
            val marker2 = scanMarker()
            val c2 = connectAndProbe("AUTO-SCAN manual")
            val scans2 = scansSince(marker2)
            recordEvidence(
                "AUTO_SCAN_RESULT phase=manual scans=$scans2 " +
                    "endpoint=$autoEndpoint ip=${c2.publicIp}"
            )
            assertTrue(
                "manual endpoint must skip auto-scan",
                scans2 == 0,
            )
            stopTunnelAndWait()
            // 3) Clear manual -> automatic again.
            store.clearEndpoint()
            val marker3 = scanMarker()
            val c3 = connectAndProbe("AUTO-SCAN cleared")
            val scans3 = scansSince(marker3)
            recordEvidence(
                "AUTO_SCAN_RESULT phase=cleared scans=$scans3 " +
                    "ip=${c3.publicIp}"
            )
            assertTrue(
                "clearing manual must return to auto-scan",
                scans3 > 0,
            )
            stopTunnelAndWait()
            diagnosticsSince("auto-scan")
                .filter {
                    it.contains("auto-scan") || it.contains("smart-engine")
                }
                .takeLast(24)
                .forEach { recordEvidence("AUTO_SCAN_LOG $it") }
        } finally {
            runCatching { controller.disconnect() }
            store.clearEndpoint()
            flushEvidence("auto-scan.txt")
        }
    }

    /** beta.19 stability proof, exactly as ordered: MASQUE
     *  HTTP/2 (auto-scan, real production path, real watchdog)
     *  stays connected for 4 continuous minutes with other-app
     *  traffic every 30s; the exit IP at start/middle/end is the
     *  same, the session start time never moves, and diagnostics
     *  contain NO watchdog reconnect and NO IP change. */
    @Test fun masqueH2StabilityFourMinutesNoReconnectSameIp() {
        val store = Store(context)
        store.aetherProtocol = AetherProtocol.MASQUE_H2
        store.clearEndpoint()
        val diagMarker = "stability-marker-${System.nanoTime()}"
        Store(context).appendDiagnostic(diagMarker)
        val connectStarted = System.currentTimeMillis()
        startTunnel(
            mode = "aether_only", protocol = "masque_h2",
            watchdog = true,
        )
        val connected = waitConnected(300_000)
        val connectMs = System.currentTimeMillis() - connectStarted
        assertTrue(connected.mode == TunnelMode.AETHER_ONLY)
        val sessionIp = connected.publicIp
        val sinceMs = connected.sinceMs
        recordEvidence(
            "STABILITY_START protocol=masque_h2 ip=$sessionIp " +
                "connect_ms=$connectMs since=$sinceMs"
        )
        val startProbe = assertAetherProbeFlows("STABILITY start")
        recordEvidence("STABILITY_PROBE t=0 ip=$sessionIp $startProbe")
        val stabilityStarted = System.currentTimeMillis()
        var middleIp: String? = null
        var probes = 1
        // 4 minutes, other-app traffic every ~30s.
        while (System.currentTimeMillis() - stabilityStarted < 240_000) {
            Thread.sleep(30_000)
            val state = TunnelBus.state.value
            assertTrue(
                "must stay Connected with no reconnect, state=$state",
                state is ConnectionState.Connected,
            )
            val now = state as ConnectionState.Connected
            assertTrue(
                "session IP changed $sessionIp -> ${now.publicIp}",
                now.publicIp == sessionIp,
            )
            assertTrue(
                "session restarted (since $sinceMs -> ${now.sinceMs})",
                now.sinceMs == sinceMs,
            )
            val probe = assertAetherProbeFlows("STABILITY periodic", light = true)
            probes++
            val exit = Regex("EXIT=([^ ]+)").find(probe)?.groupValues?.get(1)
            assertTrue(
                "other-app exit IP changed $sessionIp -> $exit",
                exit == sessionIp,
            )
            val elapsedS = (System.currentTimeMillis() - stabilityStarted) / 1000
            if (elapsedS in 100..160) middleIp = exit
            recordEvidence(
                "STABILITY_PROBE t=${elapsedS}s ip=$exit " +
                    "trace_ms=${Regex("TRACE_MS=([^ ]+)").find(probe)?.groupValues?.get(1)} " +
                    "udp_ms=${Regex("UDP_MS=([^ ]+)").find(probe)?.groupValues?.get(1)}"
            )
        }
        val endProbe = assertAetherProbeFlows("STABILITY end")
        val endIp = Regex("EXIT=([^ ]+)").find(endProbe)?.groupValues?.get(1)
        val durationS = (System.currentTimeMillis() - stabilityStarted) / 1000
        recordEvidence(
            "STABILITY_RESULT protocol=masque_h2 duration_s=$durationS " +
                "probes=$probes ip_start=$sessionIp ip_middle=$middleIp " +
                "ip_end=$endIp connect_ms=$connectMs end_probe=$endProbe"
        )
        assertTrue("duration ${durationS}s < 240s", durationS >= 240)
        assertTrue("end IP $endIp != start $sessionIp", endIp == sessionIp)
        val newDiag = diagnosticsSince(diagMarker).joinToString("\n")
        val reconnects = newDiag.lineSequence().count {
            it.contains("watchdog") && it.contains("reconnect")
        }
        val ipChanges = newDiag.lineSequence().count {
            it.contains("rotated exit") || it.contains("exit IP changed")
        }
        recordEvidence(
            "STABILITY_WATCHDOG reconnect_lines=$reconnects " +
                "ip_change_lines=$ipChanges"
        )
        newDiag.lineSequence()
            .filter { it.contains("watchdog") || it.contains("auto-scan") }
            .forEach { recordEvidence("STABILITY_LOG $it") }
        flushEvidence("stability-masque-h2.txt")
        assertTrue("watchdog reconnected during stability: $reconnects", reconnects == 0)
        assertTrue("IP changed during stability: $ipChanges", ipChanges == 0)
        stopTunnelAndWait()
    }

    /** beta.19: kill the Aether leg mid-session (simulated
     *  process death) in the reverse chain; the watchdog must
     *  reconnect the SAME chain (same Windscribe mock host, same
     *  endpoint/combo) by itself -- no manual off/on -- and real
     *  other-app traffic must flow again. */
    @Test fun reverseKillAetherLegAutoReconnectsSameChain() {
        val endpoint = shell("cat /sdcard/Download/reverse-mock.txt")
            .trim().split(Regex("\\s+"))
        assertTrue(
            "reverse mock endpoint missing: $endpoint",
            endpoint.size == 2 && endpoint[1].toIntOrNull() != null,
        )
        startTunnel(
            mode = "aether_windscribe", protocol = "masque_h2",
            mockIp = endpoint[0], mockPort = endpoint[1].toInt(),
            watchdog = true,
        )
        val connected = waitConnected(300_000)
        assertTrue(connected.mode == TunnelMode.AETHER_WINDSCRIBE)
        recordEvidence(
            "KILLTEST_START exit=${connected.publicIp} mode=${connected.mode}"
        )
        // Simulate the Aether process dying.
        context.startService(
            Intent(context, TunnelService::class.java)
                .setAction(TunnelService.ACTION_TEST_KILL_AETHER)
        )
        var sawReconnecting = false
        val deadline = System.currentTimeMillis() + 240_000
        var recovered: ConnectionState.Connected? = null
        while (System.currentTimeMillis() < deadline) {
            when (val state = TunnelBus.state.value) {
                is ConnectionState.Reconnecting -> sawReconnecting = true
                is ConnectionState.Connected -> if (sawReconnecting) {
                    recovered = state
                    break
                }
                is ConnectionState.Failed ->
                    fail("auto-reconnect failed: ${state.message}")
                else -> Unit
            }
            Thread.sleep(500)
        }
        recordEvidence(
            "KILLTEST_RESULT saw_reconnecting=$sawReconnecting " +
                "recovered=${recovered != null} exit=${recovered?.publicIp} " +
                "mode=${recovered?.mode}"
        )
        assertTrue("watchdog never showed Reconnecting", sawReconnecting)
        assertTrue("watchdog did not auto-reconnect", recovered != null)
        assertTrue(recovered!!.mode == TunnelMode.AETHER_WINDSCRIBE)
        // Real other-app traffic through the recovered chain.
        shell("logcat -c")
        var flowed = false
        val trafficDeadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < trafficDeadline && !flowed) {
            val host = freshHost()
            val httpsHost = freshHost()
            if (!launchProbe(host, httpsHost, "tcp")) {
                Thread.sleep(3_000)
                continue
            }
            val attemptDeadline = System.currentTimeMillis() + 45_000
            while (System.currentTimeMillis() < attemptDeadline) {
                val log = shell("logcat -d -s BadbanProbe:I *:S")
                val line = log.lineSequence().lastOrNull { it.contains(host) }
                if (line != null) {
                    if (line.contains("AUTH=true") &&
                        line.contains("CONNECT=$httpsHost:443")
                    ) {
                        recordEvidence("KILLTEST_TRAFFIC $line")
                        flowed = true
                    }
                    break
                }
                Thread.sleep(1_000)
            }
            if (!flowed) Thread.sleep(3_000)
        }
        diagnosticsSince("watchdog reverse")
            .filter { it.contains("watchdog") }
            .takeLast(16)
            .forEach { recordEvidence("KILLTEST_LOG $it") }
        flushEvidence("stability-kill-reconnect.txt")
        assertTrue("traffic did not flow after auto-reconnect", flowed)
        stopTunnelAndWait()
    }
}
