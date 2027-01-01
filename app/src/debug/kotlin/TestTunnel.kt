package app.windbro

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * DEBUG-ONLY emulator tunnel test harness. This file lives in the
 * debug source set, so it is never compiled into the release APK.
 *
 * It starts a local mock HTTP CONNECT proxy inside the app process
 * (which is excluded from the VPN, exactly like the real proxy
 * connection) and starts the real TunnelService/sing-box engine
 * pointed at that mock. The instrumented test then runs in a
 * *different* app process (app.windbro.test), so its DNS lookups and
 * TCP connections are real "other app" traffic through the TUN —
 * the exact path that was blackholed in beta.9 (mixed stack +
 * disallowed app) while the in-app probe still succeeded.
 *
 * The mock answers CONNECT synthetically for *.example.test (and
 * documentation IPs) with a marker body naming the CONNECT authority
 * it received, so the test can prove the request really travelled
 * TUN -> sing-box -> proxy. Other authorities (e.g. DoH to 1.1.1.1)
 * are relayed to the real destination from this process, which is
 * outside the VPN.
 */
object MockProxy {
    @Volatile private var server: ServerSocket? = null
    @Volatile var port: Int = 0
        private set

    /** Fallback test: refuse every Cloudflare authority (WARP API +
     *  MASQUE gateways) so the Aether leg cannot come up and the
     *  tunnel must fall back to TCP-only through this same mock. */
    @Volatile var blockCloudflare: Boolean = false

    internal fun isCloudflareAuthority(host: String): Boolean =
        host.endsWith(".cloudflare.com") ||
            host.endsWith(".cloudflareaccess.com") ||
            host.endsWith(".cloudflareclient.com") ||
            host.startsWith("162.159.") ||
            host.startsWith("188.114.") ||
            host.startsWith("104.28.") ||
            host.startsWith("104.16.") ||
            host.startsWith("172.64.")

    fun start(): Int {
        stop()
        val socket = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        server = socket
        port = socket.localPort
        Thread {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                Thread { handle(client) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; name = "badban-mock-proxy" }.start()
        Log.i("BadbanTest", "mock proxy listening on 127.0.0.1:$port")
        return port
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        port = 0
    }

    private fun readHeaders(input: InputStream): String {
        val sb = StringBuilder()
        var prev = 0
        while (sb.length < 16384) {
            val b = input.read()
            if (b < 0) break
            sb.append(b.toChar())
            if (prev == '\r'.code && sb.endsWith("\n\r\n")) break
            prev = b
        }
        return sb.toString()
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 15_000
            // No buffering: byte-wise header reads must not prefetch the
            // TLS ClientHello that the layered SSLSocket will read.
            val input = client.getInputStream()
            val headers = readHeaders(input)
            val requestLine = headers.lineSequence().firstOrNull() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2 || parts[0] != "CONNECT") {
                client.getOutputStream().write(
                    "HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII)
                )
                return
            }
            val authority = parts[1]
            val host = authority.substringBeforeLast(":").trim('[', ']')
            val targetPort = authority.substringAfterLast(":").toIntOrNull() ?: 443
            val hasAuth = headers.contains("Proxy-Authorization:", ignoreCase = true)
            Log.i("BadbanTest", "mock CONNECT $authority auth=$hasAuth")
            if (blockCloudflare && isCloudflareAuthority(host)) {
                Log.i("BadbanTest", "mock BLOCKED cloudflare CONNECT $authority")
                client.getOutputStream().write(
                    "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII)
                )
                return
            }
            val out = client.getOutputStream()
            out.write(
                "HTTP/1.1 200 Connection Established\r\n\r\n"
                    .toByteArray(Charsets.US_ASCII)
            )
            out.flush()

            val synthetic = host.endsWith(".example.test") || host == "example.test" ||
                host.startsWith("203.0.113.") || host.startsWith("198.51.100.")
            if (!synthetic) {
                relay(client, input, host, targetPort)
                return
            }
            val body = "BADBAN-TUNNEL-OK CONNECT=$authority AUTH=$hasAuth"
            val response = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n" +
                "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
            if (targetPort == 443) {
                val ssl = serverSslContext().socketFactory
                    .createSocket(client, host, targetPort, true) as SSLSocket
                ssl.useClientMode = false
                ssl.soTimeout = 15_000
                ssl.startHandshake()
                readHeaders(ssl.inputStream)
                ssl.outputStream.write(response.toByteArray(Charsets.US_ASCII))
                ssl.outputStream.flush()
                runCatching { ssl.close() }
            } else {
                readHeaders(input)
                out.write(response.toByteArray(Charsets.US_ASCII))
                out.flush()
            }
        } catch (e: Exception) {
            Log.w("BadbanTest", "mock proxy handle failed: ${e.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun relay(client: Socket, clientInput: InputStream, host: String, port: Int) {
        Socket(host, port).use { upstream ->
            upstream.soTimeout = 15_000
            val up = Thread {
                runCatching { copy(clientInput, upstream.getOutputStream()) }
                runCatching { upstream.shutdownOutput() }
            }.apply { isDaemon = true }
            up.start()
            runCatching { copy(upstream.getInputStream(), client.getOutputStream()) }
            runCatching { client.shutdownOutput() }
            up.join(5_000)
        }
    }

    private fun copy(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            output.flush()
        }
    }

