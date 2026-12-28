package app.windbro

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

enum class Screen { LOGIN, MAIN, SERVERS, SETTINGS }

data class UiState(
    val screen: Screen = Screen.LOGIN,
    val lang: String = "fa",
    val session: SessionInfo? = null,
    val centers: List<DataCenter> = emptyList(),
    val pings: Map<String, Long?> = emptyMap(),
    val selectedKey: String? = null,
    val search: String = "",
    val favorites: Set<String> = emptySet(),
    val recent: List<String> = emptyList(),
    val allowLan: Boolean = false,
    val loadingServers: Boolean = false,
    val pinging: Boolean = false,
    val loggingIn: Boolean = false,
    val error: String? = null,
    val captcha: CaptchaChallenge? = null,
    val diagnostics: String = "",
) {
    val selected: DataCenter? get() = centers.firstOrNull { it.key == selectedKey }
    val strings: Strings get() = stringsFor(lang)
}

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val store = Store(application)
    private var repository: WindBroRepository = RealRepository()
    private var tunnel: TunnelController = RealTunnelController(application)
    private var fakeMode = false

    private val _state = MutableStateFlow(
        UiState(
            lang = store.language,
            favorites = store.favorites,
            recent = store.recent,
            allowLan = store.allowLan,
        )
    )
    val state: StateFlow<UiState> = _state.asStateFlow()
    val connection: StateFlow<ConnectionState> = TunnelBus.state

    private val actionInFlight = AtomicBoolean(false)
    private var pendingUsername = ""
    private var pendingPassword = ""
    private var pendingTwoFactor: String? = null
    private var pendingToken: String? = null

    fun init(fake: Boolean) {
        if (fake && !fakeMode) {
            fakeMode = true
            repository = FakeRepository()
            tunnel = FakeTunnelController()
        }
        if (_state.value.session == null) {
            val saved = if (fakeMode) null else store.loadSession()
            if (saved != null) {
                _state.update { it.copy(session = saved, screen = Screen.MAIN) }
                loadServers(saved)
            }
        }
    }

    fun setLanguage(lang: String) {
        store.language = lang
        _state.update { it.copy(lang = lang) }
    }

    fun setAllowLan(allow: Boolean) {
        store.allowLan = allow
        _state.update { it.copy(allowLan = allow) }
    }

    fun navigate(screen: Screen) {
        _state.update { it.copy(screen = screen, error = null) }
        if (screen == Screen.SETTINGS) {
            _state.update { it.copy(diagnostics = store.readDiagnostics()) }
        }
    }

    fun setSearch(query: String) = _state.update { it.copy(search = query) }

    fun select(center: DataCenter) {
        _state.update { it.copy(selectedKey = center.key) }
    }

    fun toggleFavorite(center: DataCenter) {
        val current = _state.value.favorites
        val next = if (center.key in current) current - center.key else current + center.key
        store.favorites = next
        _state.update { it.copy(favorites = next) }
    }

    fun login(username: String, password: String, twoFactor: String) {
        if (!_state.value.loggingIn) {
            _state.update { it.copy(loggingIn = true, error = null, captcha = null) }
            viewModelScope.launch {
                try {
                    val auth = repository.requestAuthToken(username.trim(), password)
                    pendingUsername = username.trim()
                    pendingPassword = password
                    pendingTwoFactor = twoFactor.takeIf { it.isNotBlank() }
                    pendingToken = auth.token
                    if (auth.captcha != null) {
                        _state.update { it.copy(captcha = auth.captcha, loggingIn = false) }
                    } else {
                        finishLogin(captchaSolution = null, trailX = null, trailY = null)
                    }
                } catch (e: Exception) {
                    clearPending()
                    _state.update {
                        it.copy(loggingIn = false, error = friendlyError(e))
                    }
                }
            }
        }
    }

    fun submitCaptcha(solution: Int, trailX: List<Int>, trailY: List<Int>) {
        if (_state.value.loggingIn) return
        _state.update { it.copy(loggingIn = true, error = null) }
        viewModelScope.launch {
            finishLogin(solution, trailX, trailY)
        }
    }

    private suspend fun finishLogin(
        captchaSolution: Int?, trailX: List<Int>?, trailY: List<Int>?,
    ) {
        try {
            val session = repository.createSession(
                username = pendingUsername,
                password = pendingPassword,
                secureToken = pendingToken,
                captchaSolution = captchaSolution,
                trailX = trailX,
                trailY = trailY,
                twoFactor = pendingTwoFactor,
            )
            clearPending()
            if (!fakeMode) store.saveSession(session)
            _state.update {
                it.copy(
                    session = session, screen = Screen.MAIN,
                    loggingIn = false, captcha = null, error = null,
                )
            }
            loadServers(session)
        } catch (e: Exception) {
            clearPending()
            _state.update {
                it.copy(loggingIn = false, captcha = null, error = friendlyError(e))
            }
        }
    }

    private fun clearPending() {
        pendingUsername = ""
        pendingPassword = ""
        pendingTwoFactor = null
        pendingToken = null
    }

    fun loadServers(session: SessionInfo? = _state.value.session) {
        val active = session ?: return
        if (_state.value.loadingServers) return
        _state.update { it.copy(loadingServers = true, error = null) }
        viewModelScope.launch {
            try {
                val centers = repository.getServerList(active)
                _state.update { state ->
                    state.copy(
                        centers = centers,
                        loadingServers = false,
                        selectedKey = state.selectedKey
                            ?.takeIf { key -> centers.any { it.key == key } }
                            ?: centers.firstOrNull()?.key,
                    )
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(loadingServers = false, error = friendlyError(e))
                }
            }
        }
    }

    fun pingAll() {
        val centers = _state.value.centers
        if (centers.isEmpty() || _state.value.pinging) return
        _state.update { it.copy(pinging = true) }
        viewModelScope.launch {
            val results = if (fakeMode) {
                centers.associate { it.key to (20L + (it.key.hashCode() and 0x3F)) }
            } else {
                Ping.pingAll(centers)
            }
            _state.update { it.copy(pings = results, pinging = false) }
        }
    }

    fun selectFastest() {
        val state = _state.value
        Ping.fastest(state.centers, state.pings)?.let { select(it) }
    }

    /** Returns true when VPN permission must be requested first. */
    fun connect(needsPermission: Boolean): Boolean {
        val state = _state.value
        val center = state.selected ?: return false
        val session = state.session ?: return false
        val conn = connection.value
        if (conn is ConnectionState.Connecting || conn is ConnectionState.Probing ||
            conn is ConnectionState.Disconnecting || conn is ConnectionState.Reconnecting
        ) return false
        if (needsPermission) return true
        if (!actionInFlight.compareAndSet(false, true)) return false
        // Instant touch feedback: show Connecting/spinner in the same
        // frame as the tap, BEFORE the (network) credential fetch.
        // Previously the UI only reacted after credentials arrived,
        // which felt like the button ignored the touch.
        if (!TunnelBus.transition(ConnectionState.Connecting(center.key))) {
            TunnelBus.force(ConnectionState.Connecting(center.key))
        }
        viewModelScope.launch {
            try {
                val creds = repository.getCredentials(session.authHash)
                // User may have tapped disconnect while credentials
                // were loading; never start a tunnel they cancelled.
                val current = connection.value
                if (current !is ConnectionState.Connecting &&
                    current !is ConnectionState.Probing
                ) return@launch
                tunnel.connect(center, creds, state.allowLan)
                val recent = (listOf(center.key) + state.recent).distinct().take(8)
                store.recent = recent
                _state.update { it.copy(recent = recent, error = null) }
            } catch (e: Exception) {
                TunnelBus.force(ConnectionState.Failed(center.key, friendlyError(e)))
            } finally {
                actionInFlight.set(false)
            }
        }
        return false
    }

    fun disconnect() {
        val conn = connection.value
        if (conn is ConnectionState.Disconnected || conn is ConnectionState.Disconnecting) return
        // Instant feedback in the tap's own frame; the service tears
        // the tunnel down asynchronously behind this state.
        val key = when (conn) {
            is ConnectionState.Connected -> conn.centerKey
            is ConnectionState.Connecting -> conn.centerKey
            is ConnectionState.Probing -> conn.centerKey
            is ConnectionState.Failed -> conn.centerKey
            is ConnectionState.Reconnecting -> conn.centerKey
            else -> null
        }
        if (!TunnelBus.transition(ConnectionState.Disconnecting(key))) {
            TunnelBus.force(ConnectionState.Disconnecting(key))
        }
        tunnel.disconnect()
    }

    fun signOut() {
        val session = _state.value.session
        disconnect()
        viewModelScope.launch {
            if (session != null && !fakeMode) {
                runCatching { repository.deleteSession(session.authHash) }
            }
            store.clearSecretsAndCaches()
            TunnelBus.force(ConnectionState.Disconnected)
            _state.update {
                UiState(
                    lang = it.lang,
                    favorites = it.favorites,
                    allowLan = it.allowLan,
                    screen = Screen.LOGIN,
                )
            }
        }
    }

    /**
     * Clear Persian (or English) message for the user. Server messages
     * are mapped to known meanings; unknown ones are shown redacted
     * and truncated, never with credentials or tokens.
     */
    private fun friendlyError(e: Exception): String {
        val raw = Redact.text(e.message ?: e.javaClass.simpleName)
        val lower = raw.lowercase()
        val fa = _state.value.lang == "fa"
        fun pick(faText: String, enText: String) = if (fa) faText else enText
        return when {
            "captcha" in lower -> pick(
                "کپچا درست حل نشد؛ دوباره تلاش کن.",
                "Captcha was not accepted; try again.",
            )
            "2fa" in lower || "two" in lower && "factor" in lower -> pick(
                "کد تأیید دومرحله‌ای درست نیست.",
                "The two-factor code is incorrect.",
            )
            "password" in lower || "credential" in lower ||
                "username" in lower && "invalid" in lower -> pick(
                "نام کاربری یا رمز عبور درست نیست.",
                "Username or password is incorrect.",
            )
            "session hash" in lower -> pick(
                "پاسخ سرور برای نشست قابل خواندن نبود؛ دوباره وارد شو.",
                "The server session response could not be read; sign in again.",
            )
            e is ApiException.Network || "network" in lower ||
                "failed" in lower && "request" in lower -> pick(
                "ارتباط با سرور برقرار نشد؛ اینترنت را چک کن و دوباره تلاش کن.",
                "Could not reach the server; check your connection and retry.",
            )
            else -> pick("خطا: ", "Error: ") + raw.take(200)
        }
    }
}
