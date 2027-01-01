package app.windbro

import android.content.Context
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/** beta.19 internet quality check (Settings): measures the raw
 *  network the user is actually on -- DNS, TCP ping/jitter/loss,
 *  UDP (DNS) ping/loss, and a real endpoint scan of every Aether
 *  transport (MASQUE h2/h3, WireGuard, gool, mim) including which
 *  ports answered -- then grades the connection and recommends
 *  the best protocol + endpoint, which can be applied in one tap.
 *
 *  It never touches a live tunnel: the ViewModel blocks it while
 *  connected/connecting with a clear warning, because measuring
 *  inside the tunnel would measure the tunnel, not the network,
 *  and disconnecting the user to measure is not acceptable. */

data class QualitySample(
    val label: String,
    val samplesMs: List<Long>,
    val attempts: Int,
) {
    val received: Int get() = samplesMs.size
    val lossPercent: Int
        get() = if (attempts == 0) 100
        else ((attempts - received) * 100 / attempts)
    val medianMs: Long?
        get() = samplesMs.sorted().takeIf { it.isNotEmpty() }
            ?.let { it[it.size / 2] }
    /** Mean absolute difference between consecutive samples. */
    val jitterMs: Long
        get() = if (samplesMs.size < 2) 0
        else samplesMs.zipWithNext { a, b -> kotlin.math.abs(b - a) }
            .average().toLong()
}

data class TransportQuality(
    val protocol: AetherProtocol,
    val bestEndpoint: String?,
    val bestRttMs: Double?,
    val candidateCount: Int,
    val portsAnswered: List<Int>,
    val scanMs: Long,
    val error: String?,
    val score: Int,
)

data class QualityReport(
    val dns: QualitySample,
    val tcp: QualitySample,
    val udp: QualitySample,
    val transports: List<TransportQuality>,
    val gradeFa: String,
    val gradeEn: String,
    val score: Int,
    val recommended: TransportQuality?,
    val summaryFa: String,
    val summaryEn: String,
)

object QualityScoring {
    /** 0..100 overall from measured ping/jitter/loss/DNS/UDP and
     *  how many transports actually answered a real handshake. */
    fun overallScore(
        dns: QualitySample,
        tcp: QualitySample,
        udp: QualitySample,
        transports: List<TransportQuality>,
    ): Int {
        var score = 0
        val ping = tcp.medianMs
        score += when {
            ping == null -> 0
            ping <= 40 -> 30
            ping <= 80 -> 26
            ping <= 130 -> 21
            ping <= 200 -> 15
            ping <= 350 -> 9
            else -> 4
        }
        score += when {
            tcp.jitterMs <= 5 -> 15
            tcp.jitterMs <= 15 -> 12
            tcp.jitterMs <= 30 -> 8
            tcp.jitterMs <= 60 -> 4
            else -> 1
        }
        score += ((100 - tcp.lossPercent) * 20 / 100)
        score += ((100 - udp.lossPercent) * 15 / 100)
        val dnsMs = dns.medianMs
        score += when {
            dnsMs == null -> 0
            dnsMs <= 60 -> 10
            dnsMs <= 150 -> 8
            dnsMs <= 300 -> 5
            else -> 2
        }
        val answered = transports.count { it.bestEndpoint != null }
        score += answered * 2 // up to 10 for all five transports
        return score.coerceIn(0, 100)
    }

    fun grade(score: Int): Pair<String, String> = when {
        score >= 85 -> "عالی" to "Excellent"
        score >= 70 -> "خوب" to "Good"
        score >= 50 -> "متوسط" to "Fair"
        score >= 30 -> "ضعیف" to "Weak"
        else -> "خیلی ضعیف / فیلتر سنگین" to "Very weak / heavily filtered"
    }

    /** Per-transport score: a real handshake answer dominates,
     *  then RTT, then candidate/port diversity. TCP carriers get
     *  a small reliability bonus on filtered networks (UDP is
     *  what such networks cut first) -- measured RTT still wins
     *  when it is clearly better. */
    fun transportScore(
        protocol: AetherProtocol,
        bestRttMs: Double?,
        candidateCount: Int,
        portsAnswered: List<Int>,
    ): Int {
        if (bestRttMs == null) return 0
        var score = 50
        score += when {
            bestRttMs <= 60 -> 30
            bestRttMs <= 120 -> 25
            bestRttMs <= 200 -> 19
            bestRttMs <= 350 -> 13
            bestRttMs <= 600 -> 7
            else -> 3
        }
        score += minOf(candidateCount, 5)
        score += minOf(portsAnswered.size, 4)
        score += when (protocol) {
            AetherProtocol.MASQUE_H2 -> 6
            AetherProtocol.GOOL, AetherProtocol.MIM -> 3
            AetherProtocol.MASQUE_H3 -> 2
            AetherProtocol.WIREGUARD -> 0
        }
        return score
    }
}

