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

enum class Screen { MAIN, SERVERS, SETTINGS }

data class UiState(
    val screen: Screen = Screen.MAIN,
    /** Active client tab; Aether is the default client (beta.12). */
    val tab: ClientTab = ClientTab.AETHER,
    val lang: String = "fa",
    val session: SessionInfo? = null,
    val centers: List<DataCenter> = emptyList(),
    val pings: Map<String, Long?> = emptyMap(),
    val selectedKey: String? = null,
    val search: String = "",
    val favorites: Set<String> = emptySet(),
    val recent: List<String> = emptyList(),
    val allowLan: Boolean = false,
    val windscribeCombined: Boolean = true,
    /** beta.17 reverse combination switch (Aether tab, only shown
     *  after a Windscribe account is signed in). Default off. */
    val aetherCombinedWindscribe: Boolean = false,
    val loadingServers: Boolean = false,
    val pinging: Boolean = false,
    val loggingIn: Boolean = false,
    val error: String? = null,
    val loginErrorKind: LoginErrorKind? = null,
    val captcha: CaptchaChallenge? = null,
    val diagnostics: String = "",
    // beta.14: Aether protocol + endpoint scanner
    val aetherProtocol: AetherProtocol = AetherProtocol.MASQUE_H2,
    val scanMode: AetherScanMode = AetherScanMode.TURBO,
    val scanning: Boolean = false,
    val scanLog: List<String> = emptyList(),
    val scanResults: List<ScanResult> = emptyList(),
    val scanError: String? = null,
    val savedEndpoint: String? = null,
    val savedEndpointProtocol: AetherProtocol? = null,
    val savedEndpointRttMs: Double = 0.0,
    // beta.15: strong WireGuard switch (default on)
    val wgStrong: Boolean = true,
    // beta.19: internet quality check (Settings)
    val qualityRunning: Boolean = false,
    val qualityProgress: String? = null,
    val qualityReport: QualityReport? = null,
    val qualityError: String? = null,
    val qualityApplied: Boolean = false,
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
            tab = store.activeTab,
            lang = store.language,
            favorites = store.favorites,
            recent = store.recent,
            allowLan = store.allowLan,
            windscribeCombined = store.windscribeCombined,
            aetherCombinedWindscribe = store.aetherCombinedWindscribe,
            selectedKey = store.loadSelected()?.key,
            aetherProtocol = store.aetherProtocol,
            scanMode = store.aetherScanMode,
            savedEndpoint = store.savedEndpoint,
            savedEndpointProtocol = store.savedEndpointProtocol,
            savedEndpointRttMs = store.savedEndpointRttMs,
            wgStrong = store.wgStrong,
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
                // Session restored for the Windscribe tab; the app
                // still opens on the remembered tab (Aether default).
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

    fun setWindscribeCombined(enabled: Boolean) {
        store.windscribeCombined = enabled
        _state.update { it.copy(windscribeCombined = enabled) }
    }

    /** Reverse combination switch (beta.17): Aether first, then
     *  Windscribe on top. Persisted; applies to the next Aether-tab
     *  connect and never touches a live tunnel. */
    fun setAetherCombinedWindscribe(enabled: Boolean) {
        if (!fakeMode) store.aetherCombinedWindscribe = enabled
        _state.update { it.copy(aetherCombinedWindscribe = enabled) }
    }

    /** Pick the Aether protocol (beta.14). Persisted; the next
     *  connect uses exactly this protocol. Changing it never
     *  touches a live tunnel (the UI locks the selector then). */
    fun setAetherProtocol(protocol: AetherProtocol) {
        if (_state.value.scanning) cancelScan()
        if (!fakeMode) store.aetherProtocol = protocol
        _state.update { it.copy(aetherProtocol = protocol, scanError = null) }
    }

    /** Strong WireGuard switch (beta.15). Persisted; applies to
     *  the next WireGuard connect, never touches a live tunnel. */
    fun setWgStrong(enabled: Boolean) {
        if (!fakeMode) store.wgStrong = enabled
        _state.update { it.copy(wgStrong = enabled) }
    }

    fun setScanMode(mode: AetherScanMode) {
        if (!fakeMode) store.aetherScanMode = mode
        _state.update { it.copy(scanMode = mode) }
    }

    private var scanJob: Job? = null
    @Volatile private var activeScanner: EndpointScanner? = null

    /**
     * Run the core endpoint scanner for the selected protocol.
     * Blocked while any tunnel is live/connecting: a scan inside a
     * live tunnel would measure the tunnel, not the network.
     */
    fun startScan() {
        val state = _state.value
        if (state.scanning) return
        when (connection.value) {
            is ConnectionState.Connected, is ConnectionState.Connecting,
            is ConnectionState.Probing, is ConnectionState.Reconnecting,
            is ConnectionState.Disconnecting -> {
                _state.update {
                    it.copy(scanError = stringsFor(it.lang).scanBlockedConnected)
                }
                return
            }
            is ConnectionState.Disconnected, is ConnectionState.Failed -> Unit
        }
        _state.update {
            it.copy(scanning = true, scanLog = emptyList(),
                scanResults = emptyList(), scanError = null)
        }
        if (fakeMode) {
            // Emulator UI test only: sample log + results, no network.
            scanJob = viewModelScope.launch {
                val samples = listOf(
                    ScanResult("162.159.198.2:443", 42.0),
                    ScanResult("162.159.192.1:443", 57.0, best = true),
                    ScanResult("188.114.96.1:443", 71.0),
                )
                _state.update {
                    it.copy(scanLog = listOf(
                        "scan start protocol=${state.aetherProtocol.key} mode=${state.scanMode.key}",
                        "[+] candidate ok 162.159.198.2:443 rtt=42.0ms",
                        "[+] candidate ok 162.159.192.1:443 rtt=57.0ms",
                        "[+] best gateway 162.159.192.1:443 rtt=57.0ms",
                    ))
                }
                kotlinx.coroutines.delay(400)
                _state.update {
                    it.copy(
                        scanning = false,
                        scanResults = AetherPolicy.mergeScanResults(samples),
                    )
                }
            }
            return
        }
        val protocol = state.aetherProtocol
        val mode = state.scanMode
        scanJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val scanner = EndpointScanner(
                context = getApplication(),
                onLog = { line ->
                    _state.update {
                        it.copy(scanLog = (it.scanLog + line).takeLast(160))
                    }
                },
                onResult = { result ->
                    _state.update {
                        it.copy(
                            scanResults = AetherPolicy.mergeScanResults(
                                it.scanResults + result
                            )
                        )
                    }
                },
            )
            activeScanner = scanner
            try {
                val results = scanner.scan(protocol, mode)
                // Save the list for strong-WG rotation; this does
                // NOT make any endpoint "manual" -- only picking
                // one below does, so auto-scan keeps its rule.
                if (results.isNotEmpty()) {
                    store.saveScanEndpoints(
                        protocol, results.map { it.endpoint },
                    )
                }
                _state.update {
                    it.copy(
                        scanning = false,
                        scanResults = results,
                        scanError = if (results.isEmpty()) {
                            stringsFor(it.lang).scanNoResults
                        } else {
                            null
                        },
                    )
                }
            } catch (e: AetherCancelled) {
                _state.update { it.copy(scanning = false) }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        scanning = false,
                        scanError = stringsFor(it.lang).scanFailed + ": " +
                            (e.message ?: e.javaClass.simpleName),
                    )
                }
            } finally {
                if (activeScanner === scanner) activeScanner = null
            }
        }
    }

    fun cancelScan() {
        activeScanner?.cancel()
        scanJob?.cancel()
        _state.update { it.copy(scanning = false) }
    }

    /** Save a scanned endpoint: the next connect with the same
     *  protocol pins exactly this IP. */
    fun useEndpoint(result: ScanResult) {
        val protocol = _state.value.aetherProtocol
        if (!fakeMode) {
            store.saveEndpoint(protocol, result.endpoint, result.rttMs)
            // Keep the full list too, manual endpoint first, so
            // strong WireGuard can rotate if the manual one dies.
            val list = listOf(result.endpoint) +
                _state.value.scanResults.map { it.endpoint }
            store.saveScanEndpoints(protocol, list)
        }
        _state.update {
            it.copy(
                savedEndpoint = result.endpoint,
                savedEndpointProtocol = protocol,
                savedEndpointRttMs = result.rttMs,
            )
        }
    }

    private var qualityJob: Job? = null
    @Volatile private var activeQuality: QualityChecker? = null

    /** beta.19 internet quality check. Blocked while connected/
     *  connecting with a clear warning -- it never disconnects a
     *  live tunnel, and measuring inside the tunnel would measure
     *  the tunnel instead of the user's network. */
    fun startQualityCheck() {
        if (_state.value.qualityRunning) return
        when (connection.value) {
            is ConnectionState.Connected, is ConnectionState.Connecting,
            is ConnectionState.Probing, is ConnectionState.Reconnecting,
            is ConnectionState.Disconnecting -> {
                _state.update {
                    it.copy(
                        qualityError = if (it.lang == "en") {
                            "Disconnect first: the quality check measures your " +
                                "raw internet, and it will not cut a live connection."
                        } else {
                            "اول اتصال را قطع کن: بررسی کیفیت، اینترنت خام تو را " +
                                "می‌سنجد و اتصال فعال را قطع نمی‌کند."
                        },
                    )
                }
                return
            }
            is ConnectionState.Disconnected, is ConnectionState.Failed -> Unit
        }
        _state.update {
            it.copy(
                qualityRunning = true, qualityProgress = "dns",
                qualityReport = null, qualityError = null,
                qualityApplied = false,
            )
        }
        if (fakeMode) {
            // Emulator UI test only: deterministic sample report.
            qualityJob = viewModelScope.launch {
                kotlinx.coroutines.delay(400)
                val dns = QualitySample("dns", listOf(38, 44, 41), 5)
                val tcp = QualitySample("tcp", listOf(52, 58, 55, 61, 54), 12)
                val udp = QualitySample("udp", listOf(49, 53, 51), 8)
                val transports = listOf(
                    TransportQuality(
                        AetherProtocol.MASQUE_H2, "162.159.198.2:443", 57.0,
                        3, listOf(443, 8443), 4_000, null,
                        QualityScoring.transportScore(
                            AetherProtocol.MASQUE_H2, 57.0, 3, listOf(443, 8443),
                        ),
                    ),
                    TransportQuality(
                        AetherProtocol.MASQUE_H3, "162.159.192.1:443", 49.0,
                        2, listOf(443), 3_500, null,
                        QualityScoring.transportScore(
                            AetherProtocol.MASQUE_H3, 49.0, 2, listOf(443),
                        ),
                    ),
                    TransportQuality(
                        AetherProtocol.WIREGUARD, null, null, 0,
                        emptyList(), 20_000, "no endpoint answered", 0,
                    ),
                    TransportQuality(
                        AetherProtocol.GOOL, "188.114.96.1:443", 88.0,
                        1, listOf(443), 6_000, null,
                        QualityScoring.transportScore(
                            AetherProtocol.GOOL, 88.0, 1, listOf(443),
                        ),
                    ),
                    TransportQuality(
                        AetherProtocol.MIM, null, null, 0, emptyList(),
                        20_000, "no endpoint answered", 0,
                    ),
                )
                val score = QualityScoring.overallScore(dns, tcp, udp, transports)
                val (gradeFa, gradeEn) = QualityScoring.grade(score)
                val recommended = transports
                    .filter { it.bestEndpoint != null }
                    .maxByOrNull { it.score }
                _state.update {
                    it.copy(
                        qualityRunning = false, qualityProgress = null,
                        qualityReport = QualityReport(
                            dns, tcp, udp, transports, gradeFa, gradeEn,
                            score, recommended,
                            "پینگ TCP ۵۵ms، جیتر ۴ms، از دست رفتن TCP ۰٪. " +
                                "بهترین اتصال روی اینترنت تو: MASQUE HTTP/2.",
                            "TCP ping 55ms. Best: MASQUE HTTP/2.",
                        ),
                    )
                }
            }
            return
        }
        qualityJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val checker = QualityChecker(getApplication()) { step ->
                _state.update { it.copy(qualityProgress = step) }
            }
            activeQuality = checker
            try {
                val report = checker.run()
                // Persist every transport's scan list (not manual),
                // so a later connect can rotate on real data.
                report.transports.forEach { t ->
                    t.bestEndpoint?.let { ep ->
                        store.saveScanEndpoints(t.protocol, listOf(ep))
                    }
                }
                Store(getApplication()).appendDiagnostic(
                    "quality-check score=${report.score} grade=${report.gradeEn} " +
                        "tcpPing=${report.tcp.medianMs} jitter=${report.tcp.jitterMs} " +
                        "tcpLoss=${report.tcp.lossPercent}% udpLoss=${report.udp.lossPercent}% " +
                        "dns=${report.dns.medianMs} recommended=" +
                        "${report.recommended?.protocol?.key}@${report.recommended?.bestEndpoint}"
                )
                _state.update {
                    it.copy(
                        qualityRunning = false, qualityProgress = null,
                        qualityReport = report,
                    )
                }
            } catch (e: AetherCancelled) {
                _state.update {
                    it.copy(qualityRunning = false, qualityProgress = null)
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        qualityRunning = false, qualityProgress = null,
                        qualityError = (if (it.lang == "en") {
                            "Quality check failed: "
                        } else {
                            "بررسی کیفیت ناموفق بود: "
                        }) + (e.message ?: e.javaClass.simpleName),
                    )
                }
            } finally {
                if (activeQuality === checker) activeQuality = null
            }
        }
    }

    fun cancelQualityCheck() {
        activeQuality?.cancel()
        qualityJob?.cancel()
        _state.update { it.copy(qualityRunning = false, qualityProgress = null) }
    }

    /** Apply the quality recommendation: select that protocol and
     *  pin its measured best endpoint (manual priority). The user
     *  can clear the manual endpoint any time to return to
     *  auto-scan on every connect. */
    fun applyQualityRecommendation() {
        val report = _state.value.qualityReport ?: return
        val rec = report.recommended ?: return
        val endpoint = rec.bestEndpoint ?: return
        if (!fakeMode) {
            store.aetherProtocol = rec.protocol
            store.saveEndpoint(rec.protocol, endpoint, rec.bestRttMs ?: 0.0)
            store.saveScanEndpoints(rec.protocol, listOf(endpoint))
        }
        _state.update {
            it.copy(
                aetherProtocol = rec.protocol,
                savedEndpoint = endpoint,
                savedEndpointProtocol = rec.protocol,
                savedEndpointRttMs = rec.bestRttMs ?: 0.0,
                qualityApplied = true,
            )
        }
    }

    fun clearEndpoint() {
        if (!fakeMode) store.clearEndpoint()
        _state.update {
            it.copy(
                savedEndpoint = null,
                savedEndpointProtocol = null,
                savedEndpointRttMs = 0.0,
            )
        }
    }

    /** Switch client tab. beta.19: while a connection is live or
     *  connecting, the opposite tab is locked (dimmed/disabled in
     *  the UI and refused here) until disconnect. When
     *  disconnected, connecting uses the tab you are on. */
    fun setTab(tab: ClientTab) {
        // beta.19 tab lock: while connected/connecting on one tab
        // the opposite tab cannot be entered until disconnect.
        val lockedTab = when (val c = connection.value) {
            is ConnectionState.Connecting, is ConnectionState.Probing,
            is ConnectionState.Connected, is ConnectionState.Reconnecting,
            is ConnectionState.Disconnecting -> when (
                when (c) {
                    is ConnectionState.Connecting -> c.mode
                    is ConnectionState.Probing -> c.mode
                    is ConnectionState.Connected -> c.mode
                    is ConnectionState.Reconnecting -> c.mode
                    else -> null
                }
            ) {
                TunnelMode.AETHER_ONLY, TunnelMode.AETHER_WINDSCRIBE ->
                    ClientTab.AETHER
                TunnelMode.WINDSCRIBE_TCP, TunnelMode.WINDSCRIBE_AETHER ->
                    ClientTab.WINDSCRIBE
                null -> null
            }
            else -> null
        }
        if (lockedTab != null && tab != lockedTab) return
        if (!fakeMode) store.activeTab = tab
        _state.update { it.copy(tab = tab, error = null) }
        if (tab == ClientTab.WINDSCRIBE && _state.value.session != null &&
            _state.value.centers.isEmpty() && !_state.value.loadingServers
        ) {
            loadServers()
        }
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
            if (!fakeMode) store.activeTab = ClientTab.WINDSCRIBE
            _state.update {
                it.copy(
                    session = session, screen = Screen.MAIN,
                    tab = ClientTab.WINDSCRIBE,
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
        when (connection.value) {
            is ConnectionState.Connected,
            is ConnectionState.Connecting,
            is ConnectionState.Probing,
            is ConnectionState.Reconnecting,
            is ConnectionState.Disconnecting -> return false
            is ConnectionState.Disconnected, is ConnectionState.Failed -> Unit
        }
        // The tab you are on is the client that connects.
        if (state.tab == ClientTab.AETHER) {
            // Reverse combination (beta.17): only when the switch
            // is on AND a Windscribe account is signed in with a
            // selected server. Aether connects first with the
            // selected protocol, then Windscribe rides on top;
            // final exit is Windscribe. Without an account the
            // switch is not even shown and this path is unreachable.
            val reverseCenter = state.selected
            val reverseSession = state.session
            if (state.aetherCombinedWindscribe &&
                reverseCenter != null && reverseSession != null
            ) {
                if (needsPermission) return true
                val epoch = TunnelBus.beginAttempt()
                if (!TunnelBus.transition(
                        ConnectionState.Connecting(
                            reverseCenter.key, TunnelMode.AETHER_WINDSCRIBE,
                        )
                    )
                ) {
                    TunnelBus.force(
                        ConnectionState.Connecting(
                            reverseCenter.key, TunnelMode.AETHER_WINDSCRIBE,
                        )
                    )
                }
                connectJob?.cancel()
                // beta.18 root-cause fix: do NOT fetch Windscribe
                // credentials here. beta.17 fetched them on the raw
                // network BEFORE Aether started, so on a filtered
                // network the first leg never even began. The
                // service now starts Aether first and fetches the
                // credentials through it; only the session hash is
                // handed over, in memory.
                if (TunnelBus.isCurrent(epoch)) {
                    tunnel.connectAetherWindscribe(
                        reverseCenter, reverseSession.authHash, state.allowLan,
                    )
                }
                val recent = (listOf(reverseCenter.key) + state.recent)
                    .distinct().take(8)
                store.recent = recent
                if (!fakeMode) store.saveSelected(reverseCenter)
                _state.update { it.copy(recent = recent, error = null) }
                return false
            }
            if (needsPermission) return true
            val epoch = TunnelBus.beginAttempt()
            if (!TunnelBus.transition(
                    ConnectionState.Connecting(AETHER_CENTER_KEY, TunnelMode.AETHER_ONLY)
                )
            ) {
                TunnelBus.force(
                    ConnectionState.Connecting(AETHER_CENTER_KEY, TunnelMode.AETHER_ONLY)
                )
            }
            connectJob?.cancel()
            if (TunnelBus.isCurrent(epoch)) {
                tunnel.connectAether(state.allowLan)
            }
            _state.update { it.copy(error = null) }
            return false
        }
        val center = state.selected ?: return false
        val session = state.session ?: return false
        if (needsPermission) return true
        val mode = if (state.windscribeCombined) TunnelMode.WINDSCRIBE_AETHER
        else TunnelMode.WINDSCRIBE_TCP
        val epoch = TunnelBus.beginAttempt()
        if (!TunnelBus.transition(ConnectionState.Connecting(center.key, mode))) {
            TunnelBus.force(ConnectionState.Connecting(center.key, mode))
        }
        connectJob?.cancel()
        connectJob = viewModelScope.launch {
            try {
                val creds = repository.getCredentials(session.authHash)
                if (!TunnelBus.isCurrent(epoch)) return@launch
                tunnel.connectWindscribe(
                    center, creds, state.allowLan, state.windscribeCombined,
                )
                val recent = (listOf(center.key) + state.recent).distinct().take(8)
                store.recent = recent
                if (!fakeMode) store.saveSelected(center)
                _state.update { it.copy(recent = recent, error = null) }
            } catch (e: Exception) {
                if (TunnelBus.isCurrent(epoch)) {
                    TunnelBus.force(
                        ConnectionState.Failed(center.key, friendlyError(e), mode)
                    )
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
        // Signing out of Windscribe must not kill a live Aether-only
        // tunnel: they are independent clients now.
        val conn = connection.value
        val windscribeActive = when (conn) {
            is ConnectionState.Connected -> conn.mode != TunnelMode.AETHER_ONLY
            is ConnectionState.Connecting -> conn.mode != TunnelMode.AETHER_ONLY
            is ConnectionState.Probing -> conn.mode != TunnelMode.AETHER_ONLY
            is ConnectionState.Reconnecting -> conn.mode != TunnelMode.AETHER_ONLY
            else -> false
        }
        if (windscribeActive) {
            disconnect()
            TunnelBus.invalidate()
        }
        pingJob?.cancel()
        viewModelScope.launch {
            if (session != null && !fakeMode) {
                runCatching { repository.deleteSession(session.authHash) }
            }
            store.clearSecretsAndCaches()
            // Reverse combination needs the account; signing out
            // turns its switch off so it can never fire accountless.
            store.aetherCombinedWindscribe = false
            if (windscribeActive) TunnelBus.force(ConnectionState.Disconnected)
            if (!fakeMode) store.activeTab = ClientTab.WINDSCRIBE
            _state.update {
                UiState(
                    tab = ClientTab.WINDSCRIBE,
                    lang = it.lang,
                    favorites = it.favorites,
                    allowLan = it.allowLan,
                    windscribeCombined = it.windscribeCombined,
                    aetherCombinedWindscribe = false,
                    screen = Screen.MAIN,
                )
            }
        }
    }

    /** Clear Persian (or English) message; see [ErrorClassifier]. */
    private fun friendlyError(e: Exception): String =
        ErrorClassifier.friendly(e, _state.value.lang)
}
