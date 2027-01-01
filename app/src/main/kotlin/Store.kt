package app.windbro

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Local storage. The session hash is the only secret kept, AES-GCM
 *  encrypted with an Android Keystore key. Password and 2FA are never
 *  stored. Sign-out wipes session, logs and the fake-IP cache. */
class Store(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("windbro", Context.MODE_PRIVATE)

    // --- session (Keystore-encrypted) ---
    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    fun saveSession(session: SessionInfo) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(session.authHash.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString(KEY_SESSION_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString(KEY_SESSION_CT, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .putString(KEY_USERNAME, session.username)
            .putBoolean(KEY_PREMIUM, session.isPremium)
            .putString(KEY_LOC_HASH, session.locHash)
            .putLong(KEY_TRAFFIC_USED, session.trafficUsed)
            .putLong(KEY_TRAFFIC_MAX, session.trafficMax)
            .putString(KEY_ALC, session.alc.joinToString(","))
            .apply()
    }

    fun loadSession(): SessionInfo? {
        val iv = prefs.getString(KEY_SESSION_IV, null) ?: return null
        val ct = prefs.getString(KEY_SESSION_CT, null) ?: return null
        val hash = runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, secretKey(),
                GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)),
            )
            String(cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrNull() ?: return null
        if (Validation.validateToken(hash, 4096) == null) return null
        return SessionInfo(
            authHash = hash,
            username = prefs.getString(KEY_USERNAME, "") ?: "",
            isPremium = prefs.getBoolean(KEY_PREMIUM, false),
            locHash = prefs.getString(KEY_LOC_HASH, null),
            trafficUsed = prefs.getLong(KEY_TRAFFIC_USED, 0),
            trafficMax = prefs.getLong(KEY_TRAFFIC_MAX, -1),
            alc = (prefs.getString(KEY_ALC, "") ?: "").split(',').filter { it.isNotBlank() },
        )
    }

    fun hasSession(): Boolean = prefs.contains(KEY_SESSION_CT)

    /** Wipes session + logs + fake-IP cache + diagnostics. Keeps only
     *  non-sensitive UI preferences unless [everything] is set. */
    fun clearSecretsAndCaches(everything: Boolean = false) {
        val editor = prefs.edit()
        listOf(
            KEY_SESSION_IV, KEY_SESSION_CT, KEY_USERNAME, KEY_PREMIUM,
            KEY_LOC_HASH, KEY_TRAFFIC_USED, KEY_TRAFFIC_MAX, KEY_ALC,
            KEY_SELECTED,
        ).forEach { editor.remove(it) }
        if (everything) editor.clear()
        editor.apply()
        runCatching {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
        }
        listOf(engineLogFile(), cacheFile(), diagnosticsFile()).forEach { file ->
            runCatching { if (file.exists()) file.delete() }
        }
        runCatching { appContext.cacheDir.listFiles()?.forEach { it.deleteRecursively() } }
    }

    fun engineLogFile(): File = File(appContext.filesDir, "engine.log")
    fun cacheFile(): File = File(appContext.filesDir, "cache.db")
    fun diagnosticsFile(): File = File(appContext.filesDir, "diagnostics.log")

    fun appendDiagnostic(line: String) {
        runCatching {
            val file = diagnosticsFile()
            // beta.19: every diagnostic line carries a timestamp so
            // a drop / IP change can be placed in time, and
            // rotation keeps the tail instead of deleting the
            // whole history (the cause of a drop must survive).
            if (file.length() > 256 * 1024) {
                val tail = file.readText().takeLast(128 * 1024)
                file.writeText(tail.substringAfter("\n", tail))
            }
            val stamp = java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", java.util.Locale.US,
            ).format(java.util.Date())
            file.appendText("[$stamp] " + Redact.text(line) + "\n")
        }
    }

    fun readDiagnostics(): String = runCatching {
        val file = diagnosticsFile()
        if (file.exists()) Redact.text(file.readText().takeLast(8000)) else ""
    }.getOrDefault("")

    // --- UI preferences ---
    var language: String
        get() = prefs.getString(KEY_LANG, "fa") ?: "fa"
        set(value) { prefs.edit().putString(KEY_LANG, value).apply() }

    var allowLan: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_LAN, false)
        set(value) { prefs.edit().putBoolean(KEY_ALLOW_LAN, value).apply() }

    /** Active client tab (beta.12). Default AETHER: Badban is a
     *  complete Aether client first; Windscribe is added on its tab.
     *  Existing installs keep their Windscribe session/server and can
     *  switch tabs; the choice is remembered. */
    var activeTab: ClientTab
        get() = if (prefs.getString(KEY_ACTIVE_TAB, null) == "windscribe") {
            ClientTab.WINDSCRIBE
        } else {
            ClientTab.AETHER
        }
        set(value) {
            prefs.edit().putString(
                KEY_ACTIVE_TAB,
                if (value == ClientTab.WINDSCRIBE) "windscribe" else "aether",
            ).apply()
        }

    /** Windscribe+Aether combined mode (UDP via WARP). Default ON:
     *  the chain is proven end-to-end and any Aether/WARP failure
     *  falls back automatically to the TCP-only Windscribe tunnel,
     *  so the worst case is the old behaviour plus one bounded
     *  connect delay. The exit IP becomes the WARP exit and the UI
     *  says so. Turning it off restores exact beta.10 behaviour. */
    var windscribeCombined: Boolean
        get() = prefs.getBoolean(KEY_AETHER, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AETHER, value).apply()
            // Toggling always re-arms Aether: clear any failure
            // cooldown so the next connect really tries again.
            clearAetherFailure()
        }

    /** Last Aether failure (center + time) for the fallback
     *  cooldown; non-sensitive. */
    /** beta.17 reverse combination (Aether tab): Aether first,
     *  then Windscribe on top, final exit Windscribe. Default OFF
     *  so existing Aether-only behaviour is unchanged; the switch
     *  only appears in the Aether tab after a Windscribe account
     *  is signed in. */
    var aetherCombinedWindscribe: Boolean
        get() = prefs.getBoolean(KEY_AETHER_WINDSCRIBE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_AETHER_WINDSCRIBE, value).apply()
        }

    var aetherFailureAtMs: Long
        get() = prefs.getLong(KEY_AETHER_FAIL_AT, 0L)
        private set(value) { prefs.edit().putLong(KEY_AETHER_FAIL_AT, value).apply() }

    var aetherFailureCenterKey: String?
        get() = prefs.getString(KEY_AETHER_FAIL_CENTER, null)
        private set(value) { prefs.edit().putString(KEY_AETHER_FAIL_CENTER, value).apply() }

    fun recordAetherFailure(centerKey: String) {
        aetherFailureAtMs = System.currentTimeMillis()
        aetherFailureCenterKey = centerKey
    }

    fun clearAetherFailure() {
        prefs.edit().remove(KEY_AETHER_FAIL_AT).remove(KEY_AETHER_FAIL_CENTER).apply()
    }

    /** Selected Aether protocol (beta.14). Default MASQUE HTTP/2 —
     *  the exact beta.13 behaviour for existing installs. */
    var aetherProtocol: AetherProtocol
        get() = AetherProtocol.fromKey(prefs.getString(KEY_AETHER_PROTOCOL, null))
        set(value) { prefs.edit().putString(KEY_AETHER_PROTOCOL, value.key).apply() }

    /** Selected endpoint scan mode (beta.14). Default turbo. */
    var aetherScanMode: AetherScanMode
        get() = AetherScanMode.fromKey(prefs.getString(KEY_AETHER_SCAN_MODE, null))
        set(value) { prefs.edit().putString(KEY_AETHER_SCAN_MODE, value.key).apply() }

    /** Saved scanned endpoint, tagged with the protocol it was
     *  scanned for: a MASQUE gateway is not a WireGuard endpoint,
     *  so it is only pinned when the same protocol connects. */
    val savedEndpoint: String?
        get() = prefs.getString(KEY_AETHER_ENDPOINT, null)
            ?.takeIf { AetherPolicy.isValidEndpoint(it) }

    val savedEndpointProtocol: AetherProtocol?
        get() = prefs.getString(KEY_AETHER_ENDPOINT_PROTOCOL, null)
            ?.let { AetherProtocol.fromKey(it) }

    val savedEndpointRttMs: Double
        get() = prefs.getFloat(KEY_AETHER_ENDPOINT_RTT, 0f).toDouble()

    fun endpointFor(protocol: AetherProtocol): String? =
        savedEndpoint?.takeIf { savedEndpointProtocol == protocol }

    /** beta.15: full saved scan list (fastest first) for a
     *  protocol, so strong WireGuard can rotate through several
     *  scanned endpoints instead of only the single saved one.
     *  The explicitly saved endpoint always comes first. */
    fun endpointsFor(protocol: AetherProtocol): List<String> {
        val list = (prefs.getString(KEY_AETHER_ENDPOINT_LIST, "") ?: "")
            .split('\n')
            .map { it.trim() }
            .filter { AetherPolicy.isValidEndpoint(it) }
        val merged = mutableListOf<String>()
        // Manual endpoint first (it always has priority), then the
        // last scan list for this protocol. The list has its own
        // protocol tag: an auto-scan list must never turn into a
        // "manual" endpoint, or the next connect would stop
        // auto-scanning (beta.15 rule).
        if (savedEndpointProtocol == protocol) {
            savedEndpoint?.let { merged += it }
        }
        if (prefs.getString(KEY_AETHER_ENDPOINT_LIST_PROTOCOL, null) ==
            protocol.key
        ) {
            merged += list
        }
        return merged.distinct().take(8)
    }

    /** Persist the scan result list (tagged with its protocol).
     *  Called when a scan finishes and when an endpoint is picked,
     *  so the rotation list survives restarts. */
    fun saveScanEndpoints(protocol: AetherProtocol, endpoints: List<String>) {
        val valid = endpoints.map { it.trim() }
            .filter { AetherPolicy.isValidEndpoint(it) }
            .distinct().take(8)
        if (valid.isEmpty()) return
        prefs.edit()
            .putString(KEY_AETHER_ENDPOINT_LIST, valid.joinToString("\n"))
            .putString(KEY_AETHER_ENDPOINT_LIST_PROTOCOL, protocol.key)
            .apply()
    }

    /** beta.15 "strong WireGuard" switch. Default ON: selecting
     *  WireGuard then connecting runs the attempt chain (gfw /
     *  aggressive obfuscation, scanned-endpoint rotation,
     *  alternative ports). Turning it off restores the plain
     *  single beta.14 WireGuard attempt. */
    var wgStrong: Boolean
        get() = prefs.getBoolean(KEY_WG_STRONG, true)
        set(value) { prefs.edit().putBoolean(KEY_WG_STRONG, value).apply() }

    fun saveEndpoint(protocol: AetherProtocol, endpoint: String, rttMs: Double) {
        if (!AetherPolicy.isValidEndpoint(endpoint)) return
        prefs.edit()
            .putString(KEY_AETHER_ENDPOINT, endpoint.trim())
            .putString(KEY_AETHER_ENDPOINT_PROTOCOL, protocol.key)
            .putFloat(KEY_AETHER_ENDPOINT_RTT, rttMs.toFloat())
            .apply()
    }

    fun clearEndpoint() {
        prefs.edit()
            .remove(KEY_AETHER_ENDPOINT)
            .remove(KEY_AETHER_ENDPOINT_PROTOCOL)
            .remove(KEY_AETHER_ENDPOINT_RTT)
            .remove(KEY_AETHER_ENDPOINT_LIST)
            .remove(KEY_AETHER_ENDPOINT_LIST_PROTOCOL)
            .apply()
    }

    /** beta.15 smart-engine winner per network+protocol key
     *  (key built by TunnelService from transport + DNS servers;
     *  no SSID/location permission involved). The winning
     *  obfuscation combo is tried first next time on the same
     *  network; if it fails, the ladder re-searches and the new
     *  winner overwrites this. */
    fun smartWinner(key: String): WgStrongAttempt? {
        val map = smartWinnerMap()
        return AetherPolicy.decodeWinner(map[key])
    }

    fun saveSmartWinner(key: String, attempt: WgStrongAttempt) {
        val map = smartWinnerMap().toMutableMap()
        map[key] = AetherPolicy.encodeWinner(attempt)
        // Keep the map bounded: newest entries last.
        val trimmed = map.entries.toList().takeLast(24)
        prefs.edit().putString(
            KEY_SMART_WINNERS,
            trimmed.joinToString("\n") { "${it.key}=${it.value}" },
        ).apply()
    }

    fun clearSmartWinner(key: String) {
        val map = smartWinnerMap().toMutableMap()
        if (map.remove(key) == null) return
        prefs.edit().putString(
            KEY_SMART_WINNERS,
            map.entries.joinToString("\n") { "${it.key}=${it.value}" },
        ).apply()
    }

    private fun smartWinnerMap(): Map<String, String> =
        (prefs.getString(KEY_SMART_WINNERS, "") ?: "")
            .split('\n')
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null
                else line.substring(0, idx) to line.substring(idx + 1)
            }
            .toMap()

    var favorites: Set<String>
        get() = prefs.getStringSet(KEY_FAVORITES, emptySet()) ?: emptySet()
        set(value) { prefs.edit().putStringSet(KEY_FAVORITES, value).apply() }

    /** Last selected server (non-sensitive snapshot: names + proxy
     *  hostnames only, no credentials). The Quick Settings tile uses
     *  it to connect without opening the app. Hostnames are
     *  re-validated against the allowlist on load. */
    fun saveSelected(center: DataCenter) {
        val hosts = center.hosts.joinToString("\n") { "${it.hostname}|${it.weight}" }
        val value = listOf(
            center.id.toString(), center.countryCode, center.countryName,
            center.city, center.nick, if (center.proOnly) "1" else "0", hosts,
            center.loadPercent?.toString() ?: "",
        ).joinToString("\u0001")
        prefs.edit().putString(KEY_SELECTED, value).apply()
    }

    fun loadSelected(): DataCenter? {
        val raw = prefs.getString(KEY_SELECTED, null) ?: return null
        val parts = raw.split("\u0001")
        if (parts.size !in 7..8) return null
        val hosts = parts[6].split("\n").mapNotNull { line ->
            val bits = line.split("|")
            val host = bits.getOrNull(0)?.let { Validation.validateProxyHostname(it) }
                ?: return@mapNotNull null
            ProxyHost(host, bits.getOrNull(1)?.toLongOrNull() ?: 1L)
        }
        if (hosts.isEmpty()) return null
        return DataCenter(
            id = parts[0].toLongOrNull() ?: 0L,
            countryCode = Validation.cleanCountryCode(parts[1]),
            countryName = Validation.cleanDisplay(parts[2], 80),
            city = Validation.cleanDisplay(parts[3], 80),
            nick = Validation.cleanDisplay(parts[4], 80),
            proOnly = parts[5] == "1",
            hosts = hosts,
            loadPercent = parts.getOrNull(7)?.toIntOrNull()
                ?.takeIf { it in 0..100 },
        )
    }

    var recent: List<String>
        get() = (prefs.getString(KEY_RECENT, "") ?: "").split('\n').filter { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_RECENT, value.take(8).joinToString("\n")).apply() }

    companion object {
        private const val KEY_ALIAS = "windbro-session"
        private const val KEY_SESSION_IV = "session_iv"
        private const val KEY_SESSION_CT = "session_ct"
        private const val KEY_USERNAME = "username"
        private const val KEY_PREMIUM = "premium"
        private const val KEY_LOC_HASH = "loc_hash"
        private const val KEY_TRAFFIC_USED = "traffic_used"
        private const val KEY_TRAFFIC_MAX = "traffic_max"
        private const val KEY_ALC = "alc"
        private const val KEY_LANG = "lang"
        private const val KEY_ALLOW_LAN = "allow_lan"
        private const val KEY_AETHER = "aether_enabled"
        private const val KEY_AETHER_WINDSCRIBE = "aether_windscribe_combined"
        private const val KEY_ACTIVE_TAB = "active_tab"
        private const val KEY_AETHER_FAIL_AT = "aether_fail_at"
        private const val KEY_AETHER_FAIL_CENTER = "aether_fail_center"
        private const val KEY_AETHER_PROTOCOL = "aether_protocol"
        private const val KEY_AETHER_SCAN_MODE = "aether_scan_mode"
        private const val KEY_AETHER_ENDPOINT = "aether_endpoint"
        private const val KEY_AETHER_ENDPOINT_PROTOCOL = "aether_endpoint_protocol"
        private const val KEY_AETHER_ENDPOINT_RTT = "aether_endpoint_rtt"
        private const val KEY_AETHER_ENDPOINT_LIST = "aether_endpoint_list"
        private const val KEY_WG_STRONG = "wg_strong"
        private const val KEY_SMART_WINNERS = "smart_winners"
        private const val KEY_AETHER_ENDPOINT_LIST_PROTOCOL =
            "aether_endpoint_list_protocol"
        private const val KEY_FAVORITES = "favorites"
        private const val KEY_RECENT = "recent"
        private const val KEY_SELECTED = "selected_server"
    }
}
