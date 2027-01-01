package app.windbro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** beta.18 reverse-chain helpers: HTTP response parsing for the
 *  credential fetch through Aether, and DoH answer parsing for
 *  resolving the Windscribe hostname inside WARP. */
class SocksHttpTest {

    @Test fun parseContentLengthResponse() {
        val raw = (
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: 7\r\nConnection: close\r\n\r\n{\"a\":1}"
            ).toByteArray(Charsets.US_ASCII)
        val response = SocksHttp.parseHttpResponse(raw)
        assertEquals(200, response?.status)
        assertEquals("{\"a\":1}", response?.body)
    }

    @Test fun parseChunkedResponse() {
        val raw = (
            "HTTP/1.1 401 Unauthorized\r\nTransfer-Encoding: chunked\r\n\r\n" +
                "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val response = SocksHttp.parseHttpResponse(raw)
        assertEquals(401, response?.status)
        assertEquals("hello world", response?.body)
    }

    @Test fun parseRejectsGarbage() {
        assertNull(SocksHttp.parseHttpResponse("nope".toByteArray()))
        assertNull(
            SocksHttp.parseHttpResponse(
                "HTTP/1.1 200 OK\r\nContent-Length: 99\r\n\r\nshort"
                    .toByteArray(Charsets.US_ASCII)
            )
        )
        assertNull(
            SocksHttp.parseHttpResponse(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\nx\r\n"
                    .toByteArray(Charsets.US_ASCII)
            )
        )
    }

    @Test fun parseDohAnswersOnlyValidIpv4() {
        val body = """
            {"Status":0,"Answer":[
              {"name":"ams-001.windscribe.com","type":5,"data":"ams.example.net."},
              {"name":"ams.example.net","type":1,"data":"185.199.108.1"},
              {"name":"ams.example.net","type":1,"data":"999.1.1.1"},
              {"name":"ams.example.net","type":28,"data":"::1"},
              {"name":"ams.example.net","type":1,"data":"185.199.108.2"}
            ]}
        """.trimIndent()
        assertEquals(
            listOf("185.199.108.1", "185.199.108.2"),
            SocksHttp.parseDohAnswers(body),
        )
        assertTrue(SocksHttp.parseDohAnswers("not json").isEmpty())
        assertTrue(SocksHttp.parseDohAnswers("{\"Status\":3}").isEmpty())
    }

    @Test fun smartLadderRotatesAutoScanEndpoints() {
        val scan = listOf(
            "162.159.198.2:500", "162.159.192.1:443", "188.114.96.1:443",
        )
        val mim = AetherPolicy.buildSmartAttempts(
            AetherProtocol.MIM, scan[0], scanEndpoints = scan,
        )
        // beta.19: best endpoint first (proven default combo),
        // then the SAME best endpoint with gfw+fragment (the
        // scanned gateway gets a full chance before rotation --
        // the MASQUE HTTP/2 fix), then rotation per step.
        assertEquals(scan[0], mim[0].endpoint)
        assertEquals(null, mim[0].noize)
        assertEquals(scan[0], mim[1].endpoint)
        assertEquals("gfw", mim[1].noize)
        assertEquals(true, mim[1].fragment)
        assertEquals(scan[1], mim[2].endpoint)
        assertEquals(scan[2], mim[3].endpoint)
        assertTrue(mim.map { it.endpoint }.distinct().size == 3)
        // No scan list (manual pin): every attempt stays pinned.
        val manual = AetherPolicy.buildSmartAttempts(
            AetherProtocol.MIM, "162.159.198.2:443",
        )
        assertTrue(manual.all { it.endpoint == "162.159.198.2:443" })
        // Invalid scan entries are dropped, never handed to core.
        val filtered = AetherPolicy.buildSmartAttempts(
            AetherProtocol.MASQUE_H3, scan[0],
            scanEndpoints = listOf("garbage", scan[1]),
        )
        // Garbage dropped; first valid scanned endpoint first.
        assertEquals(scan[1], filtered[0].endpoint)
        assertTrue(filtered.none { it.endpoint == "garbage" })
    }
}
