package app.windbro

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import java.io.ByteArrayOutputStream

/** Data layer boundary. The real implementation talks to the Windscribe
 *  API; the fake one is deterministic and offline for tests/previews.
 *  Passwords and 2FA codes pass through and are never stored. */
interface WindBroRepository {
    suspend fun requestAuthToken(username: String, password: String): AuthToken
    suspend fun createSession(
        username: String, password: String, secureToken: String?,
        captchaSolution: Int?, trailX: List<Int>?, trailY: List<Int>?,
        twoFactor: String?,
    ): SessionInfo
    suspend fun getSession(authHash: String): SessionInfo
    suspend fun deleteSession(authHash: String)
    suspend fun getCredentials(authHash: String): ProxyCreds
    suspend fun getServerList(session: SessionInfo): List<DataCenter>
}

class RealRepository(private val api: WindscribeApi = WindscribeApi()) : WindBroRepository {
    override suspend fun requestAuthToken(username: String, password: String) =
        api.requestAuthToken(username, password)
    override suspend fun createSession(
        username: String, password: String, secureToken: String?,
        captchaSolution: Int?, trailX: List<Int>?, trailY: List<Int>?, twoFactor: String?,
    ) = api.createSession(username, password, secureToken, captchaSolution, trailX, trailY, twoFactor)
    override suspend fun getSession(authHash: String) = api.getSession(authHash)
    override suspend fun deleteSession(authHash: String) = api.deleteSession(authHash)
    override suspend fun getCredentials(authHash: String) = api.getCredentials(authHash)
    override suspend fun getServerList(session: SessionInfo) = api.getServerList(session)
}

/** Offline fake. Username "captcha" triggers a mock slider captcha so the
 *  captcha flow can be exercised in instrumented tests. */
class FakeRepository : WindBroRepository {
    override suspend fun requestAuthToken(username: String, password: String): AuthToken {
        if (username.isBlank() || password.isBlank()) {
            throw ApiException.Api("401", "invalid credentials")
        }
        return if (username == "captcha") {
            AuthToken(token = "faketoken", captcha = mockCaptcha())
        } else {
            AuthToken(token = "faketoken", captcha = null)
        }
    }

    override suspend fun createSession(
        username: String, password: String, secureToken: String?,
        captchaSolution: Int?, trailX: List<Int>?, trailY: List<Int>?, twoFactor: String?,
    ): SessionInfo {
        if (username == "captcha" && captchaSolution == null) {
            throw ApiException.Api("captcha", "captcha required")
        }
        return SessionInfo(
            authHash = "fakehash123", username = username, isPremium = true,
            locHash = "fakeloc", trafficUsed = 1_000_000, trafficMax = -1, alc = emptyList(),
        )
    }

    override suspend fun getSession(authHash: String): SessionInfo = SessionInfo(
        authHash = authHash, username = "demo", isPremium = true,
        locHash = "fakeloc", trafficUsed = 1_000_000, trafficMax = -1, alc = emptyList(),
    )

    override suspend fun deleteSession(authHash: String) {}

    override suspend fun getCredentials(authHash: String): ProxyCreds =
        ProxyCreds("fakeuser", "fakepass")

    override suspend fun getServerList(session: SessionInfo): List<DataCenter> = SAMPLE

    companion object {
        val SAMPLE: List<DataCenter> = listOf(
            center("NL", "Netherlands", "Amsterdam", "Canal", false, "ams-001.windscribe.com"),
            center("DE", "Germany", "Frankfurt", "Castle", false, "fra-001.windscribe.com"),
            center("GB", "United Kingdom", "London", "Crumpets", false, "lon-001.windscribe.com"),
            center("US", "United States", "New York", "Empire", false, "nyc-001.windscribe.com"),
            center("US", "United States", "Los Angeles", "Pacific", true, "lax-001.windscribe.com"),
            center("CH", "Switzerland", "Zurich", "Alpine", true, "zrh-001.windscribe.com"),
            center("JP", "Japan", "Tokyo", "Sakura", true, "tok-001.windscribe.com"),
            center("CA", "Canada", "Toronto", "Maple", false, "tor-001.windscribe.com"),
            center("FR", "France", "Paris", "Seine", false, "par-001.windscribe.com"),
            center("SE", "Sweden", "Stockholm", "Fika", false, "sto-001.windscribe.com"),
        )

        private fun center(
            code: String, country: String, city: String, nick: String,
            pro: Boolean, host: String,
        ) = DataCenter(
            id = host.hashCode().toLong(), countryCode = code, countryName = country,
            city = city, nick = nick, proOnly = pro,
            hosts = listOf(ProxyHost(host, 10), ProxyHost(host.replace("001", "002"), 5)),
        )

        fun mockCaptcha(): CaptchaChallenge {
            fun png(width: Int, height: Int, color: Int): ByteArray {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                canvas.drawColor(color)
                val paint = Paint().apply { this.color = 0xFFFFFFFF.toInt() }
                canvas.drawCircle(width / 2f, height / 2f, height / 4f, paint)
                return ByteArrayOutputStream().also {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }.toByteArray()
            }
            return CaptchaChallenge(
                top = 80,
                background = png(442, 240, 0xFF1B2740.toInt()),
                slider = png(80, 80, 0xFF2DD4BF.toInt()),
            )
        }
    }
}
