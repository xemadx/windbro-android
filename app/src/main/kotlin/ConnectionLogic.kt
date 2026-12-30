package app.windbro

/**
 * Pure, unit-tested decision logic shared by the UI, the Quick
 * Settings tile and the tunnel service (beta.8, mirroring the Windows
 * beta.8 fixes):
 * - disconnect always wins, even mid-connect (epoch guard in
 *   [TunnelBus]; stale attempts can never resurrect a tunnel);
 * - a wrong captcha stays on the captcha step with a fresh challenge;
 * - a wrong 2FA code points at the 2FA field and keeps the typed
 *   username/password;
 * - free servers first for a free account, Pro after;
 * - clear Persian errors for the common failures;
 * - the QS tile mirrors the real connection state and only ever
 *   connects with the last selected server (otherwise it opens the
 *   app: not signed in, no server selected, or VPN consent missing).
 */

enum class LoginErrorKind {
    CAPTCHA, TWO_FACTOR, CREDENTIALS, SESSION_EXPIRED, RATE_LIMIT,
    TRAFFIC_LIMIT, PREMIUM_REQUIRED, NETWORK, TIMEOUT, SERVER,
    INVALID_RESPONSE, VPN_PERMISSION, PROBE_FAILED, UNKNOWN,
}

object ErrorClassifier {
    fun classify(e: Exception): LoginErrorKind {
        val code = (e as? ApiException.Api)?.code?.lowercase().orEmpty()
        val raw = (e.message ?: e.javaClass.simpleName).lowercase()
        val text = "$code $raw"
        return when {
            "captcha" in text -> LoginErrorKind.CAPTCHA
            "2fa" in text || "two-factor" in text || "two factor" in text ||
                "totp" in text || "authenticator" in text ->
                LoginErrorKind.TWO_FACTOR
            "rate limit" in text || "too many" in text || code == "429" ||
                "http 429" in text -> LoginErrorKind.RATE_LIMIT
            "traffic" in text || "quota" in text || "data limit" in text ||
                "bandwidth limit" in text -> LoginErrorKind.TRAFFIC_LIMIT
            "premium" in text || "pro only" in text || "upgrade" in text ->
                LoginErrorKind.PREMIUM_REQUIRED
            "session" in text && ("expired" in text || "invalid" in text ||
                "hash" in text || "missing" in text) ->
                LoginErrorKind.SESSION_EXPIRED
            "credential" in text || "password" in text ||
                ("username" in text && "invalid" in text) ||
                "invalid login" in text || "wrong password" in text ->
                LoginErrorKind.CREDENTIALS
            "timeout" in text || "timed out" in text -> LoginErrorKind.TIMEOUT
            "vpn permission" in text || "permission missing" in text ||
                "consent" in text -> LoginErrorKind.VPN_PERMISSION
            "probe" in text || "public ip" in text || "no host answered" in text ||
                "could not resolve" in text -> LoginErrorKind.PROBE_FAILED
            e is ApiException.Network || "network" in text ||
                "unknown host" in text || "unable to resolve" in text ||
                "no internet" in text || "connection refused" in text ||
                "failed" in text && "request" in text ->
                LoginErrorKind.NETWORK
            "http 5" in text || "server error" in text || code.startsWith("5") ->
                LoginErrorKind.SERVER
            e is ApiException.InvalidResponse || "non-json" in text ||
                "not an object" in text || "not an array" in text ||
                "too large" in text || "invalid response" in text ->
                LoginErrorKind.INVALID_RESPONSE
            else -> LoginErrorKind.UNKNOWN
        }
    }

    /** Clear Persian (default) or English message; unknown errors keep
     *  a short redacted detail so nothing is hidden from the user. */
    fun friendly(e: Exception, lang: String): String {
        val fa = lang != "en"
        fun pick(faText: String, enText: String) = if (fa) faText else enText
        return when (classify(e)) {
            LoginErrorKind.CAPTCHA -> pick(
                "کپچا درست حل نشد؛ کپچای تازه آمد، دوباره قطعه را سر جایش بکش.",
                "Captcha was not accepted; a fresh one is shown, drag the piece into place again.",
            )
            LoginErrorKind.TWO_FACTOR -> pick(
                "کد تأیید دومرحله‌ای درست نیست؛ کد تازه را در همان فیلد وارد کن.",
                "The two-factor code is incorrect; enter a fresh code in that field.",
            )
            LoginErrorKind.CREDENTIALS -> pick(
                "نام کاربری یا رمز عبور درست نیست.",
                "Username or password is incorrect.",
            )
            LoginErrorKind.SESSION_EXPIRED -> pick(
                "نشستت منقضی شده؛ دوباره وارد شو.",
                "Your session expired; sign in again.",
            )
            LoginErrorKind.RATE_LIMIT -> pick(
                "تلاش‌های ورود زیاد شد؛ چند دقیقه صبر کن و دوباره تلاش کن.",
                "Too many attempts; wait a few minutes and try again.",
            )
            LoginErrorKind.TRAFFIC_LIMIT -> pick(
                "سهمیه ترافیکت تمام شده؛ تا تمدید سهمیه اتصال ممکن نیست.",
                "Your traffic allowance is used up; connecting is not possible until it renews.",
            )
            LoginErrorKind.PREMIUM_REQUIRED -> pick(
                "این سرور فقط برای حساب Pro است؛ یک سرور رایگان انتخاب کن.",
                "This server is Pro-only; pick a free server.",
            )
            LoginErrorKind.TIMEOUT -> pick(
                "پاسخ سرور طول کشید؛ اینترنت را چک کن و دوباره تلاش کن.",
                "The server took too long to answer; check your connection and retry.",
            )
            LoginErrorKind.NETWORK -> pick(
                "ارتباط با سرور برقرار نشد؛ اینترنت را چک کن و دوباره تلاش کن.",
                "Could not reach the server; check your connection and retry.",
            )
            LoginErrorKind.SERVER -> pick(
                "سرور موقتاً در دسترس نیست؛ کمی بعد دوباره تلاش کن.",
                "The server is temporarily unavailable; try again shortly.",
            )
            LoginErrorKind.INVALID_RESPONSE -> pick(
                "پاسخ سرور قابل خواندن نبود؛ دوباره تلاش کن.",
                "The server response could not be read; try again.",
            )
            LoginErrorKind.VPN_PERMISSION -> pick(
                "اجازه VPN داده نشده؛ در پنجره سیستم آن را تأیید کن.",
                "VPN permission was not granted; approve it in the system dialog.",
            )
            LoginErrorKind.PROBE_FAILED -> pick(
                "اتصال برقرار نشد؛ سرور پاسخ بررسی IP را نداد. سرور دیگری را امتحان کن.",
                "Connection failed; the server did not answer the IP probe. Try another server.",
            )
            LoginErrorKind.UNKNOWN -> pick("خطا: ", "Error: ") +
                Redact.text(e.message ?: e.javaClass.simpleName).take(200)
        }
    }

