package app.windbro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ValidationTest {
    @Test fun allowlistedProxyHostsPass() {
        for (host in listOf(
            "ams-001.windscribe.com", "x.totallyacdn.com", "a.b.whiskergalaxy.com",
            "node.deepstateplatypus.com", "cdn.staticnetcontent.com",
            "AMS-001.Windscribe.COM",
        )) {
            assertNotNull(host, Validation.validateProxyHostname(host))
        }
        assertEquals("ams-001.windscribe.com",
            Validation.validateProxyHostname("AMS-001.Windscribe.COM"))
    }

    @Test fun hostileProxyHostsRejected() {
        for (host in listOf(
            "evil.com", "windscribe.com.evil.com", "evilwindscribe.com",
            "windscribe.com@evil.com", "https://ams.windscribe.com",
            "ams.windscribe.com:443", "ams.windscribe.com/path",
            "-bad.windscribe.com", "bad-.windscribe.com", "a..windscribe.com",
            ".windscribe.com", "windscribe.com.", "", "localhost", "127.0.0.1",
        )) {
            assertNull(host, Validation.validateProxyHostname(host))
        }
    }

    @Test fun apiDomainsHardcoded() {
        assertNotNull(Validation.validateApiDomain("windscribe.com"))
        assertNotNull(Validation.validateApiDomain("totallyacdn.com"))
        assertNull(Validation.validateApiDomain("evil.com"))
        assertNull(Validation.validateApiDomain("api.windscribe.com"))
    }

    @Test fun captchaBounds() {
        assertTrue(Validation.Captcha.validateSolution(0, listOf(0), listOf(80)))
        assertTrue(Validation.Captcha.validateSolution(221, listOf(221), listOf(80)))
        // Solution is bitmap pixels: 300 is valid (hole at x=300 on a
        // 442-wide bitmap); trailX stays in 221 scene units.
        assertTrue(Validation.Captcha.validateSolution(300, listOf(150), listOf(70)))
        assertFalse(Validation.Captcha.validateSolution(4097, listOf(0), listOf(80)))
        assertFalse(Validation.Captcha.validateSolution(-1, listOf(0), listOf(80)))
        assertFalse(Validation.Captcha.validateSolution(
            10, List(51) { it }, List(51) { 80 }))
        assertFalse(Validation.Captcha.validateSolution(10, listOf(0, 300), listOf(80, 80)))
        assertFalse(Validation.Captcha.validateSolution(10, listOf(0), listOf(80, 90)))
    }

    @Test fun captchaImages() {
        val png = Base64.getEncoder().encodeToString(
            byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1, 2)
        )
        assertNotNull(Validation.Captcha.decodeImageB64(png))
        val gif = Base64.getEncoder().encodeToString("GIF89a123".toByteArray())
        assertNull(Validation.Captcha.decodeImageB64(gif))
        assertNull(Validation.Captcha.decodeImageB64("!!!not-base64!!!"))
        assertNull(Validation.Captcha.decodeImageB64("A".repeat(700_001)))
        assertNull(Validation.Captcha.decodeImageB64(""))
    }

    @Test fun tokensAndDisplay() {
        assertNotNull(Validation.validateToken("abc-DEF_123.=", 512))
        // Real session hashes: base64/visible-ASCII chars are fine.
        assertNotNull(Validation.validateToken("AbC+/xYz==:q%7E~", 4096))
        assertNotNull(Validation.validateToken("a".repeat(600), 4096))
        assertNull(Validation.validateToken("a b", 512))
        assertNull(Validation.validateToken("a\r\nb", 512))
        assertNull(Validation.validateToken("a\u007Fb", 512))
        assertNull(Validation.validateToken("", 512))
        assertEquals("NL", Validation.cleanCountryCode("nl"))
        assertEquals("", Validation.cleanCountryCode("NLD"))
        assertEquals("abc", Validation.cleanDisplay("a\u0001bc", 80))
    }
}
