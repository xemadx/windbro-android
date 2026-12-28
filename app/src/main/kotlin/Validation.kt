package app.windbro

import java.util.Base64

/** Strict validation for every value that arrives from the network.
 *  Ported from the Windows Rust redesign (validation.rs). */
object Validation {
    /** The only API domains WindBro will ever talk to. No dynamic TXT
     *  lookup, no cached domain: a tampered cache must not redirect
     *  credentials. */
    val API_DOMAINS = listOf("windscribe.com", "totallyacdn.com")

    /** Suffixes a proxy hostname may end with. Anything else is rejected
     *  before proxy credentials go anywhere near it. */
    val PROXY_HOST_SUFFIXES = listOf(
        "windscribe.com", "totallyacdn.com", "whiskergalaxy.com",
        "deepstateplatypus.com", "staticnetcontent.com",
    )

    private fun isValidLabel(label: String): Boolean =
        label.isNotEmpty() && label.length <= 63 &&
            !label.startsWith('-') && !label.endsWith('-') &&
            label.all { it.isAsciiAlphanumeric() || it == '-' }

    fun isValidHostname(host: String): Boolean {
        if (host.isEmpty() || host.length > 253 || host.endsWith('.')) return false
        val labels = host.split('.')
        return labels.size >= 2 && labels.all(::isValidLabel)
    }

    /** Returns the normalized hostname, or null if syntax/allowlist fails. */
    fun validateProxyHostname(host: String): String? {
        val normalized = host.trim().lowercase()
        if (!isValidHostname(normalized)) return null
        val allowed = PROXY_HOST_SUFFIXES.any { suffix ->
            normalized == suffix ||
                (normalized.endsWith(".$suffix") && normalized.length > suffix.length + 1)
        }
        return if (allowed) normalized else null
    }

    fun validateApiDomain(domain: String): String? =
        API_DOMAINS.firstOrNull { it == domain }

    /**
     * Opaque server token (session hash, secure token, loc_hash, alc).
     * The real Windscribe session hash is NOT limited to
     * [A-Za-z0-9-_.=]: beta.3 rejected a genuine hash after a correct
     * captcha and showed our own "session hash invalid" even though
     * the server had accepted the login. The original client accepted
     * the hash verbatim. We only require header-safe visible ASCII
     * (no space/control/CR/LF, so it can never break the Authorization
     * header) plus a generous length cap.
     */
    fun validateToken(value: String, maxLen: Int): String? {
        if (value.isEmpty() || value.length > maxLen) return null
        if (!value.all { it.code in 33..126 }) return null
        return value
    }

    fun cleanDisplay(value: String, maxChars: Int): String =
        value.filterNot { it.isISOControl() }.take(maxChars).trim()

    fun cleanCountryCode(value: String): String {
        val t = value.trim()
        return if (t.length == 2 && t.all { it in 'a'..'z' || it in 'A'..'Z' }) t.uppercase() else ""
    }

    object Captcha {
        const val SPACE_WIDTH = 221
        /** Solution is in original bitmap pixels (x0 / scale), so it can
         *  exceed the 221-unit scene width when the bitmap is wider. */
        const val MAX_SOLUTION = 4096
        const val MAX_TRAIL = 50
        const val MAX_IMAGE_B64 = 700_000
        const val MAX_IMAGE_BYTES = 512 * 1024

        fun validateSolution(solution: Int, trailX: List<Int>, trailY: List<Int>): Boolean {
            if (solution !in 0..MAX_SOLUTION) return false
            if (trailX.size != trailY.size || trailX.size > MAX_TRAIL) return false
            if (trailX.any { it !in 0..SPACE_WIDTH }) return false
            if (trailY.any { it !in -50..2000 }) return false
            return true
        }

        /** Decodes one captcha image after size/magic checks, or null. */
        fun decodeImageB64(value: String): ByteArray? {
            if (value.isEmpty() || value.length > MAX_IMAGE_B64) return null
            val decoded = runCatching { Base64.getDecoder().decode(value) }.getOrNull() ?: return null
            if (decoded.size > MAX_IMAGE_BYTES || decoded.size < 4) return null
            val isPng = decoded[0] == 0x89.toByte() && decoded[1] == 'P'.code.toByte() &&
                decoded[2] == 'N'.code.toByte() && decoded[3] == 'G'.code.toByte()
            val isJpeg = decoded[0] == 0xFF.toByte() && decoded[1] == 0xD8.toByte() &&
                decoded[2] == 0xFF.toByte()
            return if (isPng || isJpeg) decoded else null
        }
    }
}

internal fun Char.isAsciiAlphanumeric(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
