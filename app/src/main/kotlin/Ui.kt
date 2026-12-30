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
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateFloatAsState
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
    onAetherEnabled: (Boolean) -> Unit,
    onSignOut: () -> Unit,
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
                Screen.LOGIN -> LoginScreen(state, onLogin, onCaptchaSubmit, onCaptchaRefresh, onLanguage)
                Screen.MAIN -> MainScreen(
                    state, connection, onConnectToggle, onNavigate, onRetryServers
                )
                Screen.SERVERS -> ServersScreen(
                    state, connection, onNavigate, onSearch, onSelect,
                    onToggleFavorite, onPingAll, onFastest, onRetryServers,
                    onConnectToggle,
                )
                Screen.SETTINGS -> SettingsScreen(
                    state, onNavigate, onLanguage, onAllowLan, onAetherEnabled, onSignOut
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
private fun LoginScreen(
    state: UiState,
    onLogin: (String, String, String) -> Unit,
    onCaptchaSubmit: (Int, List<Int>, List<Int>) -> Unit,
    onCaptchaRefresh: () -> Unit,
    onLanguage: (String) -> Unit,
) {
    val strings = state.strings
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var twoFactor by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            LanguageToggle(state.lang, onLanguage)
        }
        Spacer(Modifier.height(24.dp))
        BrandHeader(strings)
        Spacer(Modifier.height(32.dp))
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
                    val twoFactorError =
                        state.loginErrorKind == LoginErrorKind.TWO_FACTOR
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
        Spacer(Modifier.height(18.dp))
        Text(
            strings.loginHint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(
    state: UiState,
    connection: ConnectionState,
    onConnectToggle: () -> Unit,
    onNavigate: (Screen) -> Unit,
    onRetryServers: () -> Unit,
) {
    val strings = state.strings
    val selected = state.selected
    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                title = { Text("Badban", fontWeight = FontWeight.ExtraBold) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                actions = {
                    IconButton(
                        onClick = { onNavigate(Screen.SETTINGS) },
                        modifier = Modifier.testTag("settings_button").semantics { contentDescription = "settings button" },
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
            state.session?.let { session ->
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
            }
            Spacer(Modifier.height(20.dp))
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
                is ConnectionState.Connected -> when {
                    connection.viaAether ->
                        "${strings.warpIp}: ${connection.publicIp} · ${strings.udpActive}"
                    connection.fallback ->
                        "${strings.publicIp}: ${connection.publicIp} · ${strings.fallbackTcp}"
                    else -> "${strings.publicIp}: ${connection.publicIp}"
                }
                is ConnectionState.Failed -> connection.message
                else -> if (connection is ConnectionState.Disconnected) strings.tapToConnect
                else strings.tapToDisconnect
            }
            Spacer(Modifier.height(6.dp))
            Text(
                detail,
                style = MaterialTheme.typography.bodyMedium,
                color = if (connection is ConnectionState.Failed) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("connection_detail").semantics { contentDescription = "connection detail" },
            )
            if (connection is ConnectionState.Connected) {
                var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
                LaunchedEffect(connection.sinceMs) {
                    while (true) {
                        now = System.currentTimeMillis()
                        delay(1000)
                    }
                }
                val elapsed = ((now - connection.sinceMs) / 1000).coerceAtLeast(0)
                // Live throughput: one TrafficStats counter read per
                // second, only while connected and this screen is up.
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
            Spacer(Modifier.height(18.dp))
            Card(
                modifier = Modifier.fillMaxWidth()
                    .clickable { onNavigate(Screen.SERVERS) }
                    .testTag("selected_server_card").semantics { contentDescription = "selected server card" },
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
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
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                strings.selectServer,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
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
                    val canConnect = state.selected != null &&
                        (connection is ConnectionState.Disconnected ||
                            connection is ConnectionState.Failed)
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
    state: UiState,
    onNavigate: (Screen) -> Unit,
    onLanguage: (String) -> Unit,
    onAllowLan: (Boolean) -> Unit,
    onAetherEnabled: (Boolean) -> Unit,
    onSignOut: () -> Unit,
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
            SettingsCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(strings.aetherMode, style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            strings.aetherHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.aetherEnabled,
                        onCheckedChange = onAetherEnabled,
                        modifier = Modifier.testTag("aether_switch").semantics { contentDescription = "aether switch" },
                    )
                }
                Spacer(Modifier.height(10.dp))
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
                    Text(session.username, style = MaterialTheme.typography.titleMedium)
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
            Button(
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
