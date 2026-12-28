package app.windbro

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** TLS-handshake latency probe to port 443 of an allowlisted proxy host.
 *  The certificate is intentionally not trusted for ping purposes — no
 *  data and no credentials are ever sent; we only time the handshake.
 *  The real tunnel connection verifies certificates normally. */
object Ping {
    private val trustAll: Array<TrustManager> = arrayOf(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    })

    const val MAX_PARALLEL = 16
    const val TIMEOUT_MS = 3_000

    suspend fun pingMs(hostname: String, timeoutMs: Int = TIMEOUT_MS): Long? {
        val host = Validation.validateProxyHostname(hostname) ?: return null
        return withContext(Dispatchers.IO) {
            val started = System.nanoTime()
            runCatching {
                val context = SSLContext.getInstance("TLS").apply {
                    init(null, trustAll, SecureRandom())
                }
                (context.socketFactory.createSocket() as SSLSocket).use { socket ->
                    socket.sslParameters = socket.sslParameters.apply {
                        serverNames = listOf(SNIHostName(host))
                    }
                    socket.connect(InetSocketAddress(host, 443), timeoutMs)
                    socket.soTimeout = timeoutMs
                    socket.startHandshake()
                }
                (System.nanoTime() - started) / 1_000_000
            }.getOrNull()
        }
    }

    /**
     * Pings every center's first host with bounded parallelism and a
     * hard per-host timeout (beta.8): a hung host can never lock the
     * UI or stall the whole sweep, and results stream back through
     * [onResult] as they land instead of all at the end. The timeout
     * starts only once a permit is held, so queued hosts are not
     * timed out before they even start.
     */
    suspend fun pingAll(
        centers: List<DataCenter>,
        parallelism: Int = MAX_PARALLEL,
        timeoutMs: Long = TIMEOUT_MS.toLong(),
        ping: suspend (String) -> Long? = { pingMs(it) },
        onResult: ((String, Long?) -> Unit)? = null,
    ): Map<String, Long?> = coroutineScope {
        val semaphore = Semaphore(parallelism.coerceIn(1, 32))
        centers.map { center ->
            async {
                val host = center.hosts.firstOrNull()?.hostname
                val result = if (host == null) {
                    null
                } else {
                    semaphore.withPermit {
                        withTimeoutOrNull(timeoutMs.coerceAtLeast(1)) { ping(host) }
                    }
                }
                onResult?.invoke(center.key, result)
                center.key to result
            }
        }.awaitAll().toMap()
    }

    /** Fastest reachable center, or null. Pure, unit-tested. */
    fun fastest(centers: List<DataCenter>, pings: Map<String, Long?>): DataCenter? =
        centers.filter { pings[it.key] != null }
            .minByOrNull { pings[it.key] ?: Long.MAX_VALUE }

    fun sortByPing(centers: List<DataCenter>, pings: Map<String, Long?>): List<DataCenter> =
        centers.sortedWith(
            compareBy<DataCenter> { pings[it.key] == null }
                .thenBy { pings[it.key] ?: Long.MAX_VALUE }
                .thenBy { it.countryName.lowercase() }
                .thenBy { it.city.lowercase() }
        )
}
