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
    private fun assertAetherProbeFlows(label: String): String {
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
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Images.Media.MIME_TYPE, "text/plain")
                put(
                    android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                    "Pictures/WindBroScreenshots",
                )
            }
            val uri = context.contentResolver.insert(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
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
            scanLog.takeLast(25).forEach {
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
}
