package app.windbro

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Windscribe private-API client, mirroring the browser extension with the
 *  user's own account. Only the two hardcoded domains are ever contacted,
 *  redirects are refused, TLS is platform-verified, every response is
 *  size-capped and parsed strictly. It can break if Windscribe changes the
 *  API, and their terms may restrict it.
 *
 *  Traffic note: while the VPN is up this app is excluded from the tunnel
 *  (see TunnelService) so API calls and the proxy connection itself cannot
 *  loop. That means API traffic is direct by necessity; it is HTTPS to the
 *  allowlisted domains only. */
class WindscribeApi {
    companion object {
        private const val CLIENT_AUTH_SALT = "952b4412f002315aa50751032fcaab03"
        private const val SECURE_TOKEN_SALT = "if_you_copy_this_you_might_die_a_painful_death"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

        internal fun clientAuthHash(time: Long): String =
            MessageDigest.getInstance("MD5")
                .digest("$CLIENT_AUTH_SALT$time".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        internal fun secureTokenSignature(token: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest((token + SECURE_TOKEN_SALT).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        internal fun signedPath(path: String, time: Long, authenticated: Boolean): String =
            if (authenticated) "$path?platform=chrome&time=$time"
            else "$path?platform=chrome&time=$time&client_auth_hash=${clientAuthHash(time)}"

        private fun nowSeconds(): Long = System.currentTimeMillis() / 1000
    }

    private enum class Endpoint { API, ASSETS }

    private fun url(endpoint: Endpoint, domain: String, path: String): String {
        val host = when (endpoint) {
            Endpoint.API -> "api.$domain"
            Endpoint.ASSETS -> "assets.$domain"
        }
        return "https://$host/$path"
    }

    private fun sendOnce(
        domain: String, endpoint: Endpoint, method: String, path: String,
        body: JSONObject?, bearer: String?,
    ): Any {
        val conn = URL(url(endpoint, domain, path)).openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept", "application/json")
            if (bearer != null) conn.setRequestProperty("Authorization", "Bearer $bearer")
            if (body != null) {
                conn.doOutput = true
                // The extension sends JSON with a text/plain content type.
                conn.setRequestProperty("Content-Type", "text/plain;charset=UTF-8")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val status = conn.responseCode
            if (status in 300..399) {
                throw ApiException.Network("redirect refused (HTTP $status from $domain)")
            }
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            stream?.use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (bytes.size() + read > MAX_RESPONSE_BYTES) {
                        throw ApiException.InvalidResponse("response is too large")
                    }
                    bytes.write(buffer, 0, read)
                }
            }
            val text = String(bytes.toByteArray(), Charsets.UTF_8)
            return parseApiBody(status, text, domain)
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            throw ApiException.Network("request to $domain failed: ${e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun call(
        endpoint: Endpoint, method: String, path: String,
        body: JSONObject?, bearer: String?,
    ): Any = withContext(Dispatchers.IO) {
        var lastError: ApiException? = null
        for (domain in Validation.API_DOMAINS) {
            try {
                return@withContext sendOnce(domain, endpoint, method, path, body, bearer)
            } catch (e: ApiException.Api) {
                throw e // The API answered: do not retry credentials elsewhere.
            } catch (e: ApiException.InvalidResponse) {
                throw e
            } catch (e: ApiException) {
                lastError = e
            }
        }
        throw lastError ?: ApiException.Network("no API domain was reachable")
    }

    /** Shared response handling for the direct and the
     *  through-Aether credential paths: same strict JSON parsing,
     *  same error mapping, redirects never followed (the SOCKS
     *  path does not follow them either). */
    private fun parseApiBody(status: Int, text: String, domain: String): Any {
        if (status in 300..399) {
            throw ApiException.Network("redirect refused (HTTP $status from $domain)")
        }
        val parsed: Any = runCatching {
            if (text.trimStart().startsWith("[")) JSONArray(text) else JSONObject(text)
        }.getOrElse {
            if (status >= 500) throw ApiException.Network("HTTP $status from $domain")
            throw ApiException.InvalidResponse("non-JSON response (HTTP $status)")
        }
        if (parsed is JSONObject) {
            if (parsed.has("errorCode") && !parsed.isNull("errorCode")) {
                val message = parsed.optString("errorMessage", "unknown API error")
                throw ApiException.Api(
                    parsed.opt("errorCode")?.toString()?.trim('"'),
                    Validation.cleanDisplay(message, 300),
                )
            }
            if (parsed.has("data") && !parsed.isNull("data")) return parsed.get("data")
        }
        if (status >= 400) throw ApiException.Api(status.toString(), "HTTP $status")
        return parsed
    }

    private fun asObject(value: Any, what: String): JSONObject =
        value as? JSONObject ?: throw ApiException.InvalidResponse("$what is not an object")

    suspend fun requestAuthToken(username: String, password: String): AuthToken {
        val path = signedPath("AuthToken/login", nowSeconds(), authenticated = false)
        val body = JSONObject().put("username", username).put("password", password)
        return ApiParsing.parseAuthToken(asObject(call(Endpoint.API, "POST", path, body, null), "auth token"))
    }

    suspend fun createSession(
        username: String,
        password: String,
        secureToken: String?,
        captchaSolution: Int?,
        trailX: List<Int>?,
        trailY: List<Int>?,
        twoFactor: String?,
    ): SessionInfo {
        if (captchaSolution != null &&
            !Validation.Captcha.validateSolution(captchaSolution, trailX ?: emptyList(), trailY ?: emptyList())
        ) {
            throw ApiException.InvalidResponse("captcha solution out of bounds")
        }
        val body = JSONObject()
            .put("username", username)
            .put("password", password)
            .put("session_type_id", 2)
        if (secureToken != null) {
            body.put("secure_token", secureToken)
            body.put("secure_token_sig", secureTokenSignature(secureToken))
        }
        if (captchaSolution != null) body.put("captcha_solution", captchaSolution)
        if (trailX != null && trailY != null) {
            body.put("captcha_trail", JSONObject()
                .put("x", JSONArray(trailX)).put("y", JSONArray(trailY)))
        }
        if (!twoFactor.isNullOrBlank()) body.put("2fa_code", twoFactor.trim())
        val path = signedPath("Session", nowSeconds(), authenticated = false)
        return ApiParsing.parseSession(
            asObject(call(Endpoint.API, "POST", path, body, null), "session"), ""
        )
    }

    suspend fun getSession(authHash: String): SessionInfo {
        val path = signedPath("Session", nowSeconds(), authenticated = true)
        return ApiParsing.parseSession(
            asObject(call(Endpoint.API, "GET", path, null, authHash), "session"), authHash
        )
    }

    suspend fun deleteSession(authHash: String) {
        val path = signedPath("Session", nowSeconds(), authenticated = true)
        val body = JSONObject().put("session_type_id", 2)
        call(Endpoint.API, "DELETE", path, body, authHash)
    }

    suspend fun getCredentials(authHash: String): ProxyCreds {
        val path = signedPath("ServerCredentials", nowSeconds(), authenticated = true)
        return ApiParsing.parseCredentials(
            asObject(call(Endpoint.API, "GET", path, null, authHash), "credentials")
        )
    }

    /** Blocking direct credential fetch (TunnelService worker
     *  thread; reverse-chain fallback after Aether is already up). */
    fun getCredentialsBlocking(authHash: String): ProxyCreds {
        var lastError: ApiException? = null
        for (domain in Validation.API_DOMAINS) {
            try {
                val path = signedPath(
                    "ServerCredentials", nowSeconds(), authenticated = true,
                )
                return ApiParsing.parseCredentials(
                    asObject(
                        sendOnce(domain, Endpoint.API, "GET", path, null, authHash),
                        "credentials",
                    )
                )
            } catch (e: ApiException.Api) {
                throw e
            } catch (e: ApiException.InvalidResponse) {
                throw e
            } catch (e: ApiException) {
                lastError = e
            }
        }
        throw lastError ?: ApiException.Network("no API domain was reachable")
    }

    /** beta.18 reverse chain: fetch the proxy credentials THROUGH
     *  the already-connected Aether SOCKS5 (remote DNS, TLS +
     *  hostname verification, same allowlisted API domains), so
     *  the Windscribe leg never needs the raw network before
     *  Aether is up. Blocking; call from a worker thread. */
    fun getCredentialsViaSocks(
        authHash: String,
        socksPort: Int,
        socketRegistry: MutableSet<java.net.Socket>? = null,
    ): ProxyCreds {
        var lastError: Exception? = null
        for (domain in Validation.API_DOMAINS) {
            try {
                val path = signedPath(
                    "ServerCredentials", nowSeconds(), authenticated = true,
                )
                val response = SocksHttp.httpsGet(
                    socksPort = socksPort,
                    host = "api.$domain",
                    path = "/$path",
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Accept" to "application/json",
                        "Authorization" to "Bearer $authHash",
                    ),
                    timeoutMs = 15_000,
                    socketRegistry = socketRegistry,
                )
                return ApiParsing.parseCredentials(
                    asObject(
                        parseApiBody(response.status, response.body, domain),
                        "credentials",
                    )
                )
            } catch (e: ApiException.Api) {
                throw e // The API answered: do not retry credentials elsewhere.
            } catch (e: ApiException.InvalidResponse) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw ApiException.Network(
            "credentials through Aether failed: " +
                (lastError?.javaClass?.simpleName ?: "no API domain was reachable")
        )
    }

    suspend fun getServerList(session: SessionInfo): List<DataCenter> {
        val locHash = session.locHash
            ?: throw ApiException.InvalidResponse("session has no loc_hash; sign in again")
        var path = "serverlist/chrome/${if (session.isPremium) 1 else 0}/$locHash"
        if (session.alc.isNotEmpty()) path += "?alc=" + session.alc.joinToString(",")
        val data = call(Endpoint.ASSETS, "GET", path, null, null)
        val array = data as? JSONArray
            ?: throw ApiException.InvalidResponse("server list is not an array")
        return ApiParsing.parseServerList(array)
    }
}
