package app.windbro.probe

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.util.Log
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
        Thread {
            val result = runCatching { runChecks(host, httpsHost) }
                .getOrElse { "ERROR ${it.javaClass.simpleName}: ${it.message}" }
            Log.i("BadbanProbe", result)
            sendBroadcast(
                Intent(ACTION_RESULT)
                    .setComponent(
                        ComponentName(
                            "app.windbro.test",
                            "app.windbro.ProbeResultReceiver",
                        )
                    )
                    .putExtra(EXTRA_RESULT, result)
            )
            runOnUiThread { finish() }
        }.apply { isDaemon = true }.start()
    }

    private fun runChecks(host: String, httpsHost: String): String {
        val out = StringBuilder()
        val fakeIp = resolveFakeIp(host)
        out.append("DNS=").append(fakeIp.hostAddress).append('\n')
        out.append("HTTP=").append(httpGet(fakeIp, 80, host).replace('\n', ' '))
            .append('\n')
        val httpsFakeIp = resolveFakeIp(httpsHost)
        out.append("HTTPS_DNS=").append(httpsFakeIp.hostAddress).append('\n')
        out.append("HTTPS=").append(httpsGet(httpsFakeIp, httpsHost).replace('\n', ' '))
            .append('\n')
        val direct = httpGet(InetAddress.getByName("203.0.113.10"), 80, "203.0.113.10")
        out.append("DIRECT=").append(direct.replace('\n', ' '))
        return out.toString()
    }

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
        const val EXTRA_HTTPS_HOST = "https_host"
        const val EXTRA_RESULT = "result"
        const val ACTION_RESULT = "app.windbro.probe.RESULT"
    }
}
