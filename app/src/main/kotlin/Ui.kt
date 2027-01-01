package app.windbro

import android.content.Intent
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.alpha
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

@Composable
fun WindBroApp(
    state: UiState,
    connection: ConnectionState,
    onLogin: (String, String, String) -> Unit,
    onCaptchaSubmit: (Int, List<Int>, List<Int>) -> Unit,
    onCaptchaRefresh: () -> Unit,
    onConnectToggle: () -> Unit,
    onNavigate: (Screen) -> Unit,
    onSearch: (String) -> Unit,
    onSelect: (DataCenter) -> Unit,
    onToggleFavorite: (DataCenter) -> Unit,
    onPingAll: () -> Unit,
    onFastest: () -> Unit,
    onRetryServers: () -> Unit,
    onLanguage: (String) -> Unit,
    onAllowLan: (Boolean) -> Unit,
    onWindscribeCombined: (Boolean) -> Unit,
    onAetherCombinedWindscribe: (Boolean) -> Unit,
    onSignOut: () -> Unit,
    onTab: (ClientTab) -> Unit,
    onProtocol: (AetherProtocol) -> Unit,
    onWgStrong: (Boolean) -> Unit,
    onScanMode: (AetherScanMode) -> Unit,
    onScanStart: () -> Unit,
    onScanCancel: () -> Unit,
    onUseEndpoint: (ScanResult) -> Unit,
    onClearEndpoint: () -> Unit,
    onQualityStart: () -> Unit = {},
    onQualityCancel: () -> Unit = {},
    onQualityApply: () -> Unit = {},
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                // Solid colors only: an alpha stop in the gradient
                // composites over the black window and produced a
                // dark band across the middle of the screen.
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.surfaceVariant,
                        MaterialTheme.colorScheme.background,
                    )
                )
            )
    ) {
        AnimatedContent(
            targetState = state.screen,
            transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
            label = "screen",
        ) { screen ->
            when (screen) {
                Screen.MAIN -> MainScreen(
                    state, connection, onConnectToggle, onNavigate, onRetryServers,
                    onTab, onLogin, onCaptchaSubmit, onCaptchaRefresh,
                    onWindscribeCombined, onAetherCombinedWindscribe,
                    onProtocol, onWgStrong,
                )
                Screen.SERVERS -> ServersScreen(
                    state, connection, onNavigate, onSearch, onSelect,
                    onToggleFavorite, onPingAll, onFastest, onRetryServers,
                    onConnectToggle,
                )
                Screen.SETTINGS -> SettingsScreen(
                    state, connection, onNavigate, onLanguage, onAllowLan, onSignOut,
                    onScanMode, onScanStart, onScanCancel, onUseEndpoint,
                    onClearEndpoint, onQualityStart, onQualityCancel,
                    onQualityApply,
                )
            }
        }
    }
}

@Composable
private fun BrandHeader(strings: Strings, compact: Boolean = false) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Image(
            painter = painterResource(R.drawable.logo),
            contentDescription = "Badban logo",
            modifier = Modifier.size(if (compact) 56.dp else 92.dp),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            "Badban",
            style = if (compact) MaterialTheme.typography.headlineMedium
            else MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.ExtraBold,
        )
        Text(
            strings.tagline,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun LanguageToggle(lang: String, onLanguage: (String) -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Filled.Language, contentDescription = null,
            modifier = Modifier.size(18.dp).padding(start = 4.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        listOf("fa" to "فارسی", "en" to "EN").forEach { (code, label) ->
            val selected = lang == code
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
                    )
                    .clickable { onLanguage(code) }
                    .padding(horizontal = 14.dp, vertical = 8.dp)
                    .semantics { contentDescription = "language $code" },
            ) {
                Text(
                    label,
                    color = if (selected) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                )
            }
        }
    }
}

