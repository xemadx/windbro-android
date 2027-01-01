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
        if (username == "captcha" && captchaSolution != null &&
            captchaSolution !in 285..315
        ) {
            // Wrong solve: the app must stay on the captcha step with
            // a fresh challenge (beta.8), not bounce to the form.
            throw ApiException.Api("captcha", "captcha solution incorrect")
        }
        if (username == "twofactor" && twoFactor != "123456") {
            throw ApiException.Api("2fa", "2fa code invalid")
        }
        return SessionInfo(
            authHash = "fakehash123", username = username,
            isPremium = username != "free",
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
            center("NL", "Netherlands", "Amsterdam", "Canal", false, "ams-001.windscribe.com", 23),
            center("DE", "Germany", "Frankfurt", "Castle", false, "fra-001.windscribe.com", 41),
            center("GB", "United Kingdom", "London", "Crumpets", false, "lon-001.windscribe.com", 67),
            center("US", "United States", "New York", "Empire", false, "nyc-001.windscribe.com", 82),
            center("US", "United States", "Los Angeles", "Pacific", true, "lax-001.windscribe.com", 55),
            center("CH", "Switzerland", "Zurich", "Alpine", true, "zrh-001.windscribe.com", 12),
            center("JP", "Japan", "Tokyo", "Sakura", true, "tok-001.windscribe.com", 74),
            center("CA", "Canada", "Toronto", "Maple", false, "tor-001.windscribe.com", 35),
            center("FR", "France", "Paris", "Seine", false, "par-001.windscribe.com", 91),
            center("SE", "Sweden", "Stockholm", "Fika", false, "sto-001.windscribe.com", 18),
        )

        private fun center(
            code: String, country: String, city: String, nick: String,
            pro: Boolean, host: String, load: Int,
        ) = DataCenter(
            id = host.hashCode().toLong(), countryCode = code, countryName = country,
            city = city, nick = nick, proOnly = pro,
            hosts = listOf(ProxyHost(host, 10), ProxyHost(host.replace("001", "002"), 5)),
            loadPercent = load,
        )

        /**
         * Realistic captcha fixture, shaped like the real Windscribe
         * challenge Emad hit on his phone: a 442x260 background with a
         * dark silhouette hole and a transparent 120x140 piece whose
         * character sits inside it. The hole is at bitmap x=300,
         * top=70, so the correct solution is 300 bitmap pixels
         * (x0 = 150 scene units at scale 0.5). The previous mock used
         * solid squares, which hid the piece/hole size mismatch.
         */
        fun mockCaptcha(): CaptchaChallenge {
            fun silhouette(): android.graphics.Path = android.graphics.Path().apply {
                // Blob/character silhouette inside a 120x140 box.
                moveTo(60f, 6f)
                cubicTo(92f, 6f, 108f, 30f, 104f, 58f)
                cubicTo(118f, 74f, 116f, 104f, 96f, 118f)
                cubicTo(88f, 132f, 70f, 138f, 54f, 132f)
                cubicTo(30f, 138f, 10f, 120f, 14f, 94f)
                cubicTo(4f, 70f, 14f, 44f, 34f, 34f)
                cubicTo(38f, 16f, 46f, 6f, 60f, 6f)
                close()
            }
            fun png(bitmap: Bitmap): ByteArray =
                ByteArrayOutputStream().also {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }.toByteArray()

            val bg = Bitmap.createBitmap(442, 260, Bitmap.Config.ARGB_8888)
            Canvas(bg).apply {
                drawColor(0xFFB8BCC2.toInt())
                val ground = Paint().apply { color = 0xFF8E939B.toInt() }
                drawRect(0f, 150f, 442f, 260f, ground)
                val line = Paint().apply {
                    color = 0xFF22262B.toInt(); strokeWidth = 3f
                }
                drawLine(0f, 150f, 442f, 150f, line)
                save()
                translate(300f, 70f)
                val hole = Paint().apply {
                    color = 0xFF4A4F57.toInt(); isAntiAlias = true
                }
                drawPath(silhouette(), hole)
                val dash = Paint().apply {
                    color = 0xFF22262B.toInt(); style = Paint.Style.STROKE
                    strokeWidth = 2f; isAntiAlias = true
                    pathEffect = android.graphics.DashPathEffect(floatArrayOf(6f, 5f), 0f)
                }
                drawPath(silhouette(), dash)
                restore()
            }
            val piece = Bitmap.createBitmap(120, 140, Bitmap.Config.ARGB_8888)
            Canvas(piece).apply {
                val body = Paint().apply {
                    color = 0xFF2DD4BF.toInt(); isAntiAlias = true
                }
                drawPath(silhouette(), body)
                val dark = Paint().apply {
                    color = 0xFF10222B.toInt(); isAntiAlias = true
                }
                drawCircle(48f, 52f, 6f, dark)
                drawCircle(74f, 52f, 6f, dark)
                val mouth = Paint().apply {
                    color = 0xFF10222B.toInt(); style = Paint.Style.STROKE
                    strokeWidth = 4f; isAntiAlias = true
                }
                drawArc(44f, 62f, 80f, 92f, 15f, 150f, false, mouth)
            }
            return CaptchaChallenge(top = 70, background = png(bg), slider = png(piece))
        }
    }
}