    /** What the login flow does after a failed attempt. A wrong
     *  captcha never bounces back to the first screen, and a wrong
     *  2FA code never clears the typed username/password. */
    enum class LoginRecovery { FRESH_CAPTCHA, SHOW_TWO_FACTOR_FIELD, BACK_TO_FORM }

    fun loginRecovery(kind: LoginErrorKind): LoginRecovery = when (kind) {
        LoginErrorKind.CAPTCHA -> LoginRecovery.FRESH_CAPTCHA
        LoginErrorKind.TWO_FACTOR -> LoginRecovery.SHOW_TWO_FACTOR_FIELD
        else -> LoginRecovery.BACK_TO_FORM
    }
}

/** Free servers first for a free account (Pro after); premium
 *  accounts keep the incoming order. Stable: relative order inside
 *  each group is preserved, so ping ordering survives. */
object ServerOrdering {
    fun orderForAccount(centers: List<DataCenter>, isPremium: Boolean): List<DataCenter> =
        if (isPremium) centers
        else centers.filter { !it.proOnly } + centers.filter { it.proOnly }

    /** First usable default selection: for a free account that is the
     *  first free server, never a Pro one. */
    fun defaultSelection(centers: List<DataCenter>, isPremium: Boolean): DataCenter? =
        orderForAccount(centers, isPremium).firstOrNull()
}

/** Quick Settings tile decisions, kept pure for unit tests. */
object TileLogic {
    enum class Action { CONNECT, DISCONNECT, OPEN_APP, IGNORE }
    enum class Visual { ACTIVE, INACTIVE }

    data class Presentation(val visual: Visual, val subtitle: String)

    /**
     * One tap on the tile:
     * - connected / connecting / probing / reconnecting: disconnect
     *   (disconnect always wins, even mid-connect);
     * - disconnecting: ignore the extra tap until it settles off —
     *   rapid taps can never flip it back on by accident;
     * - off: connect with the last selected server, unless there is
     *   no session, no selected server, or VPN consent is missing —
     *   then open the app so the user can fix it there.
     */
    fun actionFor(
        connection: ConnectionState,
        hasSession: Boolean,
        hasSelectedServer: Boolean,
        vpnConsentGranted: Boolean,
        tab: ClientTab = ClientTab.AETHER,
    ): Action = when (connection) {
        is ConnectionState.Connected,
        is ConnectionState.Connecting,
        is ConnectionState.Probing,
        is ConnectionState.Reconnecting -> Action.DISCONNECT
        is ConnectionState.Disconnecting -> Action.IGNORE
        is ConnectionState.Disconnected,
        is ConnectionState.Failed -> when {
            !vpnConsentGranted -> Action.OPEN_APP
            // Aether tab needs no account and no server selection.
            tab == ClientTab.AETHER -> Action.CONNECT
            hasSession && hasSelectedServer -> Action.CONNECT
            else -> Action.OPEN_APP
        }
    }

    /** Tile look mirrors the real state: busy stays ACTIVE (tappable,
     *  so disconnect can win) with a "connecting" subtitle; the
     *  server name is the subtitle whenever one is selected. */
    fun presentation(
        connection: ConnectionState,
        selectedTitle: String?,
        lang: String,
        tab: ClientTab = ClientTab.AETHER,
    ): Presentation {
        val strings = stringsFor(lang)
        val server = if (tab == ClientTab.AETHER) {
            "Aether · WARP"
        } else {
            selectedTitle?.takeIf { it.isNotBlank() }
        }
        return when (connection) {
            is ConnectionState.Connected ->
                Presentation(Visual.ACTIVE, server ?: strings.connected)
            is ConnectionState.Connecting, is ConnectionState.Probing ->
                Presentation(Visual.ACTIVE, strings.connecting)
            is ConnectionState.Reconnecting ->
                Presentation(Visual.ACTIVE, strings.reconnecting)
            is ConnectionState.Disconnecting ->
                Presentation(Visual.INACTIVE, strings.disconnecting)
            is ConnectionState.Failed ->
                Presentation(Visual.INACTIVE, strings.failed)
            is ConnectionState.Disconnected ->
                Presentation(Visual.INACTIVE, server ?: strings.disconnected)
        }
    }
}