class QualityChecker(
    private val context: Context,
    private val onProgress: (String) -> Unit = {},
) {
    @Volatile private var cancelled = false
    @Volatile private var activeScanner: EndpointScanner? = null

    fun cancel() {
        cancelled = true
        activeScanner?.cancel()
    }

    fun run(): QualityReport {
        cancelled = false
        onProgress("dns")
        val dns = measureDns()
        if (cancelled) throw AetherCancelled()
        onProgress("tcp")
        val tcp = measureTcp()
        if (cancelled) throw AetherCancelled()
        onProgress("udp")
        val udp = measureUdpDns()
        val transports = mutableListOf<TransportQuality>()
        for (protocol in AetherProtocol.entries) {
            if (cancelled) throw AetherCancelled()
            onProgress("transport:${protocol.key}")
            transports += scanTransport(protocol)
        }
        val score = QualityScoring.overallScore(dns, tcp, udp, transports)
        val (gradeFa, gradeEn) = QualityScoring.grade(score)
        val recommended = transports
            .filter { it.bestEndpoint != null }
            .maxByOrNull { it.score }
        val summaryFa = buildSummaryFa(dns, tcp, udp, transports, recommended)
        val summaryEn = buildSummaryEn(dns, tcp, udp, transports, recommended)
        return QualityReport(
            dns, tcp, udp, transports, gradeFa, gradeEn, score,
            recommended, summaryFa, summaryEn,
        )
    }

    private fun scanTransport(protocol: AetherProtocol): TransportQuality {
        val started = System.currentTimeMillis()
        val scanner = EndpointScanner(context)
        activeScanner = scanner
        return try {
            val results = scanner.scan(
                protocol, AetherScanMode.TURBO, timeoutMs = 60_000,
            )
            val best = results.firstOrNull { it.best } ?: results.firstOrNull()
            val ports = results.mapNotNull {
                parseConnectAuthority(it.endpoint)?.second
            }.distinct().sorted()
            TransportQuality(
                protocol = protocol,
                bestEndpoint = best?.endpoint,
                bestRttMs = best?.rttMs,
                candidateCount = results.size,
                portsAnswered = ports,
                scanMs = System.currentTimeMillis() - started,
                error = if (best == null) "no endpoint answered" else null,
                score = QualityScoring.transportScore(
                    protocol, best?.rttMs, results.size, ports,
                ),
            )
        } catch (e: AetherCancelled) {
            throw e
        } catch (e: Exception) {
            TransportQuality(
                protocol, null, null, 0, emptyList(),
                System.currentTimeMillis() - started,
                "${e.javaClass.simpleName}: ${Redact.text(e.message ?: "")}",
                0,
            )
        } finally {
            if (activeScanner === scanner) activeScanner = null
        }
    }

    private fun measureDns(): QualitySample {
        val hosts = listOf(
            "www.cloudflare.com", "www.google.com", "windscribe.com",
            "one.one.one.one", "api.ipify.org",
        )
        val samples = mutableListOf<Long>()
        for (host in hosts) {
            if (cancelled) break
            val started = System.nanoTime()
            val ok = runCatching {
                InetAddress.getAllByName(host).isNotEmpty()
            }.getOrDefault(false)
            if (ok) samples += (System.nanoTime() - started) / 1_000_000
        }
        return QualitySample("dns", samples, hosts.size)
    }

    private fun measureTcp(): QualitySample {
        val targets = listOf(
            "1.1.1.1" to 443, "8.8.8.8" to 443,
            "162.159.198.2" to 443, "1.0.0.1" to 443,
        )
        val samples = mutableListOf<Long>()
        var attempts = 0
        repeat(3) {
            for ((host, port) in targets) {
                if (cancelled) break
                attempts++
                val started = System.nanoTime()
                val ok = runCatching {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(host, port), 4_000)
                    }
                    true
                }.getOrDefault(false)
                if (ok) samples += (System.nanoTime() - started) / 1_000_000
            }
        }
        return QualitySample("tcp", samples, attempts)
    }

    private fun measureUdpDns(): QualitySample {
        val servers = listOf("1.1.1.1", "8.8.8.8")
        val samples = mutableListOf<Long>()
        var attempts = 0
        repeat(4) {
            for (server in servers) {
                if (cancelled) break
                attempts++
                val started = System.nanoTime()
                if (udpDnsQuery(server)) {
                    samples += (System.nanoTime() - started) / 1_000_000
                }
            }
        }
        return QualitySample("udp", samples, attempts)
    }

    private fun udpDnsQuery(server: String): Boolean = runCatching {
        val txid = (System.nanoTime() and 0xFFFF).toInt()
        val query = mutableListOf<Byte>()
        query += (txid shr 8).toByte(); query += txid.toByte()
        query += 0x01; query += 0x00
        query += 0x00; query += 0x01
        query += 0x00; query += 0x00
        query += 0x00; query += 0x00
        query += 0x00; query += 0x00
        for (label in listOf("example", "com")) {
            query += label.length.toByte()
            label.forEach { query += it.code.toByte() }
        }
        query += 0x00
        query += 0x00; query += 0x01
        query += 0x00; query += 0x01
        DatagramSocket().use { socket ->
            socket.soTimeout = 3_000
            val bytes = query.toByteArray()
            socket.send(
                DatagramPacket(
                    bytes, bytes.size, InetAddress.getByName(server), 53,
                )
            )
            val buffer = ByteArray(2048)
            val reply = DatagramPacket(buffer, buffer.size)
            socket.receive(reply)
            val data = reply.data
            val replyTxid = ((data[0].toInt() and 0xFF) shl 8) or
                (data[1].toInt() and 0xFF)
            replyTxid == txid
        }
    }.getOrDefault(false)

    private fun buildSummaryFa(
        dns: QualitySample, tcp: QualitySample, udp: QualitySample,
        transports: List<TransportQuality>,
        recommended: TransportQuality?,
    ): String {
        val answered = transports.filter { it.bestEndpoint != null }
        val parts = mutableListOf<String>()
        parts += "پینگ TCP ${tcp.medianMs?.toString() ?: "—"}ms، " +
            "جیتر ${tcp.jitterMs}ms، از دست رفتن TCP ${tcp.lossPercent}٪، " +
            "UDP ${udp.lossPercent}٪، DNS ${dns.medianMs?.toString() ?: "—"}ms"
        parts += if (answered.isEmpty()) {
            "هیچ ترنسپورتی جواب نداد؛ شبکه خیلی سنگین فیلتر می‌کند. " +
                "ترکیب معکوس Aether→Windscribe یا تب Windscribe را امتحان کن."
        } else {
            "${answered.size} از ۵ ترنسپورت جواب دادند: " +
                answered.joinToString("، ") {
                    "${protocolLabel(it.protocol, "fa")} " +
                        "(${it.bestRttMs?.toInt()}ms، پورت ${it.portsAnswered.joinToString("/")})"
                }
        }
        if (udp.lossPercent >= 50 && tcp.lossPercent < 50) {
            parts += "UDP روی این شبکه ضعیف/بسته است؛ ترنسپورت‌های TCP " +
                "(MASQUE HTTP/2) مطمئن‌ترند و تماس/بازی ممکن است سخت شود."
        }
        if (recommended != null) {
            parts += "بهترین اتصال روی اینترنت تو: " +
                "${protocolLabel(recommended.protocol, "fa")} با اندپوینت " +
                "${recommended.bestEndpoint} (${recommended.bestRttMs?.toInt()}ms). " +
                "با دکمه «اعمال پیشنهاد» همین انتخاب می‌شود."
        }
        return parts.joinToString(" ")
    }

    private fun buildSummaryEn(
        dns: QualitySample, tcp: QualitySample, udp: QualitySample,
        transports: List<TransportQuality>,
        recommended: TransportQuality?,
    ): String {
        val answered = transports.filter { it.bestEndpoint != null }
        val parts = mutableListOf<String>()
        parts += "TCP ping ${tcp.medianMs?.toString() ?: "—"}ms, " +
            "jitter ${tcp.jitterMs}ms, TCP loss ${tcp.lossPercent}%, " +
            "UDP loss ${udp.lossPercent}%, DNS ${dns.medianMs?.toString() ?: "—"}ms."
        parts += if (answered.isEmpty()) {
            "No transport answered; this network filters heavily. " +
                "Try the reverse Aether→Windscribe combination or the Windscribe tab."
        } else {
            "${answered.size}/5 transports answered: " +
                answered.joinToString(", ") {
                    "${protocolLabel(it.protocol, "en")} " +
                        "(${it.bestRttMs?.toInt()}ms, ports ${it.portsAnswered.joinToString("/")})"
                } + "."
        }
        if (recommended != null) {
            parts += "Best connection on your internet: " +
                "${protocolLabel(recommended.protocol, "en")} via " +
                "${recommended.bestEndpoint} (${recommended.bestRttMs?.toInt()}ms)."
        }
        return parts.joinToString(" ")
    }
}
