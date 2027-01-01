package app.windbro

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * HTTPS through the local Aether SOCKS5 (beta.18 reverse-chain fix).
 *
 * The reverse combination promises "Aether first, then Windscribe
 * on top", but beta.17 fetched the Windscribe proxy credentials
 * and resolved the Windscribe hostname on the RAW network before
 * Aether even started: on a filtered network that first raw
 * request could hang or fail, so the Aether leg never came up at
 * all ("even Aether itself does not connect"). Everything the
 * Windscribe leg needs before sing-box starts -- credentials and
 * hostname resolution -- now goes THROUGH the already-connected
 * Aether SOCKS5, with the destination given as a domain name so
 * DNS is resolved remotely by WARP, never by the local resolver.
 */
object SocksHttp {

    data class Response(val status: Int, val body: String)

    /** SOCKS5 CONNECT through the local Aether process to
     *  [destHost]:[destPort]. The destination is always sent as a
     *  domain name (address type 0x03), so a hostname is resolved
     *  on the far side of the tunnel (remote DNS); an IP literal
     *  is passed through unchanged. Returns the connected socket. */
    fun socksConnect(
        socksPort: Int,
        destHost: String,
        destPort: Int,
        timeoutMs: Int,
        socketRegistry: MutableSet<Socket>? = null,
        opened: MutableList<Socket>? = null,
    ): Socket {
        val socket = Socket()
        socketRegistry?.add(socket)
        opened?.add(socket)
        try {
            socket.connect(InetSocketAddress("127.0.0.1", socksPort), timeoutMs)
            socket.soTimeout = timeoutMs
            val out = socket.getOutputStream()
            val input = socket.getInputStream()
            out.write(byteArrayOf(0x05, 0x01, 0x00))
            out.flush()
            val greeting = ByteArray(2)
            var read = 0
            while (read < 2) {
                val n = input.read(greeting, read, 2 - read)
                check(n > 0) { "socks greeting closed" }
                read += n
            }
            check(greeting[0].toInt() == 0x05 && greeting[1].toInt() == 0x00) {
                "socks greeting refused"
            }
            val hostBytes = destHost.toByteArray(Charsets.US_ASCII)
            require(hostBytes.size in 1..255) { "socks destination too long" }
            out.write(
                byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()) +
                    hostBytes +
                    byteArrayOf((destPort shr 8).toByte(), destPort.toByte())
            )
            out.flush()
            val head = ByteArray(4)
            read = 0
            while (read < 4) {
                val n = input.read(head, read, 4 - read)
                check(n > 0) { "socks CONNECT closed" }
                read += n
            }
            check(head[0].toInt() == 0x05 && head[1].toInt() == 0x00) {
                "socks CONNECT refused code=${head[1].toInt() and 0xFF}"
            }
            val addrLen = when (head[3].toInt() and 0xFF) {
                0x01 -> 4
                0x04 -> 16
                0x03 -> input.read().also { check(it >= 0) { "socks addr closed" } }
                else -> error("socks CONNECT bad address type")
            }
            var remaining = addrLen + 2
            val skip = ByteArray(remaining)
            read = 0
            while (read < remaining) {
                val n = input.read(skip, read, remaining - read)
                check(n > 0) { "socks CONNECT addr closed" }
                read += n
            }
            return socket
        } catch (e: Exception) {
            socketRegistry?.remove(socket)
            runCatching { socket.close() }
            throw e
        }
    }

    /** One HTTPS GET to [host] (443) through the Aether SOCKS5,
     *  with platform TLS + hostname verification. [path] includes
     *  any query string. Response body is size-capped. */
    fun httpsGet(
        socksPort: Int,
        host: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 15_000,
        socketRegistry: MutableSet<Socket>? = null,
    ): Response {
        val opened = mutableListOf<Socket>()
        try {
            val raw = socksConnect(
                socksPort, host, 443, timeoutMs, socketRegistry, opened,
            )
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(raw, host, 443, true) as SSLSocket
            opened += ssl
            socketRegistry?.add(ssl)
            ssl.soTimeout = timeoutMs
            ssl.sslParameters = ssl.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
            }
            ssl.startHandshake()
            val request = StringBuilder()
            request.append("GET $path HTTP/1.1\r\n")
            request.append("Host: $host\r\n")
            for ((name, value) in headers) {
                require(name.none { it == '\r' || it == '\n' || it == ':' }) {
                    "bad header name"
                }
                require(value.none { it == '\r' || it == '\n' }) {
                    "bad header value"
                }
                request.append("$name: $value\r\n")
            }
            request.append("Connection: close\r\n\r\n")
            ssl.outputStream.write(request.toString().toByteArray(Charsets.US_ASCII))
            ssl.outputStream.flush()
            val rawResponse = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val n = ssl.inputStream.read(buffer)
                if (n < 0) break
                if (rawResponse.size() + n > MAX_RESPONSE_BYTES) {
                    throw IllegalStateException("response is too large")
                }
                rawResponse.write(buffer, 0, n)
            }
            return parseHttpResponse(rawResponse.toByteArray())
                ?: throw IllegalStateException("bad HTTP response from $host")
        } finally {
            opened.forEach { socket ->
                socketRegistry?.remove(socket)
                runCatching { socket.close() }
            }
        }
    }

    const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024 + 64 * 1024

    /** Parses a complete HTTP/1.1 response (status line, headers,
     *  Content-Length or chunked body). Pure and unit-tested. */
    internal fun parseHttpResponse(raw: ByteArray): Response? {
        val headerEnd = indexOfHeaderEnd(raw)
        if (headerEnd < 0) return null
        val headerText = String(raw, 0, headerEnd, Charsets.US_ASCII)
        val lines = headerText.split("\r\n")
        val status = lines.firstOrNull()
            ?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: return null
        val headers = lines.drop(1).mapNotNull { line ->
            val idx = line.indexOf(':')
            if (idx <= 0) null
            else line.substring(0, idx).trim().lowercase() to
                line.substring(idx + 1).trim()
        }.toMap()
        val bodyBytes = raw.copyOfRange(headerEnd + 4, raw.size)
        val decoded = when {
            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true ->
                decodeChunked(bodyBytes) ?: return null
            headers["content-length"] != null -> {
                val length = headers["content-length"]?.toIntOrNull() ?: return null
                if (length < 0 || length > bodyBytes.size) return null
                bodyBytes.copyOfRange(0, length)
            }
            else -> bodyBytes
        }
        return Response(status, String(decoded, Charsets.UTF_8))
    }

    private fun indexOfHeaderEnd(raw: ByteArray): Int {
        for (i in 0 until raw.size - 3) {
            if (raw[i] == '\r'.code.toByte() && raw[i + 1] == '\n'.code.toByte() &&
                raw[i + 2] == '\r'.code.toByte() && raw[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    internal fun decodeChunked(bytes: ByteArray): ByteArray? {
        val out = ByteArrayOutputStream()
        var pos = 0
        while (true) {
            val lineEnd = indexOfCrlf(bytes, pos)
            if (lineEnd < 0) return null
            val sizeText = String(bytes, pos, lineEnd - pos, Charsets.US_ASCII)
                .substringBefore(';').trim()
            val size = sizeText.toIntOrNull(16) ?: return null
            if (size < 0) return null
            pos = lineEnd + 2
            if (size == 0) return out.toByteArray()
            if (pos + size + 2 > bytes.size) return null
            out.write(bytes, pos, size)
            pos += size
            if (bytes[pos] != '\r'.code.toByte() ||
                bytes[pos + 1] != '\n'.code.toByte()
            ) {
                return null
            }
            pos += 2
        }
    }

    private fun indexOfCrlf(bytes: ByteArray, from: Int): Int {
        for (i in from until bytes.size - 1) {
            if (bytes[i] == '\r'.code.toByte() && bytes[i + 1] == '\n'.code.toByte()) {
                return i
            }
        }
        return -1
    }

    /** DNS-over-HTTPS A lookup through the Aether SOCKS5, so the
     *  Windscribe hostname is resolved by Cloudflare from inside
     *  WARP -- never by the local (possibly filtered/poisoned)
     *  resolver. Returns the first IPv4 answer, or null. */
    fun dohResolveIpv4(
        socksPort: Int,
        hostname: String,
        socketRegistry: MutableSet<Socket>? = null,
    ): String? {
        val valid = Validation.validateProxyHostname(hostname) ?: return null
        val response = httpsGet(
            socksPort = socksPort,
            host = "cloudflare-dns.com",
            path = "/dns-query?name=$valid&type=A",
            headers = mapOf(
                "Accept" to "application/dns-json",
                "User-Agent" to "Badban/2.0",
            ),
            timeoutMs = 12_000,
            socketRegistry = socketRegistry,
        )
        if (response.status != 200) return null
        return parseDohAnswers(response.body).firstOrNull()
    }

    /** Parses a dns-json response: A records (type 1) with a
     *  valid IPv4 address, in answer order. Pure and unit-tested. */
    internal fun parseDohAnswers(body: String): List<String> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val answers = root.optJSONArray("Answer") ?: return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until answers.length()) {
            val answer = answers.optJSONObject(i) ?: continue
            if (answer.optInt("type", -1) != 1) continue
            val data = answer.optString("data", "").trim()
            if (SingBoxConfig.isIpv4(data) && data !in result) result += data
        }
        return result
    }
}
