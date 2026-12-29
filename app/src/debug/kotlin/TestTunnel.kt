package app.windbro

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Calendar
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.security.auth.x500.X500Principal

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

    /** Self-signed server certificate from the Android Keystore, so
     *  the synthetic HTTPS endpoint needs no bundled key material.
     *  The test client trusts all certificates (debug only). */
    private fun serverSslContext(): SSLContext {
        val alias = "badban-mock-proxy-v2"
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(alias)) {
            val notBefore = Calendar.getInstance()
            val notAfter = Calendar.getInstance().apply { add(Calendar.YEAR, 1) }
            val generator = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore"
            )
            generator.initialize(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY or
                        KeyProperties.PURPOSE_ENCRYPT or
                        KeyProperties.PURPOSE_DECRYPT,
                )
                    .setKeySize(2048)
                    .setCertificateSubject(X500Principal("CN=example.test"))
                    .setCertificateSerialNumber(BigInteger.ONE)
                    .setCertificateNotBefore(notBefore.time)
                    .setCertificateNotAfter(notAfter.time)
                    .setDigests(
                        KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384,
                        KeyProperties.DIGEST_SHA512,
                    )
                    // TLS 1.3 CertificateVerify uses RSASSA-PSS; RSA
                    // key exchange uses PKCS#1 decryption. Both must
                    // be authorized or Conscrypt fails the handshake
                    // with an RSA internal error (seen in CI).
                    .setSignaturePaddings(
                        KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                        KeyProperties.SIGNATURE_PADDING_RSA_PSS,
                    )
                    .setEncryptionPaddings(
                        KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1
                    )
                    .build()
            )
            generator.generateKeyPair()
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, null)
        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, null)
        }
    }
}

/** Debug-only entry point driven by the instrumented tunnel test. */
class TestTunnelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_START -> {
                val port = MockProxy.start()
                PendingConfig.put(
                    PendingConfig.Config(
                        centerKey = "test",
                        centerTitle = "Mock proxy (emulator test)",
                        // Allowlisted name (config validation), resolved
                        // to the local mock by the debug test path.
                        hostnames = listOf("ams-001.windscribe.com"),
                        creds = ProxyCreds("testuser", "testpass"),
                        allowLan = false,
                        testProxyIp = "127.0.0.1",
                        testProxyPort = port,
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
                MockProxy.stop()
                Log.i("BadbanTest", "test tunnel stop requested")
            }
        }
    }

    companion object {
        const val ACTION_START = "app.windbro.TEST_TUNNEL_START"
        const val ACTION_STOP = "app.windbro.TEST_TUNNEL_STOP"
    }
}
