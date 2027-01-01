package app.windbro.probe

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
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
 * Emulator-only "other app" for TunnelTrafficTest (see module
 * build.gradle.kts). Runs DNS + HTTP + HTTPS + direct-IP checks from
 * this package's own UID — inside the VPN — and broadcasts the raw
 * results back to the instrumented test for assertion.
 */
class ProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val host = intent.getStringExtra(EXTRA_HOST) ?: "example.test"
        val httpsHost = intent.getStringExtra(EXTRA_HTTPS_HOST) ?: host
        val mode = intent.getStringExtra(EXTRA_MODE) ?: "tcp"
        Thread {
            val result = runCatching {
                when (mode) {
                    "aether" -> runAetherChecks(host)
                    // beta.19 stability: trace + UDP only, no download.
                    "aether_light" -> runAetherChecks(host, light = true)
                    else -> runChecks(host, httpsHost)
                }
            }
                .getOrElse { "ERROR host=$host ${it.javaClass.simpleName}: ${it.message}" }
            // One log line; the test reads it via shell logcat
            // (broadcasts to the test package are AppsFilter-blocked).
            Log.i("BadbanProbe", result.replace('\n', ' '))
            runOnUiThread { finish() }
        }.apply { isDaemon = true }.start()
    }

    private fun runChecks(host: String, httpsHost: String): String {
        // Compact one-line summary: full HTTP responses made the
        // logcat line long enough to be truncated when the test
        // reads it back through a shell command.
        val fakeIp = resolveFakeIp(host)
        val http = httpGet(fakeIp, 80, host)
        val httpsFakeIp = resolveFakeIp(httpsHost)
        val https = httpsGet(httpsFakeIp, httpsHost)
        val direct = httpGet(InetAddress.getByName("203.0.113.10"), 80, "203.0.113.10")
        fun marker(response: String): String =
            response.substringAfter("BADBAN-TUNNEL-OK ", "MISSING")
                .lineSequence().first().trim()
        return "DNS=${fakeIp.hostAddress} HTTP=${marker(http)} " +
            "HTTPS_DNS=${httpsFakeIp.hostAddress} HTTPS=${marker(https)} " +
            "DIRECT=${marker(direct)}"
    }

    /**
     * Aether mode checks from this other-app UID, inside the TUN:
     * - HTTPS to www.cloudflare.com/cdn-cgi/trace must show warp=on
     *   (proves TCP really exits via WARP, not the mock/Windscribe);
     * - raw UDP DNS queries to 8.8.8.8 and 1.1.1.1 :53 must get
     *   replies (proves UDP through TUN -> SOCKS5 UDP ASSOCIATE ->
     *   MASQUE; in TCP-only mode UDP is rejected and this times out);
     * - HTTPS to literal 1.1.1.1 trace must also show warp=on
     *   (direct-IP TCP, no DNS involved).
     * [host] is only a unique marker so the test can find this
     * attempt's log line.
     */
    private fun runAetherChecks(host: String, light: Boolean = false): String {
        val fakeIp = resolveFakeIp("www.cloudflare.com")
        // Latency: three timed trace round-trips, report the median.
        val traceTimes = mutableListOf<Long>()
        var trace = ""
        repeat(3) {
            val started = System.currentTimeMillis()
            trace = httpsGetReal(fakeIp, "www.cloudflare.com", "/cdn-cgi/trace")
            traceTimes += System.currentTimeMillis() - started
        }
        val traceMs = traceTimes.sorted()[1]
        val warp = trace.lineSequence()
            .firstOrNull { it.startsWith("warp=") }?.substringAfter("warp=")?.trim()
        val exitIp = trace.lineSequence()
            .firstOrNull { it.startsWith("ip=") }?.substringAfter("ip=")?.trim()
        val udpStarted = System.currentTimeMillis()
        val udpOk = listOf("8.8.8.8", "1.1.1.1").count { udpDns(it) }
        val udpMs = System.currentTimeMillis() - udpStarted
        val directTrace = httpsGetReal(
            InetAddress.getByName("1.1.1.1"), "one.one.one.one", "/cdn-cgi/trace"
        )
        val directWarp = directTrace.lineSequence()
            .firstOrNull { it.startsWith("warp=") }?.substringAfter("warp=")?.trim()
        val speed = if (light) "DOWN_MBPS=light" else downloadSpeed()
        return "AETHER host=$host DNS=${fakeIp.hostAddress} WARP=$warp " +
            "EXIT=$exitIp UDP=$udpOk/2 DIRECT_WARP=$directWarp " +
            "TRACE_MS=$traceMs UDP_MS=$udpMs $speed"
    }

    /** Download throughput through the tunnel, timed. Tries a few
     *  public test files until one returns a real body (>500 KB);
     *  reported as numbers only, never masks the warp/UDP proof. */
    private fun downloadSpeed(): String {
        val sources = listOf(
            "speed.cloudflare.com" to "/__down?bytes=2000000",
            "proof.ovh.net" to "/files/1Mb.dat",
            "cachefly.cachefly.net" to "/1mb.test",
        )
        var last = "DOWN_ERROR=none"
        for ((host, path) in sources) {
            last = runCatching { downloadFrom(host, path) }
                .getOrElse { "DOWN_ERROR=${it.javaClass.simpleName}" }
            val bytes = Regex("DOWN_BYTES=(\\d+)").find(last)
                ?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            if (bytes > 500_000L) return last
        }
        return last
    }

    private fun downloadFrom(host: String, path: String): String {
        val address = resolveFakeIp(host)
        val socket = javax.net.ssl.SSLSocketFactory.getDefault()
            .createSocket() as javax.net.ssl.SSLSocket
        return socket.use {
            it.connect(InetSocketAddress(address, 443), 15_000)
            it.soTimeout = 30_000
            it.sslParameters = it.sslParameters.apply {
                serverNames = listOf(SNIHostName(host))
            }
            it.startHandshake()
            val started = System.currentTimeMillis()
            it.outputStream.write(
                ("GET $path HTTP/1.1\r\nHost: $host\r\n" +
                    "User-Agent: BadbanProbe/2.0\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            it.outputStream.flush()
            val buffer = ByteArray(65_536)
            var total = 0L
            while (true) {
                val n = it.inputStream.read(buffer)
                if (n < 0) break
                total += n
            }
            val elapsedMs = (System.currentTimeMillis() - started).coerceAtLeast(1)
            val mbps = total * 8.0 / elapsedMs / 1_000.0
            "DOWN_BYTES=$total DOWN_MS=$elapsedMs " +
                "DOWN_MBPS=${"%.2f".format(mbps)} DOWN_SRC=$host"
        }
    }

    private fun httpsGetReal(address: InetAddress, host: String, path: String): String {
        val socket = javax.net.ssl.SSLSocketFactory.getDefault()
            .createSocket() as javax.net.ssl.SSLSocket
        socket.use {
            it.connect(InetSocketAddress(address, 443), 15_000)
            it.soTimeout = 15_000
            it.sslParameters = it.sslParameters.apply {
                serverNames = listOf(SNIHostName(host))
            }
            it.startHandshake()
            // The socket connected to a fake-IP, so endpoint
            // identification would check the wrong name; verify the
            // certificate against the real hostname explicitly.
            check(
                javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier()
                    .verify(host, it.session)
            ) { "certificate does not match $host" }
            it.outputStream.write(
                ("GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            it.outputStream.flush()
            return it.inputStream.bufferedReader().readText()
        }
    }

    /** One raw DNS-over-UDP query; true only on a matching reply. */
    private fun udpDns(server: String): Boolean = runCatching {
        val txid = (System.nanoTime() and 0xFFFF).toInt()
        val query = mutableListOf<Byte>()
        query += (txid shr 8).toByte(); query += txid.toByte()
        query += 0x01; query += 0x00 // RD
        query += 0x00; query += 0x01 // QDCOUNT
        query += 0x00; query += 0x00
        query += 0x00; query += 0x00
        query += 0x00; query += 0x00
        for (label in listOf("example", "com")) {
            query += label.length.toByte()
            label.forEach { query += it.code.toByte() }
        }
        query += 0x00
        query += 0x00; query += 0x01 // A
        query += 0x00; query += 0x01 // IN
        DatagramSocket().use { socket ->
            socket.soTimeout = 10_000
            val bytes = query.toByteArray()
            socket.send(
                DatagramPacket(
                    bytes, bytes.size,
                    InetAddress.getByName(server), 53,
                )
            )
            val buffer = ByteArray(2048)
            val reply = DatagramPacket(buffer, buffer.size)
            socket.receive(reply)
            val data = reply.data
            val replyTxid = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
            val answers = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)
            replyTxid == txid && answers >= 1
        }
    }.getOrDefault(false)

    private fun resolveFakeIp(host: String): InetAddress {
        val addresses = InetAddress.getAllByName(host)
        return addresses.firstOrNull {
            val bytes = it.address
            bytes.size == 4 && (bytes[0].toInt() and 0xFF) == 198 &&
                (bytes[1].toInt() and 0xFE) == 18
        } ?: error(
            "DNS for $host did not return a fake-IP (198.18.0.0/15): " +
                addresses.joinToString { it.hostAddress ?: "?" }
        )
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

    companion object {
        const val EXTRA_HOST = "host"
        const val EXTRA_MODE = "mode"
        const val EXTRA_HTTPS_HOST = "https_host"
        const val EXTRA_RESULT = "result"
        const val ACTION_RESULT = "app.windbro.probe.RESULT"
    }
}
