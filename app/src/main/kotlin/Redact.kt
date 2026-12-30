package app.windbro

/** Redaction for logs/diagnostics: secrets never reach a log line. */
object Redact {
    private val patterns = listOf(
        Regex("""(?i)(password|passwd|session_auth_hash|auth_hash|secure_token|2fa_code|authorization|bearer|device)\s*[:=]\s*\S+"""),
        Regex("""(?i)Bearer\s+[A-Za-z0-9._=-]+"""),
        Regex("""\b[A-Za-z0-9+/]{40,}={0,2}\b"""),
    )

    fun text(input: String): String {
        var out = input
        for (p in patterns) out = p.replace(out) { m ->
            val head = m.value.takeWhile { it != ':' && it != '=' && !it.isWhitespace() }
            if (head.isEmpty() || head.length > 24) "***" else "$head=***"
        }
        return out.take(2000)
    }
}
