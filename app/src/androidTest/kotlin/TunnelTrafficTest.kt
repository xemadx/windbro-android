package app.windbro

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Receives the trafficprobe helper app's result broadcast. */
class ProbeResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        ProbeResult.deliver(intent.getStringExtra("result") ?: "")
    }
}

object ProbeResult {
    @Volatile private var latch = CountDownLatch(1)
    @Volatile private var value: String? = null

    fun reset() {
        value = null
        latch = CountDownLatch(1)
    }

    fun deliver(result: String) {
        value = result
        latch.countDown()
    }

    fun await(timeoutMs: Long): String? =
        if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) value else null
}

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
 * VPN) performs DNS + HTTP + HTTPS + direct-IP requests and
 * broadcasts the raw results back for assertion. The in-app probe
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

    private fun send(action: String) {
        context.sendBroadcast(
            Intent(action).setComponent(
                ComponentName("app.windbro", "app.windbro.TestTunnelReceiver")
            )
        )
    }

    @Before fun setUp() {
        // Pre-grant VPN consent (no dialog in CI). Shell uid may set
        // this app-op; run_emulator_tests.sh does the same via adb.
        runCatching {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("appops set app.windbro ACTIVATE_VPN allow")
                .close()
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
        send("app.windbro.TEST_TUNNEL_START")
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
        val deadline = System.currentTimeMillis() + 120_000
        var lastResult: String? = null
        while (System.currentTimeMillis() < deadline) {
            val host = freshHost()
            val httpsHost = freshHost()
            ProbeResult.reset()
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
            val result = ProbeResult.await(30_000)
            lastResult = result
            if (result != null &&
                result.contains("BADBAN-TUNNEL-OK") &&
                result.contains("CONNECT=$host:80") &&
                result.contains("AUTH=true") &&
                result.contains("CONNECT=$httpsHost:443") &&
                result.contains("CONNECT=203.0.113.10:80")
            ) {
                // DNS fake-IP + HTTP + HTTPS + direct-IP all travelled
                // TUN -> sing-box -> CONNECT through the mock proxy,
                // from another app's UID.
                assertTrue(result.contains("DNS=198."))
                return
            }
            Thread.sleep(3_000)
        }
        fail(
            "other-app traffic did not flow through the tunnel within 120s; " +
                "last probe result: $lastResult"
        )
    }
}