    /** Self-signed test certificate (CN=example.test) as an embedded
     *  PKCS12, debug source set only. AndroidKeyStore RSA keys fail
     *  Conscrypt's TLS server handshake on the emulator (RSA internal
     *  error in CI), and this key protects nothing: it only serves
     *  the synthetic *.example.test endpoint to a trust-all client. */
    private fun serverSslContext(): SSLContext {
        val keyStore = KeyStore.getInstance("PKCS12")
        val bytes = android.util.Base64.decode(MOCK_PKCS12_B64, android.util.Base64.DEFAULT)
        keyStore.load(java.io.ByteArrayInputStream(bytes), "badban-test".toCharArray())
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, "badban-test".toCharArray())
        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, null)
        }
    }

    private const val MOCK_PKCS12_B64 =
"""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"""
}

/** Debug-only entry point driven by the instrumented tunnel test. */
class TestTunnelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_START -> {
                // mode: aether_only | windscribe_tcp | combined.
                // Legacy extras still map: aether=true -> combined.
                val modeName = intent.getStringExtra(EXTRA_MODE)
                val mode = when (modeName) {
                    "aether_only" -> TunnelMode.AETHER_ONLY
                    "combined" -> TunnelMode.WINDSCRIBE_AETHER
                    "aether_windscribe" -> TunnelMode.AETHER_WINDSCRIBE
                    "windscribe_tcp" -> TunnelMode.WINDSCRIBE_TCP
                    else -> if (intent.getBooleanExtra(EXTRA_AETHER, false)) {
                        TunnelMode.WINDSCRIBE_AETHER
                    } else {
                        TunnelMode.WINDSCRIBE_TCP
                    }
                }
                MockProxy.blockCloudflare =
                    intent.getBooleanExtra(EXTRA_BLOCK_AETHER, false)
                // Reverse test: public CI mock endpoint (reached
                // through WARP), not the local loopback mock.
                val mockIp = intent.getStringExtra("mock_ip")
                    ?.takeIf { it.matches(Regex("""\d+\.\d+\.\d+\.\d+""")) }
                val mockPort = intent.getIntExtra("mock_port", 0)
                val port = if (mockIp != null && mockPort > 0) {
                    mockPort
                } else {
                    MockProxy.start()
                }
                PendingConfig.put(
                    PendingConfig.Config(
                        centerKey = if (mode == TunnelMode.AETHER_ONLY) {
                            AETHER_CENTER_KEY
                        } else {
                            "test"
                        },
                        centerTitle = if (mode == TunnelMode.AETHER_ONLY) {
                            "Aether · WARP (emulator test)"
                        } else {
                            "Mock proxy (emulator test)"
                        },
                        hostnames = if (mode == TunnelMode.AETHER_ONLY) {
                            emptyList()
                        } else {
                            listOf("ams-001.windscribe.com")
                        },
                        creds = if (mode == TunnelMode.AETHER_ONLY) {
                            null
                        } else {
                            ProxyCreds("testuser", "testpass")
                        },
                        allowLan = false,
                        mode = mode,
                        testProxyIp = mockIp ?: "127.0.0.1",
                        testProxyPort = port,
                        testAetherDeadlineMs =
                            intent.getLongExtra(EXTRA_AETHER_DEADLINE_MS, 0L),
                        aetherProtocol = AetherProtocol.fromKey(
                            intent.getStringExtra(EXTRA_PROTOCOL)
                        ),
                        aetherEndpoint = intent.getStringExtra(EXTRA_ENDPOINT)
                            ?.takeIf { AetherPolicy.isValidEndpoint(it) },
                        wgStrong = intent.getBooleanExtra(EXTRA_WG_STRONG, true),
                        wgEndpoints = intent.getStringExtra(EXTRA_WG_ENDPOINTS)
                            ?.split(",")
                            ?.map { it.trim() }
                            ?.filter { AetherPolicy.isValidEndpoint(it) }
                            ?: emptyList(),
                        testWgAttempts = parseTestAttempts(
                            intent.getStringExtra(EXTRA_ATTEMPTS)
                        ),
                        testWatchdog = intent.getBooleanExtra(
                            "watchdog", false,
                        ),
                    )
                )
                context.startForegroundService(
                    Intent(context, TunnelService::class.java)
                        .setAction(TunnelService.ACTION_START)
                )
                Log.i("BadbanTest", "test tunnel start requested, mock port=$port")
            }
            ACTION_STOP -> {
                context.startService(
                    Intent(context, TunnelService::class.java)
                        .setAction(TunnelService.ACTION_STOP)
                )
                MockProxy.blockCloudflare = false
                MockProxy.stop()
                Log.i("BadbanTest", "test tunnel stop requested")
            }
        }
    }

    companion object {
        const val ACTION_START = "app.windbro.TEST_TUNNEL_START"
        const val ACTION_STOP = "app.windbro.TEST_TUNNEL_STOP"
        const val EXTRA_AETHER = "aether"
        const val EXTRA_MODE = "mode"
        const val EXTRA_BLOCK_AETHER = "block_aether"
        const val EXTRA_AETHER_DEADLINE_MS = "aether_deadline_ms"
        const val EXTRA_PROTOCOL = "protocol"
        const val EXTRA_ENDPOINT = "endpoint"
        const val EXTRA_WG_STRONG = "wg_strong"
        const val EXTRA_WG_ENDPOINTS = "wg_endpoints"
        const val EXTRA_ATTEMPTS = "attempts"

        /** Debug-only explicit smart-engine chain for emulator
         *  tests: attempts separated by ';', fields by '|':
         *  endpoint|noize|fragment|opener|fragmentSize|fragmentDelay
         *  ('-' or empty = unset). Lets a test force e.g. a broken
         *  first endpoint to prove rotation, or a single
         *  gfw+fragment combo to prove that booster connects. */
        fun parseTestAttempts(raw: String?): List<WgStrongAttempt>? {
            if (raw.isNullOrBlank()) return null
            val attempts = raw.split(";").mapNotNull { spec ->
                val f = spec.split("|")
                if (f.size != 6) return@mapNotNull null
                fun field(i: Int): String? =
                    f[i].trim().takeIf { it.isNotEmpty() && it != "-" }
                val endpoint = field(0)
                if (endpoint != null &&
                    !AetherPolicy.isValidEndpoint(endpoint)
                ) return@mapNotNull null
                WgStrongAttempt(
                    endpoint = endpoint,
                    noize = field(1),
                    fragment = field(2) == "1",
                    opener = field(3),
                    fragmentSize = field(4),
                    fragmentDelay = field(5),
                )
            }
            return attempts.takeIf { it.isNotEmpty() }
        }
    }
}
