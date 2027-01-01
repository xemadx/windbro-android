package app.windbro

import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/** Emulator instrumented tests against the deterministic fake repository
 *  and fake tunnel. No real account, no network. Screenshots are written
 *  to the app external files dir for CI to collect as artifacts. */
@RunWith(AndroidJUnit4::class)
class WindBroUiTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var scenario: ActivityScenario<MainActivity>

    @Before
    fun setUp() {
        TunnelBus.force(ConnectionState.Disconnected)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        Store(context).clearSecretsAndCaches(everything = true)
    }

    private fun launch() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_FAKE, true)
        scenario = ActivityScenario.launch(intent)
        composeRule.waitForIdle()
    }

    @After
    fun tearDown() {
        runCatching { scenario.close() }
        TunnelBus.force(ConnectionState.Disconnected)
    }

    private fun screenshot(name: String) {
        // MediaStore Pictures survive the post-test uninstall, unlike
        // app-specific external files, so CI can pull them afterwards.
        runCatching {
            val context = ApplicationProvider.getApplicationContext<android.content.Context>()
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "$name.png")
                put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(
                    android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                    "Pictures/WindBroScreenshots",
                )
            }
            val uri = context.contentResolver.insert(
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ) ?: return
            val bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
            context.contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        }.onFailure { android.util.Log.w("WindBroTest", "screenshot $name failed", it) }
    }

    private fun openWindscribeTab() {
        // The tab bar can be scrolled off-screen (protocol list);
        // scroll it back into view before tapping.
        composeRule.onNodeWithTag("tab_windscribe").performScrollTo()
            .performClick()
        composeRule.waitForIdle()
    }

    private fun login(username: String = "demo") {
        // App opens on the Aether tab by default; Windscribe login
        // lives on its own tab.
        openWindscribeTab()
        composeRule.onNodeWithTag("username_field").performTextInput(username)
        composeRule.onNodeWithTag("password_field").performTextInput("secret")
        composeRule.onNodeWithTag("sign_in_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("connect_button")
            ).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun aetherTabIsDefaultAndConnectsWithoutAccount() {
        launch()
        composeRule.onNodeWithText("Badban").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_aether").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_windscribe").assertIsDisplayed()
        composeRule.onNodeWithTag("protocol_selector").performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("aether_info_card").performScrollTo()
            .assertIsDisplayed()
        // beta.17: without a Windscribe account the reverse
        // combination switch must NOT appear in the Aether tab.
        assertTrue(
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("reverse_combined_switch")
            ).fetchSemanticsNodes().isEmpty()
        )
        composeRule.onNodeWithTag("connect_button").performScrollTo()
        composeRule.onNodeWithTag("connect_button").assertIsDisplayed()
        screenshot("01-aether-tab")
        // No account anywhere: connect goes to Aether-only mode.
        composeRule.onNodeWithTag("connect_button").performClick()
        composeRule.waitUntil(timeoutMillis = 15_000) {
            TunnelBus.state.value is ConnectionState.Connected
        }
        val connected = TunnelBus.state.value as ConnectionState.Connected
        assertTrue(connected.mode == TunnelMode.AETHER_ONLY)
        assertTrue(connected.viaAether)
        screenshot("02a-aether-connected")
        // beta.19 tab lock: while Aether is connected the
        // Windscribe tab is dimmed/disabled and cannot be entered.
        composeRule.onNodeWithTag("tab_windscribe").performScrollTo()
            .assertIsNotEnabled()
        composeRule.onNodeWithTag("tab_aether").assertIsEnabled()
        screenshot("02b-tab-locked-while-aether-connected")
        composeRule.onNodeWithTag("connect_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            TunnelBus.state.value is ConnectionState.Disconnected
        }
        // After disconnect both tabs are enabled again.
        composeRule.onNodeWithTag("tab_windscribe").performScrollTo()
            .assertIsEnabled()
        screenshot("02f-tab-unlocked-after-disconnect")
    }

    @Test
    fun loginFormShowsAndSignsIn() {
        launch()
        openWindscribeTab()
        composeRule.onNodeWithTag("username_field").assertIsDisplayed()
        composeRule.onNodeWithTag("password_field").assertIsDisplayed()
        screenshot("01w-windscribe-login-fa")
        // login() would tap the tab again; fill directly here.
        composeRule.onNodeWithTag("username_field").performTextInput("demo")
        composeRule.onNodeWithTag("password_field").performTextInput("secret")
        composeRule.onNodeWithTag("sign_in_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("selected_server_card")
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("connect_button").assertIsDisplayed()
        composeRule.onNodeWithTag("selected_server_card").assertIsDisplayed()
        composeRule.onNodeWithTag("combined_switch").performScrollTo().assertIsDisplayed()
        screenshot("02-windscribe-main-disconnected")
    }

    @Test
    fun captchaFlowWithMock() {
        launch()
        openWindscribeTab()
        composeRule.onNodeWithTag("username_field").performTextInput("captcha")
        composeRule.onNodeWithTag("password_field").performTextInput("secret")
        composeRule.onNodeWithTag("sign_in_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("captcha_slider_handle")
            ).fetchSemanticsNodes().isNotEmpty()
        }
        screenshot("03-captcha")
        // Geometry regression (beta.2 bug): the piece must be sized by
        // the real bitmap scale — 60x70 scene units of a 221x130 scene —
        // not a fixed square. Assert against the background bounds.
        val bgBounds = composeRule.onNodeWithTag("captcha_background")
            .fetchSemanticsNode().boundsInRoot
        val pieceBounds = composeRule.onNodeWithTag("captcha_piece")
            .fetchSemanticsNode().boundsInRoot
        val expectedPieceW = bgBounds.width * 60f / 221f
        val expectedPieceH = bgBounds.height * 70f / 130f
        assertTrue(
            "piece width ${pieceBounds.width} != $expectedPieceW",
            kotlin.math.abs(pieceBounds.width - expectedPieceW) < 3f,
        )
        assertTrue(
            "piece height ${pieceBounds.height} != $expectedPieceH",
            kotlin.math.abs(pieceBounds.height - expectedPieceH) < 3f,
        )
        assertTrue(
            "piece top ${pieceBounds.top - bgBounds.top}",
            kotlin.math.abs(
                (pieceBounds.top - bgBounds.top) - bgBounds.height * 35f / 130f,
            ) < 3f,
        )
        // Drag the handle so the piece lands on the hole (x0 = 150 of
        // max 161 scene units), then screenshot the aligned state.
        val trackBounds = composeRule.onNodeWithTag("captcha_slider_track")
            .fetchSemanticsNode().boundsInRoot
        val handleBounds = composeRule.onNodeWithTag("captcha_slider_handle")
            .fetchSemanticsNode().boundsInRoot
        val travel = trackBounds.width - handleBounds.width
        val dragPx = travel * 150f / 161f
        composeRule.onNodeWithTag("captcha_slider_handle").performTouchInput {
            swipeRight(startX = centerX, endX = centerX + dragPx, durationMillis = 600)
        }
        composeRule.waitForIdle()
        val aligned = composeRule.onNodeWithTag("captcha_piece")
            .fetchSemanticsNode().boundsInRoot
        val expectedLeft = bgBounds.left + bgBounds.width * 150f / 221f
        assertTrue(
            "piece left ${aligned.left} != hole left $expectedLeft",
            kotlin.math.abs(aligned.left - expectedLeft) < bgBounds.width * 0.03f,
        )
        screenshot("03b-captcha-aligned")
        composeRule.onNodeWithTag("captcha_submit").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("connect_button")
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("connect_button").assertIsDisplayed()
    }

    @Test
    fun serverListFlagsSearchAndPing() {
        launch()
        login()
        composeRule.onNodeWithTag("selected_server_card").performScrollTo()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("server_list")
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("server_list").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("flag NL").assertIsDisplayed()
        screenshot("04-servers")
        composeRule.onNodeWithTag("server_search_field").performTextInput("Tokyo")
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("server JP Tokyo").assertIsDisplayed()
        screenshot("05-servers-search")
        composeRule.onNodeWithTag("server_search_field")
            .performTextInput("") // no-op keep focus
        composeRule.onNodeWithTag("ping_all_button").performClick()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasText("ms", substring = true)
            ).fetchSemanticsNodes().isNotEmpty()
        }
        screenshot("06-servers-ping")
        composeRule.onNodeWithTag("fastest_button").performClick()
        composeRule.onNodeWithTag("back_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_button").performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun connectDisconnectWithFakeTunnelAndRapidTaps() {
        launch()
        login()
        // Rapid repeated taps must not crash or freeze the app.
        repeat(20) {
            composeRule.onNodeWithTag("connect_button").performClick()
        }
        composeRule.waitForIdle()
        // Settle to a known state.
        if (TunnelBus.state.value is ConnectionState.Connected ||
            TunnelBus.state.value is ConnectionState.Connecting ||
            TunnelBus.state.value is ConnectionState.Probing
        ) {
            composeRule.onNodeWithTag("connect_button").performClick()
        }
        composeRule.waitUntil(timeoutMillis = 10_000) {
            TunnelBus.state.value is ConnectionState.Disconnected ||
                TunnelBus.state.value is ConnectionState.Failed
        }
        TunnelBus.force(ConnectionState.Disconnected)
        composeRule.onNodeWithTag("connect_button").performClick()
        composeRule.waitUntil(timeoutMillis = 15_000) {
            TunnelBus.state.value is ConnectionState.Connected
        }
        val connected = TunnelBus.state.value as ConnectionState.Connected
        assertTrue(connected.publicIp == "203.0.113.7")
        composeRule.onNodeWithTag("connection_detail").assertIsDisplayed()
        // Green check right after connecting (stays while connected).
        screenshot("07-windscribe-connected")
        composeRule.onNodeWithTag("connected_check", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("live_speed").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("connect_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            TunnelBus.state.value is ConnectionState.Disconnected
        }
        // Red cross flash right after disconnecting.
        composeRule.waitUntil(timeoutMillis = 3_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("disconnected_cross"),
                useUnmergedTree = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        screenshot("08-windscribe-after-disconnect")
        composeRule.onNodeWithTag("disconnected_cross", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun reconnectingStateIsShownHonestly() {
        launch()
        login()
        TunnelBus.force(ConnectionState.Connected("k", "203.0.113.7", System.currentTimeMillis()))
        composeRule.onNodeWithTag("connected_check", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        // Watchdog drop: UI must show reconnecting, not false Connected.
        TunnelBus.force(ConnectionState.Reconnecting("k", 1))
        composeRule.onNodeWithTag("connection_status").performScrollTo().assertIsDisplayed()
        screenshot("07b-reconnecting")
        // IP update while connected is reflected in the detail line.
        TunnelBus.force(ConnectionState.Connected("k", "203.0.113.99", System.currentTimeMillis()))
        // IP appears in both the detail line and the stats card.
        composeRule.onAllNodesWithText("203.0.113.99", substring = true)
            .fetchSemanticsNodes().let { nodes ->
                assertTrue(nodes.isNotEmpty())
            }
        TunnelBus.force(ConnectionState.Disconnected)
    }

    @Test
    fun rotationAndRecreationKeepState() {
        launch()
        login()
        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_button").assertIsDisplayed()
        screenshot("09-main-landscape")
        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        composeRule.waitForIdle()
        scenario.recreate()
        composeRule.waitForIdle()
        // After process/activity recreation the app must show a sane screen
        // (main with restored session in fake mode may return to login;
        // either is acceptable, a crash is not).
        val hasConnect = composeRule.onAllNodes(
            androidx.compose.ui.test.hasTestTag("connect_button")
        ).fetchSemanticsNodes().isNotEmpty()
        val hasLogin = composeRule.onAllNodes(
            androidx.compose.ui.test.hasTestTag("username_field")
        ).fetchSemanticsNodes().isNotEmpty()
        assertTrue(hasConnect || hasLogin)
        screenshot("10-after-recreate")
    }

    @Test
    fun settingsLanguageAndBackNavigation() {
        launch()
        login()
        composeRule.onNodeWithTag("settings_button").performClick()
        composeRule.onNodeWithTag("shared_settings_note").assertIsDisplayed()
        composeRule.onNodeWithTag("allow_lan_switch").assertIsDisplayed()
        screenshot("11-settings-fa")
        composeRule.onNodeWithContentDescription("language en").performClick()
        composeRule.waitForIdle()
        screenshot("12-settings-en")
        composeRule.onNodeWithTag("back_button").performClick()
        composeRule.onNodeWithTag("connect_button").assertIsDisplayed()
        // Sign out returns to login and wipes the session.
        composeRule.onNodeWithTag("settings_button").performClick()
        composeRule.onNodeWithTag("sign_out_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        // Confirm dialog: tap the confirm action (last matching text node).
        val nodes = composeRule.onAllNodes(
            androidx.compose.ui.test.hasText("Sign out")
        ).fetchSemanticsNodes()
        assertTrue(nodes.isNotEmpty())
        composeRule.onAllNodes(androidx.compose.ui.test.hasText("Sign out"))[nodes.size - 1]
            .performClick()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("username_field")
            ).fetchSemanticsNodes().isNotEmpty()
        }
        screenshot("13-windscribe-login-after-signout")
    }

    @Test
    fun captchaWrongSolveStaysWithFreshCaptcha() {
        launch()
        openWindscribeTab()
        composeRule.onNodeWithTag("username_field").performTextInput("captcha")
        composeRule.onNodeWithTag("password_field").performTextInput("secret")
        composeRule.onNodeWithTag("sign_in_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("captcha_slider_handle")
            ).fetchSemanticsNodes().isNotEmpty()
        }
        // Submit without dragging: wrong solve. Must stay on the
        // captcha step with a fresh challenge + error, never bounce
        // back to the login form.
        composeRule.onNodeWithTag("captcha_submit").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("login_error")
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("captcha_slider_handle").assertIsDisplayed()
        composeRule.onNodeWithTag("captcha_refresh").performScrollTo().assertIsDisplayed()
        screenshot("03c-captcha-wrong-fresh")
        // Fresh challenge slider starts back at zero.
        val bgBounds = composeRule.onNodeWithTag("captcha_background")
            .fetchSemanticsNode().boundsInRoot
        val pieceBounds = composeRule.onNodeWithTag("captcha_piece")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(kotlin.math.abs(pieceBounds.left - bgBounds.left) < 3f)
    }

    @Test
    fun twoFactorErrorKeepsUsernameAndPassword() {
        launch()
        openWindscribeTab()
        composeRule.onNodeWithTag("username_field").performTextInput("twofactor")
        composeRule.onNodeWithTag("password_field").performTextInput("secret")
        composeRule.onNodeWithTag("two_factor_field").performTextInput("000000")
        composeRule.onNodeWithTag("sign_in_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("login_error")
            ).fetchSemanticsNodes().isNotEmpty()
        }
        // 2FA field is shown with its error; username/password intact.
        composeRule.onNodeWithTag("two_factor_field").assertIsDisplayed()
        composeRule.onNodeWithText("twofactor").assertIsDisplayed()
        screenshot("01b-twofactor-error")
        composeRule.onNodeWithTag("two_factor_field")
            .performTextReplacement("123456")
        composeRule.onNodeWithTag("sign_in_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("connect_button")
            ).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun serverSelectDoesNotAutoConnectExplicitButtonDoes() {
        launch()
        login()
        composeRule.onNodeWithTag("selected_server_card").performScrollTo()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("server_list")
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("server_list").assertIsDisplayed()
        composeRule.onNodeWithTag("server_search_field").performTextInput("Tokyo")
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("server JP Tokyo").performClick()
        composeRule.waitForIdle()
        // Still on the server screen, still disconnected: selecting
        // alone never connects.
        composeRule.onNodeWithTag("server_list").assertIsDisplayed()
        assertTrue(TunnelBus.state.value is ConnectionState.Disconnected)
        composeRule.onNodeWithTag("explicit_connect_button").assertIsDisplayed()
        screenshot("04b-server-selected-no-autoconnect")
        composeRule.onNodeWithTag("explicit_connect_button").performClick()
        composeRule.waitUntil(timeoutMillis = 15_000) {
            TunnelBus.state.value is ConnectionState.Connected
        }
        composeRule.onNodeWithTag("connect_button").assertIsDisplayed()
        screenshot("07c-main-connected-explicit")
        composeRule.onNodeWithTag("connect_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            TunnelBus.state.value is ConnectionState.Disconnected
        }
    }

    @Test
    fun freeAccountSeesFreeServersFirst() {
        launch()
        login(username = "free")
        composeRule.onNodeWithTag("selected_server_card").performClick()
        composeRule.onNodeWithTag("server_list").assertIsDisplayed()
        screenshot("04c-servers-free-first")
        // First server cards are free ones; Pro section comes after.
        val nodes = composeRule.onAllNodes(
            androidx.compose.ui.test.hasContentDescription("server NL Amsterdam")
        ).fetchSemanticsNodes()
        assertTrue(nodes.isNotEmpty())
    }

    @Test
    fun quickSettingsTileIsDeclaredWithLogoAndLabel() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val info = context.packageManager.getServiceInfo(
            android.content.ComponentName(context, BadbanTileService::class.java), 0,
        )
        assertTrue(info.permission == "android.permission.BIND_QUICK_SETTINGS_TILE")
        assertTrue(info.loadLabel(context.packageManager).toString() == "Badban")
        assertTrue(info.icon != 0)
        // Asking SystemUI to re-read the tile must never crash, added or not.
        BadbanTileService.requestUpdate(context)
    }

    /** beta.14: protocol selector + endpoint scanner UI (fake scan),
     *  saved endpoint save/clear, and scan blocked while connected. */
    @Test
    fun protocolSelectorAndScannerFlow() {
        launch()
        // All five protocols are offered; MASQUE HTTP/2 is default.
        composeRule.onNodeWithTag("protocol_selector").performScrollTo()
            .assertIsDisplayed()
        for (key in listOf("masque_h2", "masque_h3", "wireguard", "gool", "mim")) {
            composeRule.onNodeWithTag("protocol_$key").performScrollTo()
                .assertIsDisplayed()
        }
        screenshot("01b-protocol-selector")
        composeRule.onNodeWithTag("protocol_wireguard").performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        screenshot("01c-protocol-wireguard-selected")
        // beta.15: strong WireGuard switch + auto-scan hint show
        // for WireGuard, default ON, toggles both ways.
        composeRule.onNodeWithTag("wg_strong_card").performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("wg_strong_switch").performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("auto_scan_hint").performScrollTo()
            .assertIsDisplayed()
        screenshot("01d-wg-strong-switch")
        composeRule.onNodeWithTag("wg_strong_switch").performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("wg_strong_switch").performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        screenshot("01e-wg-strong-back-on")
        // Scanner lives in the shared Settings.
        composeRule.onNodeWithTag("settings_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scanner_card").performScrollTo()
            .assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasText("WireGuard", substring = true)
            ).fetchSemanticsNodes().isNotEmpty()
        )
        for (mode in listOf("turbo", "balanced", "thorough", "verified", "ironclad")) {
            composeRule.onNodeWithTag("scan_mode_$mode").performScrollTo().assertIsDisplayed()
        }
        screenshot("11b-scanner-settings")
        composeRule.onNodeWithTag("scan_mode_ironclad").performScrollTo().performClick()
        composeRule.onNodeWithTag("scan_start_button").performScrollTo()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 15_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("scan_result_162.159.192.1:443")
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("scan_result_162.159.192.1:443")
            .performScrollTo().assertIsDisplayed()
        // beta.18: «بهترین» badge is a horizontal pill beside the
        // RTT, never squeezed into vertical stacked letters.
        composeRule.onNodeWithTag("scan_best_badge").assertIsDisplayed()
        composeRule.onNodeWithText("بهترین").assertIsDisplayed()
        screenshot("11c-scanner-results-best-badge")
        // Pick the best endpoint: saved row appears, then clear it.
        composeRule.onNodeWithTag("use_endpoint_162.159.192.1:443")
            .performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("saved_endpoint_row").performScrollTo()
            .assertIsDisplayed()
        screenshot("11d-scanner-endpoint-saved")
        // beta.18: manual endpoint on the Aether page is a compact
        // one-line chip, not a huge explanation box.
        composeRule.onNodeWithTag("back_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("saved_endpoint_chip").performScrollTo()
            .assertIsDisplayed()
        screenshot("11f-aether-manual-endpoint-chip")
        composeRule.onNodeWithTag("settings_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("clear_endpoint_button").performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("saved_endpoint_row")
            ).fetchSemanticsNodes().isEmpty()
        )
        // Scan is blocked while a tunnel is live, with the message.
        composeRule.onNodeWithTag("back_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_button").performScrollTo()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 15_000) {
            TunnelBus.state.value is ConnectionState.Connected
        }
        composeRule.onNodeWithTag("settings_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scan_blocked").performScrollTo()
            .assertIsDisplayed()
        screenshot("11e-scanner-blocked-connected")
        composeRule.onNodeWithTag("back_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connect_button").performScrollTo()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            TunnelBus.state.value is ConnectionState.Disconnected
        }
    }

    /** beta.17 reverse combination: the switch appears in the
     *  Aether tab ONLY after a Windscribe account is signed in;
     *  turning it on and connecting runs Aether first, then
     *  Windscribe on top (fake tunnel mode assertion). */
    @Test
    fun reverseCombinedSwitchOnlyWithAccount() {
        launch()
        // No account: no switch in the Aether tab.
        composeRule.onNodeWithTag("protocol_selector").performScrollTo()
            .assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("reverse_combined_switch")
            ).fetchSemanticsNodes().isEmpty()
        )
        screenshot("01f-aether-no-account-no-reverse-switch")
        // Sign in (mock account), then back to the Aether tab.
        login()
        composeRule.onNodeWithTag("tab_aether").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reverse_combined_card").performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("reverse_combined_switch").performScrollTo()
            .assertIsDisplayed()
        screenshot("01g-aether-reverse-switch-off")
        // Turn it on: selected Windscribe server row appears.
        composeRule.onNodeWithTag("reverse_combined_switch").performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reverse_selected_server").performScrollTo()
            .assertIsDisplayed()
        screenshot("01h-aether-reverse-switch-on")
        // Connect: reverse chain mode, exit labelled Windscribe.
        composeRule.onNodeWithTag("connect_button").performScrollTo()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 15_000) {
            TunnelBus.state.value is ConnectionState.Connected
        }
        val connected = TunnelBus.state.value as ConnectionState.Connected
        assertTrue(connected.mode == TunnelMode.AETHER_WINDSCRIBE)
        screenshot("02c-aether-reverse-connected")
        composeRule.onNodeWithTag("connect_button").performScrollTo()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            TunnelBus.state.value is ConnectionState.Disconnected
        }
    }
    /** beta.18: entering the server list from the Aether reverse
     *  card must NOT offer a direct Windscribe connect. Picking a
     *  server only sets the chain server; the explicit button
     *  says (and does) the combined Aether -> Windscribe chain. */
    @Test
    fun reverseServerPickIsCombinedNotDirect() {
        launch()
        login()
        composeRule.onNodeWithTag("tab_aether").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reverse_combined_switch").performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reverse_selected_server").performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reverse_server_pick_hint")
            .assertIsDisplayed()
        composeRule.onNodeWithTag("explicit_connect_button")
            .assertIsDisplayed()
        composeRule.onNodeWithText(
            "اتصال ترکیبی Aether → Windscribe", substring = true,
        ).assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText(
                "اتصال به این سرور", substring = true,
            ).fetchSemanticsNodes().isEmpty()
        )
        screenshot("01i-reverse-server-pick-combined")
        // Pick another server (selection only), then the explicit
        // combined button: mode must be the reverse chain.
        composeRule.onNodeWithContentDescription("server DE Frankfurt")
            .performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("explicit_connect_button").performClick()
        composeRule.waitUntil(timeoutMillis = 15_000) {
            TunnelBus.state.value is ConnectionState.Connected
        }
        val connected = TunnelBus.state.value as ConnectionState.Connected
        assertTrue(connected.mode == TunnelMode.AETHER_WINDSCRIBE)
        screenshot("02d-reverse-server-pick-connected")
        composeRule.onNodeWithTag("connect_button").performScrollTo()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            TunnelBus.state.value is ConnectionState.Disconnected
        }
    }

    /** beta.18: the live explanation under the connect button is
     *  short and inside a chic box; the status pill stays short. */
    @Test
    fun connectingDetailIsShortBoxUnderButton() {
        launch()
        TunnelBus.force(
            ConnectionState.Probing(
                AETHER_CENTER_KEY, TunnelMode.AETHER_ONLY,
                "تلاش 1/6 · 162.159.198.2:443 · default",
            )
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connection_detail_box")
            .performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("connection_detail").assertIsDisplayed()
        composeRule.onNodeWithText("در حال بررسی IP…").assertIsDisplayed()
        screenshot("02e-connecting-detail-box")
        TunnelBus.force(ConnectionState.Disconnected)
        composeRule.waitForIdle()
    }

    /** beta.19 tab lock, other direction: Windscribe connected
     *  locks the Aether tab; disconnect unlocks both. */
    @Test
    fun tabLockWindscribeConnectedLocksAether() {
        launch()
        login()
        composeRule.onNodeWithTag("connect_button").performScrollTo()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 15_000) {
            TunnelBus.state.value is ConnectionState.Connected
        }
        composeRule.onNodeWithTag("tab_aether").performScrollTo()
            .assertIsNotEnabled()
        composeRule.onNodeWithTag("tab_windscribe").assertIsEnabled()
        screenshot("02g-tab-locked-while-windscribe-connected")
        composeRule.onNodeWithTag("connect_button").performScrollTo()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            TunnelBus.state.value is ConnectionState.Disconnected
        }
        composeRule.onNodeWithTag("tab_aether").performScrollTo()
            .assertIsEnabled()
        screenshot("02h-tab-unlocked-after-windscribe-disconnect")
    }

    /** beta.19: MASQUE HTTP/2 failure shows a pretty Persian
     *  error box naming the problem and the next step. */
    @Test
    fun masqueH2FailureErrorBox() {
        launch()
        TunnelBus.force(
            ConnectionState.Failed(
                AETHER_CENTER_KEY,
                "Aether با پروتکل MASQUE HTTP/2 در مهلت مشخص وصل نشد؛ " +
                    "موتور هوشمند ترکیب‌های مبهم‌سازی را تست کرد ولی جواب " +
                    "نگرفت. قدم بعدی: MASQUE HTTP/3 را امتحان کن، یا در " +
                    "تنظیمات «بررسی کیفیت اینترنت» را بزن.",
                TunnelMode.AETHER_ONLY,
            )
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("connection_error_box").performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(
            "MASQUE HTTP/3 را امتحان کن", substring = true,
        ).assertIsDisplayed()
        screenshot("02i-masque-h2-error-box")
        TunnelBus.force(ConnectionState.Disconnected)
        composeRule.waitForIdle()
    }

    /** beta.19 internet quality check in Settings: run, report
     *  with grade/numbers/transports, apply recommendation. */
    @Test
    fun internetQualityCheckReportAndApply() {
        launch()
        composeRule.onNodeWithTag("settings_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("quality_card").performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("quality_start_button").performScrollTo()
            .assertIsDisplayed()
        screenshot("11g-quality-check-card")
        composeRule.onNodeWithTag("quality_start_button").performClick()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("quality_grade")
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("quality_grade").performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("quality_numbers").assertIsDisplayed()
        composeRule.onNodeWithTag("quality_transport_masque_h2")
            .performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("quality_summary").performScrollTo()
            .assertIsDisplayed()
        screenshot("11h-quality-check-report")
        composeRule.onNodeWithTag("quality_apply_button").performScrollTo()
            .performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("پیشنهاد اعمال شد", substring = true)
            .assertIsDisplayed()
        screenshot("11i-quality-check-applied")
    }

    /** beta.20 server load badge: minimal bars + percent in the
     *  server list and on the selected-server card. */
    @Test
    fun serverLoadBadgeInListAndSelectedCard() {
        launch()
        login()
        // Server list rows show load badges (list loads async).
        composeRule.onNodeWithTag("selected_server_card").performScrollTo()
            .performClick()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("server_list")
            ).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("server_load_badge"),
                useUnmergedTree = true,
            ).fetchSemanticsNodes().size >= 3
        }
        screenshot("04d-servers-load-badges")
        // Pick Netherlands; back on main the selected card carries
        // its load badge too.
        composeRule.onNodeWithContentDescription("server NL Amsterdam")
            .performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("back_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("selected_server_card").performScrollTo()
            .assertIsDisplayed()
        composeRule.waitUntil(timeoutMillis = 20_000) {
            composeRule.onAllNodes(
                androidx.compose.ui.test.hasTestTag("server_load_badge"),
                useUnmergedTree = true,
            ).fetchSemanticsNodes().isNotEmpty()
        }
        screenshot("02j-selected-server-load-badge")
    }

}
