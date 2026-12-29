package app.windbro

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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SNIHostName
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Real-traffic tunnel test (beta.10 regression test for the beta.9
 * "connected but nothing opens" bug).
 *
 * The debug build contains a mock CONNECT proxy inside the app
 * process; this test runs in a different app process
 * (app.windbro.test), so every lookup/connection below is genuine
 * other-app traffic: system DNS -> TUN -> sing-box fake-IP/route ->
 * proxy outbound -> mock. The in-app probe succeeding is NOT enough
 * (it did in beta.9 while all app TCP hung in the mixed stack).
 *
 * Requires VPN permission pre-granted to app.windbro, which
 * tools/run_emulator_tests.sh does via
 * `adb shell appops set app.windbro ACTIVATE_VPN allow`.
 */
@RunWith(AndroidJUnit4::class)
class TunnelTrafficTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun send(action: String) {
        context.sendBroadcast(
            Intent(action).setComponent(
                ComponentName("app.windbro", "app.windbro.TestTunnelReceiver")
            )
        )
    }

    private var scenario: ActivityScenario<MainActivity>? = null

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

    private fun resolveFakeIp(host: String): InetAddress {
        val addresses = InetAddress.getAllByName(host)
        val fake = addresses.firstOrNull {
            val bytes = it.address
            bytes.size == 4 && (bytes[0].toInt() and 0xFF) == 198 &&
                (bytes[1].toInt() and 0xFE) == 18
        }
        assertTrue(
            "DNS for $host did not return a fake-IP (198.18.0.0/15): " +
                addresses.joinToString { it.hostAddress ?: "?" },
            fake != null,
        )
        return fake!!
    }

    private fun httpGet(address: InetAddress, port: Int, host: String): String {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(address, port), 10_000)
            socket.soTimeout = 10_000
            socket.getOutputStream().write(
                ("GET / HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            socket.getOutputStream().flush()
            return socket.getInputStream().bufferedReader().readText()
        }
    }

    private fun httpsGet(address: InetAddress, host: String): String {
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, trustAll, SecureRandom())
        }
        val socket = sslContext.socketFactory.createSocket() as javax.net.ssl.SSLSocket
        socket.use {
            it.connect(InetSocketAddress(address, 443), 10_000)
            it.soTimeout = 10_000
            it.sslParameters = it.sslParameters.apply {
                serverNames = listOf(SNIHostName(host))
            }
            it.startHandshake()
            it.outputStream.write(
                ("GET / HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            it.outputStream.flush()
            return it.inputStream.bufferedReader().readText()
        }
    }

    @Test fun otherAppTrafficFlowsThroughTunnel() {
        val deadline = System.currentTimeMillis() + 90_000
        var lastError: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                // 1) DNS from this (other) app must be hijacked into
                //    fake-IP, not answered by the underlying network.
                val host = freshHost()
                val fakeIp = resolveFakeIp(host)

                // 2) Plain HTTP to the fake-IP must travel TUN ->
                //    sing-box -> CONNECT through the mock proxy.
                val http = httpGet(fakeIp, 80, host)
                assertTrue("HTTP marker missing: $http", http.contains("BADBAN-TUNNEL-OK"))
                assertTrue(
                    "HTTP did not arrive via proxy CONNECT: $http",
                    http.contains("CONNECT=$host:80"),
                )
                assertTrue("proxy credentials missing: $http", http.contains("AUTH=true"))

                // 3) HTTPS (TLS inside the CONNECT tunnel) likewise.
                val httpsHost = freshHost()
                val httpsFakeIp = resolveFakeIp(httpsHost)
                val https = httpsGet(httpsFakeIp, httpsHost)
                assertTrue("HTTPS marker missing: $https", https.contains("BADBAN-TUNNEL-OK"))
                assertTrue(
                    "HTTPS did not arrive via proxy CONNECT: $https",
                    https.contains("CONNECT=$httpsHost:443"),
                )

                // 4) Direct-IP TCP (no DNS) must also be routed.
                val direct = httpGet(
                    InetAddress.getByName("203.0.113.10"), 80, "203.0.113.10"
                )
                assertTrue(
                    "direct-IP HTTP marker missing: $direct",
                    direct.contains("CONNECT=203.0.113.10:80"),
                )
                return // all real-traffic checks passed
            } catch (e: Throwable) {
                lastError = e
                Thread.sleep(3_000)
            }
        }
        fail(
            "other-app traffic did not flow through the tunnel within 90s; " +
                "last error: ${lastError?.javaClass?.simpleName}: ${lastError?.message}"
        )
    }
}
