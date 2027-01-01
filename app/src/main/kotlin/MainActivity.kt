package app.windbro

import android.Manifest
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val fakeMode = intent?.getBooleanExtra(EXTRA_FAKE, false) == true
        // Initialize before first composition so a fast tap can never race
        // the fake/real repository selection or session restore.
        val vm = androidx.lifecycle.ViewModelProvider(this)[AppViewModel::class.java]
        vm.init(fakeMode)
        setContent {
            val state by vm.state.collectAsState()
            val connection by vm.connection.collectAsState()

            val vpnPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { result ->
                if (result.resultCode == RESULT_OK) {
                    vm.connect(needsPermission = false)
                }
            }

            BackHandler(enabled = state.screen != Screen.MAIN) {
                vm.navigate(Screen.MAIN)
            }

            WindBroTheme(lang = state.lang) {
                WindBroApp(
                    state = state,
                    connection = connection,
                    onLogin = vm::login,
                    onCaptchaSubmit = vm::submitCaptcha,
                    onCaptchaRefresh = vm::refreshCaptcha,
                    onConnectToggle = {
                        when (connection) {
                            is ConnectionState.Connected,
                            is ConnectionState.Connecting,
                            is ConnectionState.Probing,
                            is ConnectionState.Reconnecting -> vm.disconnect()
                            else -> {
                                if (!fakeMode && Build.VERSION.SDK_INT >= 33 &&
                                    ContextCompat.checkSelfPermission(
                                        this@MainActivity,
                                        Manifest.permission.POST_NOTIFICATIONS,
                                    ) != PackageManager.PERMISSION_GRANTED
                                ) {
                                    requestPermissions(
                                        arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7
                                    )
                                }
                                val prepare = if (fakeMode) null else VpnService.prepare(this)
                                if (prepare != null) {
                                    vpnPermissionLauncher.launch(prepare)
                                } else {
                                    vm.connect(needsPermission = false)
                                }
                            }
                        }
                    },
                    onNavigate = vm::navigate,
                    onSearch = vm::setSearch,
                    onSelect = vm::select,
                    onToggleFavorite = vm::toggleFavorite,
                    onPingAll = vm::pingAll,
                    onFastest = vm::selectFastest,
                    onRetryServers = { vm.loadServers() },
                    onLanguage = vm::setLanguage,
                    onAllowLan = vm::setAllowLan,
                    onWindscribeCombined = vm::setWindscribeCombined,
                    onAetherCombinedWindscribe = vm::setAetherCombinedWindscribe,
                    onTab = vm::setTab,
                    onSignOut = vm::signOut,
                    onProtocol = vm::setAetherProtocol,
                    onWgStrong = vm::setWgStrong,
                    onScanMode = vm::setScanMode,
                    onScanStart = vm::startScan,
                    onScanCancel = vm::cancelScan,
                    onUseEndpoint = vm::useEndpoint,
                    onClearEndpoint = vm::clearEndpoint,
                    onQualityStart = vm::startQualityCheck,
                    onQualityCancel = vm::cancelQualityCheck,
                    onQualityApply = vm::applyQualityRecommendation,
                )
            }
        }
    }

    companion object {
        const val EXTRA_FAKE = "windbro.fake"
    }
}
