package app.windbro

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
    val aetherEnabled: Boolean = true,
    val loadingServers: Boolean = false,
    val pinging: Boolean = false,
    val loggingIn: Boolean = false,
    val error: String? = null,
    val loginErrorKind: LoginErrorKind? = null,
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
            aetherEnabled = store.aetherEnabled,
            selectedKey = store.loadSelected()?.key,
        )
    )
    val state: StateFlow<UiState> = _state.asStateFlow()
    val connection: StateFlow<ConnectionState> = TunnelBus.state

    private var connectJob: Job? = null
    private var pingJob: Job? = null
    private var pingGeneration = 0L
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

    fun setAetherEnabled(enabled: Boolean) {
        store.aetherEnabled = enabled
        _state.update { it.copy(aetherEnabled = enabled) }
    }

    fun navigate(screen: Screen) {
        _state.update { it.copy(screen = screen, error = null) }
        if (screen == Screen.SETTINGS) {
            _state.update { it.copy(diagnostics = store.readDiagnostics()) }
        }
    }

    fun setSearch(query: String) = _state.update { it.copy(search = query) }

    /** Selecting a server NEVER connects by itself (beta.8); the
     *  explicit connect button / power button does that. The choice
     *  is persisted so the QS tile can use the last selected server. */
    fun select(center: DataCenter) {
        if (!fakeMode) store.saveSelected(center)
        _state.update { it.copy(selectedKey = center.key) }
    }

    fun toggleFavorite(center: DataCenter) {
        val current = _state.value.favorites
        val next = if (center.key in current) current - center.key else current + center.key
        store.favorites = next
        _state.update { it.copy(favorites = next) }
    }

    fun login(username: String, password: String, twoFactor: String) {
        if (_state.value.loggingIn) return
        _state.update {
            it.copy(loggingIn = true, error = null, loginErrorKind = null, captcha = null)
        }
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
                    it.copy(
                        loggingIn = false,
                        error = friendlyError(e),
                        loginErrorKind = ErrorClassifier.classify(e),
                    )
                }
            }
        }
    }

    fun submitCaptcha(solution: Int, trailX: List<Int>, trailY: List<Int>) {
        if (_state.value.loggingIn) return
        _state.update { it.copy(loggingIn = true, error = null, loginErrorKind = null) }
        viewModelScope.launch {
            finishLogin(solution, trailX, trailY)
        }
    }

    /** Manual "fresh captcha" while staying on the captcha step. */
    fun refreshCaptcha() {
        if (_state.value.loggingIn || pendingUsername.isEmpty()) return
        _state.update { it.copy(loggingIn = true, error = null, loginErrorKind = null) }
        viewModelScope.launch {
            runCatching { repository.requestAuthToken(pendingUsername, pendingPassword) }
                .onSuccess { auth ->
                    pendingToken = auth.token
                    _state.update {
                        it.copy(captcha = auth.captcha, loggingIn = false)
                    }
                    if (auth.captcha == null) {
                        finishLogin(captchaSolution = null, trailX = null, trailY = null)
                    }
                }
                .onFailure { throwable ->
                    val e = throwable as? Exception
                        ?: ApiException.Network(throwable.message ?: "request failed")
                    _state.update {
                        it.copy(
                            loggingIn = false, error = friendlyError(e),
                            loginErrorKind = ErrorClassifier.classify(e),
                        )
                    }
                }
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
                    loginErrorKind = null,
                )
            }
            loadServers(session)
        } catch (e: Exception) {
            val kind = ErrorClassifier.classify(e)
            when (ErrorClassifier.loginRecovery(kind)) {
                ErrorClassifier.LoginRecovery.FRESH_CAPTCHA -> {
                    // Wrong solve: stay on the captcha step and bring a
                    // fresh challenge; never bounce to the first screen
                    // and never lose the typed credentials.
                    val fresh = runCatching {
                        repository.requestAuthToken(pendingUsername, pendingPassword)
                    }.getOrNull()
                    if (fresh?.captcha != null) {
                        pendingToken = fresh.token
                        _state.update {
                            it.copy(
                                loggingIn = false, captcha = fresh.captcha,
                                error = friendlyError(e), loginErrorKind = kind,
                            )
                        }
                    } else {
                        // Server no longer wants a captcha: back to the
                        // form (fields keep their values) with the error.
                        _state.update {
                            it.copy(
                                loggingIn = false, captcha = null,
                                error = friendlyError(e), loginErrorKind = kind,
                            )
                        }
                    }
                }
                ErrorClassifier.LoginRecovery.SHOW_TWO_FACTOR_FIELD -> {
                    // Wrong 2FA code: show/highlight the 2FA field; the
                    // typed username/password stay exactly as they are.
                    _state.update {
                        it.copy(
                            loggingIn = false, captcha = null,
                            error = friendlyError(e), loginErrorKind = kind,
                        )
                    }
                }
                ErrorClassifier.LoginRecovery.BACK_TO_FORM -> {
                    clearPending()
                    _state.update {
                        it.copy(
                            loggingIn = false, captcha = null,
                            error = friendlyError(e), loginErrorKind = kind,
                        )
                    }
                }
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
                // Free servers first for a free account, Pro after.
                val centers = ServerOrdering.orderForAccount(
                    repository.getServerList(active), active.isPremium,
                )
                _state.update { state ->
                    val selected = state.selectedKey
                        ?.takeIf { key -> centers.any { it.key == key } }
                        ?: ServerOrdering.defaultSelection(centers, active.isPremium)?.key
                    state.copy(
                        centers = centers,
                        loadingServers = false,
                        selectedKey = selected,
                    )
                }
                if (!fakeMode) {
                    _state.value.selected?.let { store.saveSelected(it) }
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
        val generation = ++pingGeneration
        _state.update { it.copy(pinging = true) }
        pingJob = viewModelScope.launch {
            try {
                if (fakeMode) {
                    val results = centers.associate {
                        it.key to (20L + (it.key.hashCode() and 0x3F))
                    }
                    if (generation == pingGeneration) {
                        _state.update { it.copy(pings = results) }
                    }
                } else {
                    // Bounded parallel + per-host timeout inside Ping;
                    // results land progressively, UI never locks.
                    Ping.pingAll(centers) { key, result ->
                        if (generation == pingGeneration) {
                            _state.update { it.copy(pings = it.pings + (key to result)) }
                        }
                    }
                }
            } finally {
                if (generation == pingGeneration) {
                    _state.update { it.copy(pinging = false) }
                }
            }
        }
    }

    fun selectFastest() {
        val state = _state.value
        Ping.fastest(state.centers, state.pings)?.let { select(it) }
    }

    /**
     * Explicit connect (power button / connect button / tile path in
     * the app). Non-blocking and cancellable: returns immediately,
     * shows Connecting in the tap's own frame, and a disconnect at any
     * moment wins via the epoch guard. Returns true when VPN
     * permission must be requested first.
     */
    fun connect(needsPermission: Boolean): Boolean {
        val state = _state.value
        val center = state.selected ?: return false
        val session = state.session ?: return false
        when (connection.value) {
            is ConnectionState.Connected,
            is ConnectionState.Connecting,
            is ConnectionState.Probing,
            is ConnectionState.Reconnecting,
            // Disconnect is already winning; an extra tap must not
            // flip it back on. Once it settles off, tap again.
            is ConnectionState.Disconnecting -> return false
            is ConnectionState.Disconnected, is ConnectionState.Failed -> Unit
        }
        if (needsPermission) return true
        val epoch = TunnelBus.beginAttempt()
        if (!TunnelBus.transition(ConnectionState.Connecting(center.key))) {
            TunnelBus.force(ConnectionState.Connecting(center.key))
        }
        connectJob?.cancel()
        connectJob = viewModelScope.launch {
            try {
                val creds = repository.getCredentials(session.authHash)
                // Disconnect (or a newer attempt) while credentials
                // were loading wins: never start a cancelled tunnel.
                if (!TunnelBus.isCurrent(epoch)) return@launch
                tunnel.connect(center, creds, state.allowLan, state.aetherEnabled)
                val recent = (listOf(center.key) + state.recent).distinct().take(8)
                store.recent = recent
                if (!fakeMode) store.saveSelected(center)
                _state.update { it.copy(recent = recent, error = null) }
            } catch (e: Exception) {
                if (TunnelBus.isCurrent(epoch)) {
                    TunnelBus.force(ConnectionState.Failed(center.key, friendlyError(e)))
                }
            }
        }
        return false
    }

    /** Disconnect always wins, even mid-connect: invalidate the epoch
     *  first, cancel the credential fetch, then tear the tunnel down.
     *  Instant feedback in the tap's own frame. */
    fun disconnect() {
        val conn = connection.value
        if (conn is ConnectionState.Disconnected ||
            conn is ConnectionState.Disconnecting
        ) return
        TunnelBus.invalidate()
        connectJob?.cancel()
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
        TunnelBus.invalidate()
        pingJob?.cancel()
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
                    aetherEnabled = it.aetherEnabled,
                    screen = Screen.LOGIN,
                )
            }
        }
    }

    /** Clear Persian (or English) message; see [ErrorClassifier]. */
    private fun friendlyError(e: Exception): String =
        ErrorClassifier.friendly(e, _state.value.lang)
}
