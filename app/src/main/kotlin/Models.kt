package app.windbro

data class ProxyHost(val hostname: String, val weight: Long)

data class DataCenter(
    val id: Long,
    val countryCode: String,
    val countryName: String,
    val city: String,
    val nick: String,
    val proOnly: Boolean,
    val hosts: List<ProxyHost>,
    /** Server load 0..100 from the API ("health"), null when the
     *  API payload carries no load data -- never fabricated. */
    val loadPercent: Int? = null,
) {
    val key: String get() = "$countryCode|$city|$nick|${hosts.firstOrNull()?.hostname ?: ""}"
    val title: String get() = listOf(city, nick).filter { it.isNotBlank() }.joinToString(" · ")
        .ifBlank { countryName }
}

data class SessionInfo(
    val authHash: String,
    val username: String,
    val isPremium: Boolean,
    val locHash: String?,
    val trafficUsed: Long,
    val trafficMax: Long,
    val alc: List<String>,
)

class ProxyCreds(val username: String, val password: String) {
    override fun toString(): String = "ProxyCreds(username=***, password=***)"
}

data class CaptchaChallenge(
    val top: Int,
    val background: ByteArray,
    val slider: ByteArray,
    /** Unique per challenge: a fresh captcha after a wrong solve must
     *  reset the slider even if it happens to share the same `top`. */
    val nonce: Long = System.nanoTime(),
) {
    override fun equals(other: Any?): Boolean =
        other is CaptchaChallenge && top == other.top && nonce == other.nonce
    override fun hashCode(): Int = 31 * top + nonce.hashCode()
}

data class AuthToken(val token: String?, val captcha: CaptchaChallenge?)

sealed class ApiException(message: String) : Exception(message) {
    class Network(message: String) : ApiException(message)
    class Api(val code: String?, message: String) : ApiException(message)
    class InvalidResponse(message: String) : ApiException(message)
}
