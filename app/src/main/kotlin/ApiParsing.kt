package app.windbro

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** Strict parsing of Windscribe API payloads. Ported from api.rs.
 *  Hostile or oversized payloads are rejected or dropped, never trusted. */
object ApiParsing {
    const val MAX_TUNNEL_HOSTS = 4

    private fun asLong(v: Any?): Long? = when (v) {
        is Number -> v.toLong()
        is String -> v.toDoubleOrNull()?.toLong()
        is Boolean -> if (v) 1L else 0L
        else -> null
    }

    private fun asString(v: Any?): String? = v as? String

    /** Load percent from any of the field names Windscribe uses
     *  across serverlist flavours ("health" in the official app,
     *  0..100, lower is emptier). */
    private fun loadOf(obj: JSONObject): Long? =
        listOf("health", "load", "capacity", "utilization")
            .firstNotNullOfOrNull { asLong(obj.opt(it)) }
            ?.takeIf { it in 0..100 }

    fun parseAuthToken(data: JSONObject): AuthToken {
        val captcha = (data.opt("captcha") as? JSONObject)?.let { cap ->
            val background = asString(cap.opt("background")) ?: ""
            val slider = asString(cap.opt("slider")) ?: ""
            val bgBytes = Validation.Captcha.decodeImageB64(background)
                ?: throw ApiException.InvalidResponse("captcha background invalid")
            val sliderBytes = Validation.Captcha.decodeImageB64(slider)
                ?: throw ApiException.InvalidResponse("captcha slider invalid")
            val top = (asLong(cap.opt("top")) ?: 0L).toInt()
            if (top !in -50..2000) throw ApiException.InvalidResponse("captcha top out of bounds")
            CaptchaChallenge(top, bgBytes, sliderBytes)
        }
        val token = when (val t = data.opt("token")) {
            is String -> if (t.isEmpty()) null else Validation.validateToken(t, 4096)
                ?: throw ApiException.InvalidResponse("secure token invalid")
            is Number -> t.toString()
            else -> null
        }
        return AuthToken(token, captcha)
    }

    fun parseSession(data: JSONObject, fallbackHash: String): SessionInfo {
        val rawHash = asString(data.opt("session_auth_hash")) ?: ""
        val hash = if (rawHash.isEmpty()) fallbackHash
            else Validation.validateToken(rawHash, 4096)
                ?: throw ApiException.InvalidResponse("session hash invalid")
        if (hash.isEmpty()) throw ApiException.InvalidResponse("session hash is missing")
        val locHash = asString(data.opt("loc_hash"))?.takeIf { it.isNotEmpty() }?.let {
            Validation.validateToken(it, 1024)
                ?: throw ApiException.InvalidResponse("loc_hash invalid")
        }
        val alc = mutableListOf<String>()
        (data.opt("alc") as? JSONArray)?.let { items ->
            if (items.length() > 64) throw ApiException.InvalidResponse("alc list is too large")
            for (i in 0 until items.length()) {
                asString(items.opt(i))?.let {
                    alc += Validation.validateToken(it, 512)
                        ?: throw ApiException.InvalidResponse("alc entry invalid")
                }
            }
        }
        return SessionInfo(
            authHash = hash,
            username = Validation.cleanDisplay(asString(data.opt("username")) ?: "", 128),
            isPremium = (asLong(data.opt("is_premium")) ?: 0L) != 0L,
            locHash = locHash,
            trafficUsed = asLong(data.opt("traffic_used")) ?: 0L,
            trafficMax = asLong(data.opt("traffic_max")) ?: -1L,
            alc = alc,
        )
    }

    fun parseCredentials(data: JSONObject): ProxyCreds {
        fun decode(key: String): String {
            val raw = asString(data.opt(key))
                ?: throw ApiException.InvalidResponse("credentials missing $key")
            if (raw.length > 1024) throw ApiException.InvalidResponse("credential is too large")
            val bytes = runCatching { Base64.getDecoder().decode(raw) }.getOrNull()
                ?: throw ApiException.InvalidResponse("credential is not valid base64")
            val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
                ?: throw ApiException.InvalidResponse("credential is not UTF-8")
            if (text.isEmpty() || text.length > 256 || text.any { it.isISOControl() }) {
                throw ApiException.InvalidResponse("credential has an invalid shape")
            }
            return text
        }
        return ProxyCreds(decode("username"), decode("password"))
    }

    /** Parses the server list, dropping any host that fails the allowlist. */
    fun parseServerList(data: JSONArray): List<DataCenter> {
        if (data.length() > 500) throw ApiException.InvalidResponse("server list is too large")
        val out = mutableListOf<DataCenter>()
        for (li in 0 until data.length()) {
            val loc = data.opt(li) as? JSONObject ?: continue
            val countryCode = Validation.cleanCountryCode(asString(loc.opt("country_code")) ?: "")
            val countryName = Validation.cleanDisplay(asString(loc.opt("name")) ?: "", 80)
            val premiumOnly = (asLong(loc.opt("premium_only")) ?: 0L) != 0L
            val groups = loc.opt("groups") as? JSONArray ?: continue
            if (groups.length() > 200) throw ApiException.InvalidResponse("too many server groups")
            for (gi in 0 until groups.length()) {
                val group = groups.opt(gi) as? JSONObject ?: continue
                val hosts = mutableListOf<ProxyHost>()
                val hostLoads = mutableListOf<Long>()
                (group.opt("hosts") as? JSONArray)?.let { rawHosts ->
                    if (rawHosts.length() > 64) {
                        throw ApiException.InvalidResponse("too many hosts in a group")
                    }
                    for (hi in 0 until rawHosts.length()) {
                        val raw = rawHosts.opt(hi) as? JSONObject ?: continue
                        val hostname = asString(raw.opt("hostname")) ?: continue
                        // Hosts that fail validation are dropped, never used.
                        Validation.validateProxyHostname(hostname)?.let { valid ->
                            hosts += ProxyHost(valid, asLong(raw.opt("weight")) ?: 1L)
                            loadOf(raw)?.let { hostLoads += it }
                        }
                    }
                }
                if (hosts.isEmpty()) continue
                val trimmed = hosts
                    .sortedWith(compareByDescending<ProxyHost> { it.weight }.thenBy { it.hostname })
                    .distinctBy { it.hostname }
                    .take(MAX_TUNNEL_HOSTS)
                out += DataCenter(
                    id = asLong(group.opt("id")) ?: 0L,
                    countryCode = countryCode,
                    countryName = countryName,
                    city = Validation.cleanDisplay(asString(group.opt("city")) ?: "", 80),
                    nick = Validation.cleanDisplay(asString(group.opt("nick")) ?: "", 80),
                    proOnly = premiumOnly || (asLong(group.opt("pro")) ?: 0L) != 0L,
                    hosts = trimmed,
                    // beta.20 server load: group "health" (the
                    // official app's load %) when present, else the
                    // mean host health, else location health, else
                    // null (badge hidden, no fabricated number).
                    loadPercent = (loadOf(group)
                        ?: hostLoads.takeIf { it.isNotEmpty() }
                            ?.average()?.toLong()
                        ?: loadOf(loc))
                        ?.toInt()?.coerceIn(0, 100),
                )
                if (out.size > 2000) throw ApiException.InvalidResponse("too many data centers")
            }
        }
        return out.sortedWith(
            compareBy<DataCenter> { it.countryName.lowercase() }.thenBy { it.city.lowercase() }
        )
    }
}
