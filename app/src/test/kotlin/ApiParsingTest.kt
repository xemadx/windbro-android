package app.windbro

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ApiParsingTest {
    @Test fun serverListDropsHostileHosts() {
        val data = JSONArray("""[{
            "name": "Netherlands", "country_code": "NL", "premium_only": 0,
            "groups": [{
                "id": 1, "city": "Amsterdam", "nick": "Canal", "pro": 0,
                "hosts": [
                    {"hostname": "ams-001.windscribe.com", "weight": 10},
                    {"hostname": "evil.example.com", "weight": 99},
                    {"hostname": "ams-002.windscribe.com", "weight": 5}
                ]
            }]
        }]""")
        val list = ApiParsing.parseServerList(data)
        assertEquals(1, list.size)
        assertEquals(2, list[0].hosts.size)
        assertEquals("ams-001.windscribe.com", list[0].hosts[0].hostname)
    }

    @Test fun serverListCapsAndSorts() {
        val hosts = (1..10).joinToString(",") {
            """{"hostname": "ams-%03d.windscribe.com", "weight": $it}""".format(it)
        }
        val data = JSONArray("""[{
            "name": "Netherlands", "country_code": "NL",
            "groups": [{"id": 1, "city": "Amsterdam", "nick": "Canal", "pro": 1,
                        "hosts": [$hosts]}]
        }]""")
        val list = ApiParsing.parseServerList(data)
        assertEquals(4, list[0].hosts.size)
        assertTrue(list[0].proOnly)
        assertEquals("ams-010.windscribe.com", list[0].hosts[0].hostname)
    }

    @Test fun serverListLoadPercent() {
        // Group "health" wins (official app load %).
        val grouped = JSONArray("""[{
            "name": "Netherlands", "country_code": "NL",
            "groups": [{"id": 1, "city": "Amsterdam", "nick": "Canal",
                        "pro": 0, "health": 23,
                        "hosts": [{"hostname": "ams-001.windscribe.com",
                                   "weight": 10, "health": 90}]}]
        }]""")
        assertEquals(23, ApiParsing.parseServerList(grouped)[0].loadPercent)
        // Host health mean when the group has none.
        val hosted = JSONArray("""[{
            "name": "Germany", "country_code": "DE",
            "groups": [{"id": 2, "city": "Frankfurt", "nick": "Castle",
                        "pro": 0,
                        "hosts": [
                          {"hostname": "fra-001.windscribe.com",
                           "weight": 10, "health": 40},
                          {"hostname": "fra-002.windscribe.com",
                           "weight": 5, "health": 60}]}]
        }]""")
        assertEquals(50, ApiParsing.parseServerList(hosted)[0].loadPercent)
        // No load data anywhere: null, never fabricated.
        val none = JSONArray("""[{
            "name": "France", "country_code": "FR",
            "groups": [{"id": 3, "city": "Paris", "nick": "Seine",
                        "pro": 0,
                        "hosts": [{"hostname": "par-001.windscribe.com",
                                   "weight": 10}]}]
        }]""")
        assertEquals(null, ApiParsing.parseServerList(none)[0].loadPercent)
        // Out-of-range values are dropped, not clamped into lies.
        val bogus = JSONArray("""[{
            "name": "Spain", "country_code": "ES",
            "groups": [{"id": 4, "city": "Madrid", "nick": "Sol",
                        "pro": 0, "health": 900,
                        "hosts": [{"hostname": "mad-001.windscribe.com",
                                   "weight": 10}]}]
        }]""")
        assertEquals(null, ApiParsing.parseServerList(bogus)[0].loadPercent)
    }

    @Test fun credentialsMustBeBase64() {
        val good = JSONObject()
            .put("username", Base64.getEncoder().encodeToString("user".toByteArray()))
            .put("password", Base64.getEncoder().encodeToString("pass".toByteArray()))
        val creds = ApiParsing.parseCredentials(good)
        assertEquals("user", creds.username)
        val bad = JSONObject().put("username", "!!!").put("password", "!!!")
        assertThrows(ApiException::class.java) { ApiParsing.parseCredentials(bad) }
    }

    @Test fun sessionParsing() {
        val data = JSONObject("""{
            "session_auth_hash": "abc123", "username": "emad", "is_premium": 1,
            "loc_hash": "loc42", "traffic_used": 10, "traffic_max": -1,
            "alc": ["a", "b"]
        }""")
        val session = ApiParsing.parseSession(data, "")
        assertEquals("abc123", session.authHash)
        assertTrue(session.isPremium)
        assertEquals(listOf("a", "b"), session.alc)
        val hostile = JSONObject("""{"session_auth_hash": "a b; DROP"}""")
        assertThrows(ApiException::class.java) { ApiParsing.parseSession(hostile, "") }
    }

    @Test fun sessionHashWithRealWorldCharacters() {
        // Regression (beta.3 on a real phone): captcha solved correctly,
        // server accepted the login, but our own token allowlist
        // [A-Za-z0-9-_.=] rejected the genuine session hash and the app
        // showed "session hash invalid". Real hashes may contain
        // base64/other visible-ASCII characters and exceed 512 chars.
        val hash = "16816824-1-1549308123-AbC+/xYz==:q%7E" + "aB3+/=".repeat(120)
        val data = JSONObject()
            .put("session_auth_hash", hash)
            .put("username", "emad")
            .put("is_premium", 0)
            .put("loc_hash", "loc+/hash=:42")
            .put("alc", JSONArray(listOf("alc+/1", "alc:2")))
        val session = ApiParsing.parseSession(data, "")
        assertEquals(hash, session.authHash)
        assertEquals("loc+/hash=:42", session.locHash)
        assertEquals(listOf("alc+/1", "alc:2"), session.alc)
        // Header-unsafe values are still refused.
        for (bad in listOf("a b", "a\r\nInjected: x", "a\tb", "هش")) {
            assertThrows(ApiException::class.java) {
                ApiParsing.parseSession(JSONObject().put("session_auth_hash", bad), "")
            }
        }
    }

    @Test fun signingIsStable() {
        assertEquals(32, WindscribeApi.clientAuthHash(0).length)
        assertEquals(64, WindscribeApi.secureTokenSignature("token").length)
        assertTrue(WindscribeApi.signedPath("Session", 42, false).contains("client_auth_hash="))
        assertTrue(!WindscribeApi.signedPath("Session", 42, true).contains("client_auth_hash="))
    }
}