@Composable
private fun LoginCard(
    state: UiState,
    onLogin: (String, String, String) -> Unit,
    onCaptchaSubmit: (Int, List<Int>, List<Int>) -> Unit,
    onCaptchaRefresh: () -> Unit,
) {
    val strings = state.strings
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var twoFactor by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            if (state.captcha != null) {
                Text(strings.captchaTitle, style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(12.dp))
                CaptchaView(state.captcha, strings, state.loggingIn, onCaptchaSubmit)
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onCaptchaRefresh,
                    enabled = !state.loggingIn,
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                        .testTag("captcha_refresh")
                        .semantics { contentDescription = "captcha refresh" },
                    shape = RoundedCornerShape(14.dp),
                ) { Text(strings.captchaRefresh) }
            } else {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text(strings.username) },
                    leadingIcon = { Icon(Icons.Filled.Person, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                        .testTag("username_field").semantics { contentDescription = "username field" },
                )
                Spacer(Modifier.height(14.dp))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(strings.password) },
                    leadingIcon = { Icon(Icons.Filled.Lock, contentDescription = null) },
                    trailingIcon = {
                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                            Icon(
                                if (passwordVisible) Icons.Filled.VisibilityOff
                                else Icons.Filled.Visibility,
                                contentDescription = null,
                            )
                        }
                    },
                    visualTransformation = if (passwordVisible) VisualTransformation.None
                    else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                        .testTag("password_field").semantics { contentDescription = "password field" },
                )
                Spacer(Modifier.height(14.dp))
                val twoFactorError = state.loginErrorKind == LoginErrorKind.TWO_FACTOR
                OutlinedTextField(
                    value = twoFactor,
                    onValueChange = { twoFactor = it.filter { c -> c.isDigit() }.take(10) },
                    label = { Text(strings.twoFactor) },
                    isError = twoFactorError,
                    supportingText = if (twoFactorError) {
                        { Text(strings.twoFactorError) }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                        .testTag("two_factor_field").semantics { contentDescription = "two factor field" },
                )
                Spacer(Modifier.height(20.dp))
                Button(
                    onClick = { onLogin(username, password, twoFactor) },
                    enabled = !state.loggingIn && username.isNotBlank() && password.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().height(54.dp)
                        .testTag("sign_in_button").semantics { contentDescription = "sign in button" },
                    shape = RoundedCornerShape(16.dp),
                ) {
                    if (state.loggingIn) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = 2.5.dp,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(strings.signingIn)
                    } else {
                        Text(strings.signIn, fontSize = 16.sp)
                    }
                }
            }
            state.error?.let { error ->
                Spacer(Modifier.height(14.dp))
                Text(
                    error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                        .testTag("login_error").semantics { contentDescription = "login error" },
                )
            }
        }
    }
    Spacer(Modifier.height(14.dp))
    Text(
        strings.loginHint,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun statusText(strings: Strings, connection: ConnectionState): String =
    when (connection) {
        is ConnectionState.Connected -> strings.connected
        is ConnectionState.Connecting -> strings.connecting
        is ConnectionState.Probing -> strings.probing
        is ConnectionState.Disconnecting -> strings.disconnecting
        is ConnectionState.Reconnecting -> strings.reconnecting
        is ConnectionState.Failed -> strings.failed
        is ConnectionState.Disconnected -> strings.disconnected
    }

/** Segmented Aether | Windscribe switch with a sliding indicator.
 *  Aether is the default client; switching tabs never disconnects a
 *  live tunnel by itself. */
@Composable
private fun ClientTabSwitch(
    tab: ClientTab,
    strings: Strings,
    onTab: (ClientTab) -> Unit,
    // beta.19: while a connection is live/connecting on one tab,
    // the opposite tab is dimmed and disabled until disconnect
    // (Emad's order). [lockedTab] is the tab that owns the live
    // connection; null when disconnected/failed.
    lockedTab: ClientTab? = null,
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(999.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(
                1.dp,
                MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                RoundedCornerShape(999.dp),
            )
            .padding(5.dp)
            .testTag("client_tab_switch")
            .semantics { contentDescription = "client tab switch" },
    ) {
        val tabWidth = maxWidth / 2
        // Modifier.offset(Dp) is layout-direction aware (mirrored in
        // RTL), matching the Row: Aether is the first tab in both
        // directions, Windscribe the second. Verified visually in
        // the emulator screenshots (beta.12 first CI run had this
        // inverted in RTL).
        val indicatorX by animateDpAsState(
            targetValue = if (tab == ClientTab.AETHER) 0.dp else tabWidth,
            animationSpec = spring(dampingRatio = 0.8f, stiffness = 500f),
            label = "tabIndicator",
        )
        Box(
            modifier = Modifier
                .offset(x = indicatorX)
                .width(tabWidth)
                .height(52.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(
                    Brush.horizontalGradient(
                        listOf(Color(0xFF0D9488), Color(0xFF0284C7))
                    )
                ),
        )
        Row(modifier = Modifier.fillMaxWidth()) {
            listOf(
                ClientTab.AETHER to strings.tabAether,
                ClientTab.WINDSCRIBE to strings.tabWindscribe,
            ).forEach { (value, label) ->
                val selected = tab == value
                val tabEnabled = lockedTab == null || lockedTab == value
                Box(
                    modifier = Modifier
                        .width(tabWidth)
                        .height(52.dp)
                        .alpha(if (tabEnabled) 1f else 0.38f)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(enabled = tabEnabled) { onTab(value) }
                        .testTag(
                            if (value == ClientTab.AETHER) "tab_aether" else "tab_windscribe"
                        )
                        .semantics {
                            contentDescription =
                                if (value == ClientTab.AETHER) "aether tab" else "windscribe tab"
                            role = Role.Tab
                            stateDescription = when {
                                !tabEnabled -> "disabled locked until disconnect"
                                selected -> "selected"
                                else -> "not selected"
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            label,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 16.sp,
                            color = if (selected) Color.White
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            if (value == ClientTab.AETHER) strings.aetherNoAccount
                            else strings.windscribeTagline,
                            fontSize = 10.sp,
                            maxLines = 1,
                            color = if (selected) Color.White.copy(alpha = 0.85f)
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun connectionMode(connection: ConnectionState): TunnelMode? = when (connection) {
    is ConnectionState.Connected -> connection.mode
    is ConnectionState.Connecting -> connection.mode
    is ConnectionState.Probing -> connection.mode
    is ConnectionState.Reconnecting -> connection.mode
    is ConnectionState.Failed -> connection.mode
    else -> null
}

@Composable
private fun ConnectSection(
    state: UiState,
    connection: ConnectionState,
    onConnectToggle: () -> Unit,
) {
    val strings = state.strings
    ConnectButton(connection, strings, onConnectToggle)
    Spacer(Modifier.height(18.dp))
    Text(
        statusText(strings, connection),
        style = MaterialTheme.typography.headlineMedium,
        color = when (connection) {
            is ConnectionState.Connected -> Color(0xFF14B8A6)
            is ConnectionState.Failed -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurface
        },
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
            .border(
                1.dp,
                MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                RoundedCornerShape(999.dp),
            )
            .padding(horizontal = 22.dp, vertical = 7.dp)
            .testTag("connection_status")
            .semantics { contentDescription = "connection status" },
    )
    val detail = when (connection) {
        is ConnectionState.Connected -> when (connection.mode) {
            TunnelMode.AETHER_ONLY ->
                "${strings.exitWarp} · ${strings.warpIp}: ${connection.publicIp} · ${strings.udpActive}" +
                    if (connection.fallback) " · ${strings.h3Fallback}" else ""
            TunnelMode.WINDSCRIBE_AETHER ->
                "${strings.exitWarp} · ${strings.warpIp}: ${connection.publicIp} · ${strings.udpActive}"
            TunnelMode.AETHER_WINDSCRIBE ->
                "Aether → Windscribe · ${strings.exitWindscribe} · " +
                    "${strings.publicIp}: ${connection.publicIp} · ${strings.tcpOnlyChip}"
            TunnelMode.WINDSCRIBE_TCP ->
                if (connection.fallback) {
                    "${strings.exitWindscribe} · ${strings.publicIp}: ${connection.publicIp} · ${strings.fallbackTcp}"
                } else {
                    "${strings.exitWindscribe} · ${strings.publicIp}: ${connection.publicIp}"
                }
        }
        is ConnectionState.Failed -> connection.message
        else -> if (connection is ConnectionState.Disconnected) strings.tapToConnect
        else strings.tapToDisconnect
    }
    // beta.18: while connecting, the live explanation is short,
    // summarized and inside a chic box under the button -- never
    // a long headline wrapping down the screen.
    val liveDetail = (connection as? ConnectionState.Probing)?.detail
    if (liveDetail != null) {
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.78f))
                .border(
                    1.dp, Color(0xFF14B8A6).copy(alpha = 0.45f),
                    RoundedCornerShape(16.dp),
                )
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .testTag("connection_detail_box")
                .semantics { contentDescription = "connection detail box" },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                color = Color(0xFF14B8A6),
                strokeWidth = 2.dp,
            )
            Spacer(Modifier.width(9.dp))
            Text(
                liveDetail,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("connection_detail")
                    .semantics { contentDescription = "connection detail" },
            )
        }
    } else if (connection is ConnectionState.Failed) {
        // beta.19: a clear, pretty Persian error box -- what
        // happened and the next step, never a bare red line.
        Spacer(Modifier.height(12.dp))
        Card(
            modifier = Modifier.fillMaxWidth()
                .testTag("connection_error_box")
                .semantics { contentDescription = "connection error box" },
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer
                    .copy(alpha = 0.55f),
            ),
            border = androidx.compose.foundation.BorderStroke(
                1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
            ),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    strings.failed,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("connection_detail")
                        .semantics { contentDescription = "connection detail" },
                )
            }
        }
    } else {
        Spacer(Modifier.height(6.dp))
        Text(
            detail,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.testTag("connection_detail")
                .semantics { contentDescription = "connection detail" },
        )
    }
    // A live tunnel from the other tab stays up while you look at
    // this tab; say so plainly instead of implying this tab is on.
    val mode = connectionMode(connection)
    val activeTab = when (mode) {
        TunnelMode.AETHER_ONLY, TunnelMode.AETHER_WINDSCRIBE -> ClientTab.AETHER
        TunnelMode.WINDSCRIBE_TCP, TunnelMode.WINDSCRIBE_AETHER -> ClientTab.WINDSCRIBE
        null -> null
    }
    if (activeTab != null && activeTab != state.tab &&
        connection !is ConnectionState.Failed
    ) {
        Spacer(Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(Color(0xFF0D9488).copy(alpha = 0.16f))
                .padding(horizontal = 16.dp, vertical = 7.dp)
                .testTag("active_connection_banner")
                .semantics { contentDescription = "active connection banner" },
        ) {
            Text(
                "${strings.activeConnection}: " +
                    if (activeTab == ClientTab.AETHER) strings.tabAether
                    else strings.tabWindscribe,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFF14B8A6),
                fontSize = 13.sp,
            )
        }
    }
    if (connection is ConnectionState.Connected) {
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(connection.sinceMs) {
            while (true) {
                now = System.currentTimeMillis()
                delay(1000)
            }
        }
        val elapsed = ((now - connection.sinceMs) / 1000).coerceAtLeast(0)
        var rates by remember(connection.sinceMs) {
            mutableStateOf(SpeedMeter.Rates(0, 0))
        }
        LaunchedEffect(connection.sinceMs) {
            var previous = SpeedMeter.sample()
            while (true) {
                delay(1000)
                val current = SpeedMeter.sample()
                rates = SpeedMeter.rates(previous, current)
                previous = current
            }
        }
        Spacer(Modifier.height(16.dp))
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(
                    horizontal = 18.dp, vertical = 16.dp
                ),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "↓ ${SpeedMeter.format(rates.downBytesPerSec)}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color(0xFF14B8A6),
                    )
                    Text(
                        strings.download,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.testTag("live_speed")
                        .semantics { contentDescription = "live speed" },
                ) {
                    Text(
                        "%02d:%02d:%02d".format(
                            elapsed / 3600, (elapsed % 3600) / 60, elapsed % 60
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                    )
                    Text(
                        connection.publicIp,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "↑ ${SpeedMeter.format(rates.upBytesPerSec)}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color(0xFF38BDF8),
                    )
                    Text(
                        strings.upload,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(
    state: UiState,
    connection: ConnectionState,
    onConnectToggle: () -> Unit,
    onNavigate: (Screen) -> Unit,
    onRetryServers: () -> Unit,
    onTab: (ClientTab) -> Unit,
    onLogin: (String, String, String) -> Unit,
    onCaptchaSubmit: (Int, List<Int>, List<Int>) -> Unit,
    onCaptchaRefresh: () -> Unit,
    onWindscribeCombined: (Boolean) -> Unit,
    onAetherCombinedWindscribe: (Boolean) -> Unit,
    onProtocol: (AetherProtocol) -> Unit,
    onWgStrong: (Boolean) -> Unit,
) {
    val strings = state.strings
    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Badban", fontWeight = FontWeight.ExtraBold)
                        Text(
                            strings.tagline,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                actions = {
                    IconButton(
                        onClick = { onNavigate(Screen.SETTINGS) },
                        modifier = Modifier.testTag("settings_button")
                            .semantics { contentDescription = "settings button" },
                    ) {
                        Icon(Icons.Filled.Settings, contentDescription = strings.settings)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // beta.19 tab lock: the tab owning a live/connecting
            // connection is the only reachable tab until disconnect.
            val lockedTab = when (connection) {
                is ConnectionState.Connecting, is ConnectionState.Probing,
                is ConnectionState.Connected, is ConnectionState.Reconnecting,
                is ConnectionState.Disconnecting -> when (connectionMode(connection)) {
                    TunnelMode.AETHER_ONLY, TunnelMode.AETHER_WINDSCRIBE ->
                        ClientTab.AETHER
                    TunnelMode.WINDSCRIBE_TCP, TunnelMode.WINDSCRIBE_AETHER ->
                        ClientTab.WINDSCRIBE
                    null -> null
                }
                else -> null
            }
            val effectiveTab = lockedTab ?: state.tab
            ClientTabSwitch(effectiveTab, strings, onTab, lockedTab = lockedTab)
            Spacer(Modifier.height(20.dp))
            AnimatedContent(
                targetState = effectiveTab,
                transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) },
                label = "clientTab",
            ) { tab ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    when (tab) {
                        ClientTab.AETHER -> AetherTab(
                            state, connection, onConnectToggle, onNavigate,
                            onProtocol, onWgStrong, onAetherCombinedWindscribe,
                        )
                        ClientTab.WINDSCRIBE -> WindscribeTab(
                            state, connection, onConnectToggle, onNavigate,
                            onRetryServers, onLogin, onCaptchaSubmit,
                            onCaptchaRefresh, onWindscribeCombined,
                        )
                    }
                }
            }
            Spacer(Modifier.height(28.dp))
            Text(
                "Badban ${BuildConfig.VERSION_NAME} · sing-box 1.14.11 · Aether ${AetherInfo.VERSION} (${AetherInfo.LICENSE})",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
                    .testTag("version_footer")
                    .semantics { contentDescription = "version footer" },
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun AetherTab(
    state: UiState,
    connection: ConnectionState,
    onConnectToggle: () -> Unit,
    onNavigate: (Screen) -> Unit,
    onProtocol: (AetherProtocol) -> Unit,
    onWgStrong: (Boolean) -> Unit,
    onAetherCombinedWindscribe: (Boolean) -> Unit,
) {
    val strings = state.strings
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Chip(strings.aetherNoAccount)
        Chip(strings.udpActive)
        Chip(strings.exitWarp)
    }
    Spacer(Modifier.height(6.dp))
    Text(
        strings.aetherTagline,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("aether_tagline")
            .semantics { contentDescription = "aether tagline" },
    )
    Spacer(Modifier.height(14.dp))
    ConnectSection(state, connection, onConnectToggle)
    Spacer(Modifier.height(18.dp))
    ProtocolSelector(state, connection, onProtocol, onWgStrong)
    // Reverse combination (beta.17): ONLY after a Windscribe
    // account is signed in does this switch appear in the Aether
    // tab -- exactly like the Windscribe tab's combine switch,
    // mirrored: Aether first, then Windscribe on top, final exit
    // Windscribe.
    if (state.session != null) {
        Spacer(Modifier.height(14.dp))
        ReverseCombinedCard(state, onNavigate, onAetherCombinedWindscribe)
    }
    Spacer(Modifier.height(14.dp))
    Card(
        modifier = Modifier.fillMaxWidth()
            .testTag("aether_info_card")
            .semantics { contentDescription = "aether info card" },
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Row(
            modifier = Modifier.padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Filled.Bolt, contentDescription = null,
                modifier = Modifier.size(28.dp),
                tint = Color(0xFF14B8A6),
            )
            Spacer(Modifier.width(14.dp))
            Column {
                Text(
                    "Aether · MASQUE · WARP",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    strings.aetherDirectHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Reverse-combination card (beta.17): the clear switch Emad
 *  asked for, mirroring the Windscribe tab's combine card.
 *  Shown in the Aether tab only with a signed-in account; the
 *  selected Windscribe server is shown and tappable. */
@Composable
private fun ReverseCombinedCard(
    state: UiState,
    onNavigate: (Screen) -> Unit,
    onAetherCombinedWindscribe: (Boolean) -> Unit,
) {
    val strings = state.strings
    val selected = state.selected
    Card(
        modifier = Modifier.fillMaxWidth()
            .testTag("reverse_combined_card")
            .semantics { contentDescription = "reverse combined mode card" },
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Row(
            modifier = Modifier.padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    strings.reverseCombinedMode,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    if (state.aetherCombinedWindscribe) {
                        strings.reverseCombinedHint
                    } else {
                        strings.reverseCombinedOffHint
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Chip(
                        if (state.aetherCombinedWindscribe) {
                            strings.exitWindscribe
                        } else {
                            strings.exitWarp
                        }
                    )
                    if (state.aetherCombinedWindscribe) Chip(strings.tcpOnlyChip)
                    else Chip(strings.udpActive)
                }
                if (state.aetherCombinedWindscribe) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                MaterialTheme.colorScheme.surfaceVariant
                                    .copy(alpha = 0.6f)
                            )
                            .clickable { onNavigate(Screen.SERVERS) }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("reverse_selected_server")
                            .semantics {
                                contentDescription = "reverse selected server"
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (selected != null) {
                            FlagImage(selected.countryCode)
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "${selected.countryName} · ${selected.title}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    strings.selectServer,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme
                                        .onSurfaceVariant,
                                )
                            }
                            selected.loadPercent?.let { load ->
                                ServerLoadBadge(load)
                                Spacer(Modifier.width(8.dp))
                            }
                            state.pings[selected.key]?.let { ping ->
                                Text(
                                    "$ping ${strings.ms}",
                                    color = pingColor(ping),
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        } else {
                            Text(
                                if (state.loadingServers) {
                                    strings.loadingServers
                                } else {
                                    strings.noServers
                                },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = state.aetherCombinedWindscribe,
                onCheckedChange = onAetherCombinedWindscribe,
                modifier = Modifier.testTag("reverse_combined_switch")
                    .semantics {
                        contentDescription = "reverse combined switch"
                    },
            )
        }
    }
}

@Composable
private fun WindscribeTab(
    state: UiState,
    connection: ConnectionState,
    onConnectToggle: () -> Unit,
    onNavigate: (Screen) -> Unit,
    onRetryServers: () -> Unit,
    onLogin: (String, String, String) -> Unit,
    onCaptchaSubmit: (Int, List<Int>, List<Int>) -> Unit,
    onCaptchaRefresh: () -> Unit,
    onWindscribeCombined: (Boolean) -> Unit,
) {
    val strings = state.strings
    val session = state.session
    if (session == null) {
        // A live Aether tunnel stays visible/controllable here too:
        // switching tabs never hides or kills the active connection.
        if (connection !is ConnectionState.Disconnected &&
            connection !is ConnectionState.Failed
        ) {
            ConnectSection(state, connection, onConnectToggle)
            Spacer(Modifier.height(20.dp))
        }
        BrandHeader(strings, compact = true)
        Spacer(Modifier.height(14.dp))
        Text(
            strings.addWindscribeAccount,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.testTag("add_account_title")
                .semantics { contentDescription = "add windscribe account" },
        )
        Spacer(Modifier.height(16.dp))
        LoginCard(state, onLogin, onCaptchaSubmit, onCaptchaRefresh)
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Filled.Person, contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            session.username,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(8.dp))
        Chip(if (session.isPremium) strings.premium else strings.free)
    }
    Spacer(Modifier.height(14.dp))
    ConnectSection(state, connection, onConnectToggle)
    Spacer(Modifier.height(18.dp))
    val selected = state.selected
    Card(
        modifier = Modifier.fillMaxWidth()
            .clickable { onNavigate(Screen.SERVERS) }
            .testTag("selected_server_card")
            .semantics { contentDescription = "selected server card" },
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selected != null) {
                FlagImage(selected.countryCode)
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "${selected.countryName} · ${selected.title}",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        strings.selectServer,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                selected.loadPercent?.let { load ->
                    ServerLoadBadge(load)
                    Spacer(Modifier.width(8.dp))
                }
                state.pings[selected.key]?.let { ping ->
                    Text(
                        "$ping ${strings.ms}",
                        color = pingColor(ping),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            } else if (state.loadingServers) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(14.dp))
                Text(strings.loadingServers)
            } else {
                Column(modifier = Modifier.weight(1f)) {
                    Text(strings.noServers, style = MaterialTheme.typography.titleMedium)
                    state.error?.let {
                        Text(
                            it,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                TextButton(onClick = onRetryServers) { Text(strings.retry) }
            }
        }
    }
    Spacer(Modifier.height(14.dp))
    Card(
        modifier = Modifier.fillMaxWidth()
            .testTag("combined_card")
            .semantics { contentDescription = "combined mode card" },
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Row(
            modifier = Modifier.padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    strings.combinedMode,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    if (state.windscribeCombined) strings.combinedHint
                    else strings.tcpOnlyHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip(if (state.windscribeCombined) strings.exitWarp else strings.exitWindscribe)
                    if (state.windscribeCombined) Chip(strings.udpActive)
                }
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = state.windscribeCombined,
                onCheckedChange = onWindscribeCombined,
                modifier = Modifier.testTag("combined_switch")
                    .semantics { contentDescription = "combined switch" },
            )
        }
    }
}


@Composable
private fun Chip(text: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))
            .padding(horizontal = 10.dp, vertical = 3.dp),
    ) {
        Text(
            text,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

/**
 * The main control (beta.8, like Windows): a clean circular power
 * button — no slider/toggle, no logo on it (the logo lives on the app
 * icon and the Quick Settings tile).
 *  - OFF (disconnected/failed): calm slate circle, power glyph;
 *  - BUSY (connecting/probing/reconnecting/disconnecting): blue with
 *    a spinner ring — never looks on or off by mistake, and a tap
 *    still means disconnect (disconnect always wins);
 *  - ON (connected): green/teal with the green check badge;
 *  - disconnect flash: red circle + red cross badge for a moment,
 *    then back to the calm OFF look.
 * Pressed feedback is immediate and the state flips in the tap's own
 * frame (see AppViewModel), so rapid taps cannot confuse it.
 */
@Composable
private fun ConnectButton(
    connection: ConnectionState,
    strings: Strings,
    onToggle: () -> Unit,
) {
    val connected = connection is ConnectionState.Connected
    val busy = connection is ConnectionState.Connecting ||
        connection is ConnectionState.Probing ||
        connection is ConnectionState.Disconnecting ||
        connection is ConnectionState.Reconnecting
    val context = LocalContext.current
    val reducedMotion = remember {
        android.provider.Settings.Global.getFloat(
            context.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f,
        ) == 0f
    }
    var flash by remember { mutableStateOf<Boolean?>(null) } // true=check
    var previous by remember { mutableStateOf<ConnectionState>(connection) }
    LaunchedEffect(connection) {
        val was = previous
        previous = connection
        val show: Boolean? = when {
            connection is ConnectionState.Connected &&
                was !is ConnectionState.Connected -> true
            connection is ConnectionState.Disconnected &&
                (was is ConnectionState.Connected ||
                    was is ConnectionState.Disconnecting) -> false
            else -> null
        }
        if (show != null) {
            flash = show
            // Icon swap is not motion; keep it readable even with
            // reduced motion (emulator disables animations).
            delay(2_000)
            if (flash == show) flash = null
        }
    }
    val circleColors = when {
        flash == false -> listOf(Color(0xFFEF4444), Color(0xFFDC2626))
        connected || flash == true -> listOf(Color(0xFF22C55E), Color(0xFF0D9488))
        busy -> listOf(Color(0xFF38BDF8), Color(0xFF0284C7))
        connection is ConnectionState.Failed ->
            listOf(MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.error)
        else -> listOf(
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.surfaceVariant,
        )
    }
    val haloColor = when (flash) {
        true -> Color(0xFF22C55E)
        false -> Color(0xFFEF4444)
        null -> if (connected) Color(0xFF2DD4BF) else Color.Transparent
    }
    val glyphColor = if (connected || busy || flash != null ||
        connection is ConnectionState.Failed
    ) {
        Color.White
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = if (reducedMotion) tween(0)
        else spring(dampingRatio = 0.55f, stiffness = 700f),
        label = "pressScale",
    )
    val badgeScale by animateFloatAsState(
        targetValue = if (flash != null || connected || reducedMotion) 1f else 0.6f,
        animationSpec = if (reducedMotion) tween(0)
        else spring(dampingRatio = 0.45f, stiffness = 500f),
        label = "badgeScale",
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.Center) {
            // Halo behind the circle: green flash on connect, red on cut.
            Box(
                modifier = Modifier
                    .size(196.dp)
                    .clip(CircleShape)
                    .background(haloColor.copy(alpha = if (flash != null) 0.30f else 0.15f)),
            )
            Box(
                modifier = Modifier
                    .size(172.dp)
                    .scale(pressScale)
                    .shadow(16.dp, CircleShape, clip = false)
                    .clip(CircleShape)
                    .background(Brush.verticalGradient(circleColors))
                    .border(
                        1.5.dp,
                        MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                        CircleShape,
                    )
                    .clickable(interactionSource = interaction, indication = null) { onToggle() }
                    .testTag("connect_button")
                    .semantics {
                        contentDescription = "connect button"
                        role = Role.Button
                        stateDescription =
                            if (connected) "on" else if (busy) "busy" else "off"
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.PowerSettingsNew,
                    contentDescription = null,
                    modifier = Modifier.size(84.dp),
                    tint = glyphColor,
                )
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(156.dp),
                        color = Color.White.copy(alpha = 0.9f),
                        strokeWidth = 4.dp,
                    )
                }
            }
            // Check / cross badge on the circle rim.
            if (connected || flash == false) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = (-8).dp, y = (-8).dp)
                        .size(46.dp)
                        .scale(badgeScale)
                        .clip(CircleShape)
                        .background(
                            if (flash == false) Color(0xFFEF4444) else Color(0xFF22C55E)
                        )
                        .border(3.dp, Color.White, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (flash == false) Icons.Filled.Close else Icons.Filled.Check,
                        contentDescription = if (flash == false) {
                            "disconnected cross"
                        } else {
                            "connected check"
                        },
                        modifier = Modifier.size(28.dp).testTag(
                            if (flash == false) "disconnected_cross" else "connected_check"
                        ),
                        tint = Color.White,
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            when {
                connected || busy -> strings.disconnectAction
                else -> strings.connectAction
            },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun pingColor(ping: Long): Color = when {
    ping < 90 -> Color(0xFF2DD4BF)
    ping < 200 -> Color(0xFFFACC15)
    else -> Color(0xFFF87171)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ServersScreen(
    state: UiState,
    connection: ConnectionState,
    onNavigate: (Screen) -> Unit,
    onSearch: (String) -> Unit,
    onSelect: (DataCenter) -> Unit,
    onToggleFavorite: (DataCenter) -> Unit,
    onPingAll: () -> Unit,
    onFastest: () -> Unit,
    onRetryServers: () -> Unit,
    onConnectToggle: () -> Unit,
) {
    val strings = state.strings
    val query = state.search.trim().lowercase()
    val filtered = state.centers.filter { center ->
        query.isEmpty() ||
            center.countryName.lowercase().contains(query) ||
            center.city.lowercase().contains(query) ||
            center.nick.lowercase().contains(query) ||
            center.countryCode.lowercase() == query
    }
    val pingSorted = if (state.pings.isEmpty()) filtered else Ping.sortByPing(filtered, state.pings)
    // Free servers first for a free account, Pro after (also after a
    // ping sort: an unusable Pro server never jumps the queue).
    val sorted = ServerOrdering.orderForAccount(
        pingSorted, state.session?.isPremium ?: true,
    )
    val favorites = sorted.filter { it.key in state.favorites }
    val recent = state.recent.mapNotNull { key -> sorted.firstOrNull { it.key == key } }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                title = { Text(strings.selectServer, fontWeight = FontWeight.ExtraBold) },
                navigationIcon = {
                    IconButton(
                        onClick = { onNavigate(Screen.MAIN) },
                        modifier = Modifier.testTag("back_button").semantics { contentDescription = "back button" },
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = strings.back)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)
        ) {
            OutlinedTextField(
                value = state.search,
                onValueChange = onSearch,
                placeholder = { Text(strings.searchServers) },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
                    .testTag("server_search_field").semantics { contentDescription = "server search field" },
                shape = RoundedCornerShape(16.dp),
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = onPingAll,
                    enabled = !state.pinging && state.centers.isNotEmpty(),
                    modifier = Modifier.weight(1f).height(48.dp)
                        .testTag("ping_all_button").semantics { contentDescription = "ping all button" },
                    shape = RoundedCornerShape(14.dp),
                ) {
                    if (state.pinging) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(strings.pinging)
                    } else {
                        Icon(Icons.Filled.Speed, contentDescription = null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(strings.pingAll)
                    }
                }
                OutlinedButton(
                    onClick = onFastest,
                    enabled = state.pings.values.any { it != null },
                    modifier = Modifier.weight(1f).height(48.dp)
                        .testTag("fastest_button").semantics { contentDescription = "fastest button" },
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Filled.Bolt, contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(strings.fastest)
                }
            }
            Spacer(Modifier.height(12.dp))
            when {
                state.loadingServers -> Box(
                    Modifier.fillMaxSize(), contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(12.dp))
                        Text(strings.loadingServers)
                    }
                }
                sorted.isEmpty() -> Box(
                    Modifier.fillMaxSize(), contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(strings.noServers, style = MaterialTheme.typography.titleMedium)
                        state.error?.let {
                            Spacer(Modifier.height(8.dp))
                            Text(it, color = MaterialTheme.colorScheme.error)
                        }
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(onClick = onRetryServers) { Text(strings.retry) }
                    }
                }
                else -> Column(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                    modifier = Modifier.weight(1f)
                        .testTag("server_list").semantics { contentDescription = "server list" },
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (favorites.isNotEmpty() && query.isEmpty()) {
                        item { SectionTitle(strings.favorites) }
                        items(favorites, key = { "fav-" + it.key }) { center ->
                            ServerCard(state, center, onSelect, onToggleFavorite)
                        }
                    }
                    if (recent.isNotEmpty() && query.isEmpty()) {
                        item { SectionTitle(strings.recent) }
                        items(recent, key = { "recent-" + it.key }) { center ->
                            ServerCard(state, center, onSelect, onToggleFavorite)
                        }
                    }
                    if (state.session?.isPremium == false && query.isEmpty()) {
                        val free = sorted.filter { !it.proOnly }
                        val pro = sorted.filter { it.proOnly }
                        if (free.isNotEmpty()) {
                            item { SectionTitle(strings.freeServers) }
                            items(free, key = { it.key }) { center ->
                                ServerCard(state, center, onSelect, onToggleFavorite)
                            }
                        }
                        if (pro.isNotEmpty()) {
                            item { SectionTitle(strings.proServers) }
                            items(pro, key = { it.key }) { center ->
                                ServerCard(state, center, onSelect, onToggleFavorite)
                            }
                        }
                    } else {
                        item { SectionTitle(strings.allServers) }
                        items(sorted, key = { it.key }) { center ->
                            ServerCard(state, center, onSelect, onToggleFavorite)
                        }
                    }
                    }
                    // Selecting never connects by itself; this explicit
                    // button (or the power button on the main screen) does.
                    // beta.18 context: entered from the Aether reverse
                    // card, picking a server only sets the CHAIN
                    // server -- the button must say (and do) the
                    // combined Aether -> Windscribe connect, never
                    // a direct Windscribe connect.
                    val reverseContext = state.tab == ClientTab.AETHER &&
                        state.aetherCombinedWindscribe && state.session != null
                    val canConnect = state.selected != null &&
                        (connection is ConnectionState.Disconnected ||
                            connection is ConnectionState.Failed)
                    if (reverseContext) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            strings.reverseServerPickHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    Color(0xFF0D9488).copy(alpha = 0.13f)
                                )
                                .padding(horizontal = 14.dp, vertical = 9.dp)
                                .testTag("reverse_server_pick_hint")
                                .semantics {
                                    contentDescription =
                                        "reverse server pick hint"
                                },
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = {
                            onNavigate(Screen.MAIN)
                            onConnectToggle()
                        },
                        enabled = canConnect,
                        modifier = Modifier.fillMaxWidth().height(54.dp)
                            .testTag("explicit_connect_button")
                            .semantics { contentDescription = "explicit connect button" },
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Icon(Icons.Filled.PowerSettingsNew, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            when {
                                connection is ConnectionState.Connected ->
                                    strings.connected
                                connection is ConnectionState.Connecting ||
                                    connection is ConnectionState.Probing ||
                                    connection is ConnectionState.Reconnecting ->
                                    strings.connecting
                                reverseContext -> strings.reverseConnectAction
                                state.selected != null ->
                                    "${strings.connectToServer} · ${state.selected!!.title}"
                                else -> strings.connectAction
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
    )
}

/** beta.20 minimal server-load badge, like the official app:
 *  three ascending bars + percent. Green = empty, amber = busy,
 *  red = crowded. Rendered only when the API gave real load
 *  data (DataCenter.loadPercent != null). */
@Composable
private fun ServerLoadBadge(loadPercent: Int) {
    val color = when {
        loadPercent < 50 -> Color(0xFF0D9488)
        loadPercent < 75 -> Color(0xFFD97706)
        else -> Color(0xFFDC2626)
    }
    val filled = when {
        loadPercent < 34 -> 1
        loadPercent < 67 -> 2
        else -> 3
    }
    Row(
        verticalAlignment = Alignment.Bottom,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .testTag("server_load_badge")
            .semantics {
                contentDescription = "server load $loadPercent percent"
            },
    ) {
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            listOf(5, 8, 11).forEachIndexed { index, height ->
                Box(
                    Modifier.width(3.dp).height(height.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(
                            if (index < filled) color
                            else color.copy(alpha = 0.25f)
                        )
                )
            }
        }
        Spacer(Modifier.width(5.dp))
        Text(
            "$loadPercent٪",
            color = color,
            fontWeight = FontWeight.SemiBold,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun ServerCard(
    state: UiState,
    center: DataCenter,
    onSelect: (DataCenter) -> Unit,
    onToggleFavorite: (DataCenter) -> Unit,
) {
    val strings = state.strings
    val selected = state.selectedKey == center.key
    Card(
        modifier = Modifier.fillMaxWidth()
            // Select only — connecting is the explicit button's job.
            .clickable { onSelect(center) }
            .semantics { contentDescription = "server ${center.countryCode} ${center.city}" },
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FlagImage(center.countryCode)
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    center.countryName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    center.title,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            center.loadPercent?.let { load ->
                ServerLoadBadge(load)
                Spacer(Modifier.width(8.dp))
            }
            Chip(if (center.proOnly) strings.pro else strings.free)
            Spacer(Modifier.width(8.dp))
            val ping = state.pings[center.key]
            if (state.pings.isNotEmpty()) {
                Text(
                    if (ping != null) "$ping ${strings.ms}" else "—",
                    color = if (ping != null) pingColor(ping)
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.width(4.dp))
            }
            IconButton(
                onClick = { onToggleFavorite(center) },
                modifier = Modifier.size(48.dp)
                    .semantics { contentDescription = "favorite ${center.city}" },
            ) {
                Icon(
                    if (center.key in state.favorites) Icons.Filled.Star
                    else Icons.Filled.StarBorder,
                    contentDescription = null,
                    tint = if (center.key in state.favorites) Color(0xFFFACC15)
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (selected) {
                Icon(
                    Icons.Filled.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/** beta.19 internet quality check card (Settings): measures DNS,
 *  TCP/UDP ping/jitter/loss and every Aether transport with real
 *  handshakes, grades the network, and offers the best
 *  protocol+endpoint as a one-tap apply. Blocked while connected
 *  (clear warning; a live tunnel is never cut to measure). */
@Composable
private fun QualityCard(
    state: UiState,
    connection: ConnectionState,
    onQualityStart: () -> Unit,
    onQualityCancel: () -> Unit,
    onQualityApply: () -> Unit,
) {
    val fa = state.lang != "en"
    val connected = connection is ConnectionState.Connected ||
        connection is ConnectionState.Connecting ||
        connection is ConnectionState.Probing ||
        connection is ConnectionState.Reconnecting
    SettingsCard {
        Column(
            modifier = Modifier.testTag("quality_card")
                .semantics { contentDescription = "internet quality card" },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.Speed, contentDescription = null,
                    tint = Color(0xFF14B8A6),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    if (fa) "بررسی کیفیت اینترنت" else "Internet quality check",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.ExtraBold,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                if (fa) {
                    "DNS، پینگ و جیتر TCP/UDP، از دست رفتن بسته و هر پنج " +
                        "ترنسپورت (MASQUE h2/h3، WireGuard، gool، mim) و " +
                        "پورت‌های جواب‌داده را روی اینترنت خودت می‌سنجد و " +
                        "بهترین اتصال را پیشنهاد می‌دهد."
                } else {
                    "Measures DNS, TCP/UDP ping, jitter and packet loss, " +
                        "and all five transports with real handshakes, then " +
                        "recommends the best connection for your internet."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (connected && !state.qualityRunning) {
                Spacer(Modifier.height(10.dp))
                Text(
                    if (fa) {
                        "الان متصلی؛ اول قطع کن تا اینترنت خام سنجیده شود. " +
                            "این بررسی اتصال فعال را قطع نمی‌کند."
                    } else {
                        "You are connected; disconnect first so the raw " +
                            "internet is measured. This check never cuts a " +
                            "live connection."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("quality_connected_warning")
                        .semantics {
                            contentDescription = "quality connected warning"
                        },
                )
            }
            Spacer(Modifier.height(12.dp))
            if (state.qualityRunning) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = Color(0xFF14B8A6), strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        when (state.qualityProgress) {
                            "dns" -> if (fa) "سنجش DNS…" else "Measuring DNS…"
                            "tcp" -> if (fa) "پینگ TCP…" else "TCP ping…"
                            "udp" -> if (fa) "پینگ UDP…" else "UDP ping…"
                            else -> {
                                val key = state.qualityProgress
                                    ?.removePrefix("transport:") ?: ""
                                val label = AetherProtocol.entries
                                    .firstOrNull { it.key == key }
                                    ?.let { protocolLabel(it, state.lang) } ?: key
                                if (fa) "تست ترنسپورت $label…"
                                else "Testing $label…"
                            }
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("quality_progress")
                            .semantics {
                                contentDescription = "quality progress"
                            },
                    )
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onQualityCancel,
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                        .testTag("quality_cancel_button")
                        .semantics {
                            contentDescription = "quality cancel button"
                        },
                    shape = RoundedCornerShape(14.dp),
                ) { Text(if (fa) "لغو بررسی" else "Cancel check") }
            } else {
                Button(
                    onClick = onQualityStart,
                    modifier = Modifier.fillMaxWidth().height(52.dp)
                        .testTag("quality_start_button")
                        .semantics {
                            contentDescription = "quality start button"
                        },
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Text(
                        if (fa) "بررسی کیفیت اینترنت"
                        else "Check internet quality",
                        fontWeight = FontWeight.ExtraBold,
                    )
                }
            }
            state.qualityError?.let { error ->
                Spacer(Modifier.height(10.dp))
                Text(
                    error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("quality_error")
                        .semantics { contentDescription = "quality error" },
                )
            }
            state.qualityReport?.let { report ->
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (fa) "کیفیت اینترنت تو: ${report.gradeFa}"
                        else "Your internet: ${report.gradeEn}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color(0xFF14B8A6),
                        modifier = Modifier.testTag("quality_grade")
                            .semantics { contentDescription = "quality grade" },
                    )
                    Chip("${report.score}/100")
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "TCP ${report.tcp.medianMs?.toString() ?: "—"}ms · " +
                        "jitter ${report.tcp.jitterMs}ms · " +
                        "TCP loss ${report.tcp.lossPercent}% · " +
                        "UDP ${report.udp.medianMs?.toString() ?: "—"}ms/" +
                        "${report.udp.lossPercent}% · " +
                        "DNS ${report.dns.medianMs?.toString() ?: "—"}ms",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("quality_numbers")
                        .semantics { contentDescription = "quality numbers" },
                )
                Spacer(Modifier.height(10.dp))
                report.transports.forEach { t ->
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .testTag("quality_transport_${t.protocol.key}")
                            .semantics {
                                contentDescription =
                                    "quality transport ${t.protocol.key}"
                            },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            protocolLabel(t.protocol, state.lang),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            if (t.bestEndpoint != null) {
                                "${t.bestRttMs?.toInt()}ms · ${t.bestEndpoint} · " +
                                    "port ${t.portsAnswered.joinToString("/")}"
                            } else {
                                if (fa) "جواب نداد" else "no answer"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (t.bestEndpoint != null) {
                                Color(0xFF14B8A6)
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    if (fa) report.summaryFa else report.summaryEn,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("quality_summary")
                        .semantics { contentDescription = "quality summary" },
                )
                if (report.recommended != null) {
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = onQualityApply,
                        enabled = !state.qualityApplied,
                        modifier = Modifier.fillMaxWidth().height(52.dp)
                            .testTag("quality_apply_button")
                            .semantics {
                                contentDescription = "quality apply button"
                            },
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Text(
                            when {
                                state.qualityApplied && fa ->
                                    "پیشنهاد اعمال شد ✓"
                                state.qualityApplied -> "Recommendation applied ✓"
                                fa -> "اعمال پیشنهاد: " +
                                    protocolLabel(
                                        report.recommended.protocol, "fa",
                                    )
                                else -> "Apply: " + protocolLabel(
                                    report.recommended.protocol, "en",
                                )
                            },
                            fontWeight = FontWeight.ExtraBold,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
    state: UiState,
    connection: ConnectionState,
    onNavigate: (Screen) -> Unit,
    onLanguage: (String) -> Unit,
    onAllowLan: (Boolean) -> Unit,
    onSignOut: () -> Unit,
    onScanMode: (AetherScanMode) -> Unit,
    onScanStart: () -> Unit,
    onScanCancel: () -> Unit,
    onUseEndpoint: (ScanResult) -> Unit,
    onClearEndpoint: () -> Unit,
    onQualityStart: () -> Unit = {},
    onQualityCancel: () -> Unit = {},
    onQualityApply: () -> Unit = {},
) {
    val strings = state.strings
    val context = LocalContext.current
    var confirmSignOut by remember { mutableStateOf(false) }

    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text(strings.signOut) },
            text = { Text(strings.signOutConfirm) },
            confirmButton = {
                TextButton(onClick = {
                    confirmSignOut = false
                    onSignOut()
                }) { Text(strings.signOut) }
            },
            dismissButton = {
                TextButton(onClick = { confirmSignOut = false }) { Text(strings.cancel) }
            },
        )
    }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                title = { Text(strings.settings, fontWeight = FontWeight.ExtraBold) },
                navigationIcon = {
                    IconButton(
                        onClick = { onNavigate(Screen.MAIN) },
                        modifier = Modifier.testTag("back_button").semantics { contentDescription = "back button" },
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = strings.back)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                strings.sharedSettings,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("shared_settings_note")
                    .semantics { contentDescription = "shared settings note" },
            )
            SettingsCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(strings.language, style = MaterialTheme.typography.titleMedium)
                    LanguageToggle(state.lang, onLanguage)
                }
            }
            SettingsCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(strings.allowLan, style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            strings.allowLanHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.allowLan,
                        onCheckedChange = onAllowLan,
                        modifier = Modifier.testTag("allow_lan_switch").semantics { contentDescription = "allow lan switch" },
                    )
                }
            }
            QualityCard(
                state, connection, onQualityStart, onQualityCancel,
                onQualityApply,
            )
            ScannerCard(
                state, connection, onScanMode, onScanStart, onScanCancel,
                onUseEndpoint, onClearEndpoint,
            )
            SettingsCard {
                Text("Aether", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text(
                    strings.aetherLicense,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Intent.ACTION_VIEW,
                                        android.net.Uri.parse(AetherInfo.SOURCE_URL),
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                        .testTag("aether_license")
                        .semantics { contentDescription = "aether license" },
                )
            }
            SettingsCard {
                Text(strings.killSwitch, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text(
                    strings.killSwitchHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_VPN_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                ) { Text(strings.openVpnSettings) }
            }
            state.session?.let { session ->
                SettingsCard {
                    Text(strings.account, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(session.username, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(4.dp))
                    val traffic = if (session.trafficMax < 0) strings.unlimited
                    else "${session.trafficUsed / 1_000_000} / ${session.trafficMax / 1_000_000} MB"
                    Text(
                        "${strings.traffic}: $traffic",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (state.diagnostics.isNotBlank()) {
                SettingsCard {
                    Text(strings.diagnostics, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        state.diagnostics,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("diagnostics_text").semantics { contentDescription = "diagnostics text" },
                    )
                }
            }
            SettingsCard {
                Text(strings.addTile, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text(
                    strings.addTileHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                var tileResult by remember { mutableStateOf<String?>(null) }
                OutlinedButton(
                    onClick = {
                        if (android.os.Build.VERSION.SDK_INT >= 33) {
                            val manager = context.getSystemService(
                                android.app.StatusBarManager::class.java
                            )
                            manager.requestAddTileService(
                                android.content.ComponentName(
                                    context, BadbanTileService::class.java,
                                ),
                                "Badban",
                                android.graphics.drawable.Icon.createWithResource(
                                    context, R.drawable.ic_tile_badban,
                                ),
                                { it.run() },
                            ) { result ->
                                tileResult = if (result ==
                                    android.app.StatusBarManager
                                        .TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                                    result == android.app.StatusBarManager
                                        .TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
                                ) {
                                    strings.tileAdded
                                } else {
                                    null
                                }
                            }
                        }
                    },
                    enabled = android.os.Build.VERSION.SDK_INT >= 33,
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                        .testTag("add_tile_button")
                        .semantics { contentDescription = "add tile button" },
                    shape = RoundedCornerShape(14.dp),
                ) { Text(strings.addTile) }
                tileResult?.let { result ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        result,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            if (state.session != null) Button(
                onClick = { confirmSignOut = true },
                modifier = Modifier.fillMaxWidth().height(52.dp)
                    .testTag("sign_out_button").semantics { contentDescription = "sign out button" },
                shape = RoundedCornerShape(16.dp),
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = Color.White,
                ),
            ) { Text(strings.signOut) }
            Text(
                "Badban ${BuildConfig.VERSION_NAME} · sing-box 1.14.11 · Aether ${AetherInfo.VERSION} (${AetherInfo.LICENSE})",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(modifier = Modifier.padding(18.dp)) { content() }
    }
}
