package app.windbro

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val ProtocolGradient = listOf(Color(0xFF0D9488), Color(0xFF0284C7))

private fun protocolIcon(protocol: AetherProtocol): ImageVector = when (protocol) {
    AetherProtocol.MASQUE_H2 -> Icons.Filled.Bolt
    AetherProtocol.MASQUE_H3 -> Icons.Filled.Speed
    AetherProtocol.WIREGUARD -> Icons.Filled.Lock
    AetherProtocol.GOOL -> Icons.Filled.Hub
    AetherProtocol.MIM -> Icons.Filled.Layers
}

private fun protocolDesc(protocol: AetherProtocol, strings: Strings): String =
    when (protocol) {
        AetherProtocol.MASQUE_H2 -> strings.protoMasqueH2Desc
        AetherProtocol.MASQUE_H3 -> strings.protoMasqueH3Desc
        AetherProtocol.WIREGUARD -> strings.protoWireguardDesc
        AetherProtocol.GOOL -> strings.protoGoolDesc
        AetherProtocol.MIM -> strings.protoMimDesc
    }

fun protocolTitle(protocol: AetherProtocol): String = when (protocol) {
    AetherProtocol.MASQUE_H2 -> "MASQUE HTTP/2"
    AetherProtocol.MASQUE_H3 -> "MASQUE HTTP/3"
    AetherProtocol.WIREGUARD -> "WireGuard"
    AetherProtocol.GOOL -> "gool"
    AetherProtocol.MIM -> "mim"
}

/**
 * Protocol selector on the Aether tab (beta.14): every protocol
 * except Tor/Psiphon, MASQUE HTTP/2 default. The selected protocol
 * is exactly the one that connects. Locked while a tunnel is live
 * so a tap can never disturb the running connection.
 */
@Composable
fun ProtocolSelector(
    state: UiState,
    connection: ConnectionState,
    onProtocol: (AetherProtocol) -> Unit,
    onWgStrong: (Boolean) -> Unit = {},
) {
    val strings = state.strings
    val locked = connection !is ConnectionState.Disconnected &&
        connection !is ConnectionState.Failed
    Card(
        modifier = Modifier.fillMaxWidth()
            .testTag("protocol_selector")
            .semantics { contentDescription = "protocol selector" },
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier.size(38.dp).clip(RoundedCornerShape(12.dp))
                        .background(Brush.horizontalGradient(ProtocolGradient)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Hub, contentDescription = null,
                        tint = Color.White, modifier = Modifier.size(21.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        strings.protocolTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                    )
                    Text(
                        strings.protocolHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Column(
                modifier = Modifier.alpha(if (locked) 0.55f else 1f),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                AetherProtocol.entries.forEach { protocol ->
                    val selected = state.aetherProtocol == protocol
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                if (selected) {
                                    Brush.horizontalGradient(
                                        listOf(
                                            Color(0xFF0D9488).copy(alpha = 0.18f),
                                            Color(0xFF0284C7).copy(alpha = 0.18f),
                                        )
                                    )
                                } else {
                                    Brush.horizontalGradient(
                                        listOf(
                                            MaterialTheme.colorScheme.surfaceVariant
                                                .copy(alpha = 0.55f),
                                            MaterialTheme.colorScheme.surfaceVariant
                                                .copy(alpha = 0.55f),
                                        )
                                    )
                                }
                            )
                            .border(
                                width = if (selected) 1.6.dp else 1.dp,
                                brush = if (selected) {
                                    Brush.horizontalGradient(ProtocolGradient)
                                } else {
                                    Brush.horizontalGradient(
                                        listOf(
                                            MaterialTheme.colorScheme.outline
                                                .copy(alpha = 0.35f),
                                            MaterialTheme.colorScheme.outline
                                                .copy(alpha = 0.35f),
                                        )
                                    )
                                },
                                shape = RoundedCornerShape(16.dp),
                            )
                            .clickable(enabled = !locked) { onProtocol(protocol) }
                            .padding(horizontal = 14.dp, vertical = 11.dp)
                            .testTag("protocol_${protocol.key}")
                            .semantics {
                                contentDescription = "protocol ${protocol.key}"
                                role = Role.RadioButton
                                stateDescription = if (selected) "selected" else "not selected"
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier.size(36.dp).clip(CircleShape)
                                .background(
                                    if (selected) {
                                        Brush.horizontalGradient(ProtocolGradient)
                                    } else {
                                        Brush.horizontalGradient(
                                            listOf(
                                                MaterialTheme.colorScheme.surfaceVariant,
                                                MaterialTheme.colorScheme.surfaceVariant,
                                            )
                                        )
                                    }
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                protocolIcon(protocol), contentDescription = null,
                                modifier = Modifier.size(19.dp),
                                tint = if (selected) Color.White
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    protocolTitle(protocol),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                )
                                if (protocol == AetherProtocol.MASQUE_H2) {
                                    Spacer(Modifier.width(8.dp))
                                    Box(
                                        modifier = Modifier.clip(RoundedCornerShape(8.dp))
                                            .background(Color(0xFF0D9488).copy(alpha = 0.18f))
                                            .padding(horizontal = 7.dp, vertical = 1.dp),
                                    ) {
                                        Text(
                                            strings.protocolDefaultBadge,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFF14B8A6),
                                        )
                                    }
                                }
                            }
                            Text(
                                protocolDesc(protocol, strings),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (selected) {
                            Icon(
                                Icons.Filled.Check, contentDescription = null,
                                tint = Color(0xFF14B8A6),
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }
            }
            if (locked) {
                Spacer(Modifier.height(10.dp))
                Text(
                    strings.protocolLockedHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("protocol_locked_hint")
                        .semantics { contentDescription = "protocol locked hint" },
                )
            }
            if (state.aetherProtocol == AetherProtocol.WIREGUARD) {
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            Brush.horizontalGradient(
                                listOf(
                                    Color(0xFF0D9488).copy(alpha = 0.16f),
                                    Color(0xFF0284C7).copy(alpha = 0.16f),
                                )
                            )
                        )
                        .border(
                            width = 1.2.dp,
                            brush = Brush.horizontalGradient(ProtocolGradient),
                            shape = RoundedCornerShape(16.dp),
                        )
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                        .testTag("wg_strong_card")
                        .semantics { contentDescription = "strong wireguard card" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            strings.wgStrongTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.ExtraBold,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            strings.wgStrongDesc,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Switch(
                        checked = state.wgStrong,
                        onCheckedChange = if (locked) null else onWgStrong,
                        enabled = !locked,
                        modifier = Modifier.testTag("wg_strong_switch")
                            .semantics {
                                contentDescription = "strong wireguard switch"
                                stateDescription =
                                    if (state.wgStrong) "on" else "off"
                            },
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                strings.autoScanHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("auto_scan_hint")
                    .semantics { contentDescription = "auto scan hint" },
            )
            val saved = state.savedEndpoint
            if (saved != null && state.savedEndpointProtocol == state.aetherProtocol) {
                // beta.18: compact one-line chip. The old box
                // repeated the full saved-endpoint explanation
                // next to the IP and grew huge on the Aether page.
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xFF0D9488).copy(alpha = 0.14f))
                        .border(
                            1.dp, Color(0xFF0D9488).copy(alpha = 0.35f),
                            RoundedCornerShape(999.dp),
                        )
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("saved_endpoint_chip")
                        .semantics { contentDescription = "saved endpoint chip" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Filled.Radar, contentDescription = null,
                        tint = Color(0xFF14B8A6), modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        strings.scanSavedEndpointShort,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        saved,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (state.savedEndpointRttMs > 0) {
                        Text(
                            "${state.savedEndpointRttMs.toInt()} ${strings.ms}",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF14B8A6),
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Endpoint scanner in the shared Settings (beta.14): core `--scan`
 * with a real handshake, five modes turbo..ironclad, live log,
 * results with RTT, pick-and-save the best endpoint, clear it.
 * Blocked with a clear Persian message while a tunnel is live.
 */
@Composable
fun ScannerCard(
    state: UiState,
    connection: ConnectionState,
    onScanMode: (AetherScanMode) -> Unit,
    onScanStart: () -> Unit,
    onScanCancel: () -> Unit,
    onUseEndpoint: (ScanResult) -> Unit,
    onClearEndpoint: () -> Unit,
) {
    val strings = state.strings
    val blocked = connection !is ConnectionState.Disconnected &&
        connection !is ConnectionState.Failed
    Card(
        modifier = Modifier.fillMaxWidth()
            .testTag("scanner_card")
            .semantics { contentDescription = "endpoint scanner card" },
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier.size(38.dp).clip(RoundedCornerShape(12.dp))
                        .background(Brush.horizontalGradient(ProtocolGradient)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Radar, contentDescription = null,
                        tint = Color.White, modifier = Modifier.size(21.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        strings.scannerTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                    )
                    Text(
                        "${strings.protocolTitle}: ${protocolTitle(state.aetherProtocol)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF14B8A6),
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.testTag("scanner_protocol")
                            .semantics { contentDescription = "scanner protocol" },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                strings.scannerHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
              listOf(
                AetherScanMode.entries.take(3),
                AetherScanMode.entries.drop(3),
              ).forEach { modes ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                modes.forEach { mode ->
                    val selected = state.scanMode == mode
                    Box(
                        modifier = Modifier.clip(RoundedCornerShape(999.dp))
                            .background(
                                if (selected) {
                                    Brush.horizontalGradient(ProtocolGradient)
                                } else {
                                    Brush.horizontalGradient(
                                        listOf(
                                            MaterialTheme.colorScheme.surfaceVariant,
                                            MaterialTheme.colorScheme.surfaceVariant,
                                        )
                                    )
                                }
                            )
                            .clickable(enabled = !state.scanning) { onScanMode(mode) }
                            .padding(horizontal = 16.dp, vertical = 9.dp)
                            .testTag("scan_mode_${mode.key}")
                            .semantics {
                                contentDescription = "scan mode ${mode.key}"
                                role = Role.RadioButton
                                stateDescription =
                                    if (selected) "selected" else "not selected"
                            },
                    ) {
                        Text(
                            mode.key,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = if (selected) Color.White
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                }
              }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                strings.scanModeHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(14.dp))
            if (blocked && !state.scanning) {
                Text(
                    strings.scanBlockedConnected,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("scan_blocked")
                        .semantics { contentDescription = "scan blocked" },
                )
                Spacer(Modifier.height(10.dp))
            }
            if (state.scanning) {
                OutlinedButton(
                    onClick = onScanCancel,
                    modifier = Modifier.fillMaxWidth().height(50.dp)
                        .testTag("scan_cancel_button")
                        .semantics { contentDescription = "scan cancel button" },
                    shape = RoundedCornerShape(14.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(19.dp), strokeWidth = 2.2.dp,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("${strings.scanning} · ${strings.scanCancel}")
                }
            } else {
                Button(
                    onClick = onScanStart,
                    enabled = !blocked,
                    modifier = Modifier.fillMaxWidth().height(50.dp)
                        .testTag("scan_start_button")
                        .semantics { contentDescription = "scan start button" },
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Filled.Radar, contentDescription = null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(strings.scanStart, fontWeight = FontWeight.Bold)
                }
            }
            state.scanError?.let { error ->
                Spacer(Modifier.height(10.dp))
                Text(
                    error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("scan_error")
                        .semantics { contentDescription = "scan error" },
                )
            }
            val saved = state.savedEndpoint
            if (saved != null) {
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF0D9488).copy(alpha = 0.14f))
                        .border(
                            1.dp, Color(0xFF0D9488).copy(alpha = 0.45f),
                            RoundedCornerShape(14.dp),
                        )
                        .padding(horizontal = 14.dp, vertical = 11.dp)
                        .testTag("saved_endpoint_row")
                        .semantics { contentDescription = "saved endpoint row" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            strings.scanSavedEndpoint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "$saved · ${state.savedEndpointProtocol?.let { protocolTitle(it) } ?: ""}" +
                                if (state.savedEndpointRttMs > 0) {
                                    " · ${state.savedEndpointRttMs.toInt()} ${strings.ms}"
                                } else {
                                    ""
                                },
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    OutlinedButton(
                        onClick = onClearEndpoint,
                        modifier = Modifier.testTag("clear_endpoint_button")
                            .semantics { contentDescription = "clear endpoint button" },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Filled.Close, contentDescription = null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(strings.scanClearEndpoint, fontSize = 12.sp)
                    }
                }
            }
            if (state.scanResults.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Text(
                    strings.scanResultsTitle,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.ExtraBold,
                )
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.scanResults.forEach { result ->
                        val isSaved = saved == result.endpoint &&
                            state.savedEndpointProtocol == state.aetherProtocol
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    MaterialTheme.colorScheme.surfaceVariant
                                        .copy(alpha = 0.55f)
                                )
                                .border(
                                    width = if (result.best) 1.4.dp else 1.dp,
                                    color = if (result.best) Color(0xFF14B8A6)
                                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                                    shape = RoundedCornerShape(14.dp),
                                )
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                                .testTag("scan_result_${result.endpoint}")
                                .semantics {
                                    contentDescription = "scan result ${result.endpoint}"
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                // beta.18: endpoint on its own line
                                // (ellipsis), badge beside the RTT
                                // below it. The old single row let
                                // the long IP + use button squeeze
                                // the «بهترین» badge into vertical
                                // stacked letters.
                                Text(
                                    result.endpoint,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = androidx.compose.ui.text.style
                                        .TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(3.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        if (result.rttMs > 0) {
                                            "${result.rttMs.toInt()} ${strings.ms}"
                                        } else {
                                            "—"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = when {
                                            result.rttMs in 0.1..90.0 -> Color(0xFF14B8A6)
                                            result.rttMs <= 200.0 -> Color(0xFFFACC15)
                                            else -> Color(0xFFF87171)
                                        },
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                    if (result.best) {
                                        Spacer(Modifier.width(8.dp))
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(Color(0xFF14B8A6))
                                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                                .testTag("scan_best_badge")
                                                .semantics {
                                                    contentDescription = "scan best badge"
                                                },
                                        ) {
                                            Text(
                                                strings.scanBestBadge,
                                                fontSize = 11.sp,
                                                lineHeight = 13.sp,
                                                fontWeight = FontWeight.ExtraBold,
                                                color = Color.White,
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                        }
                                    }
                                }
                            }
                            if (isSaved) {
                                Icon(
                                    Icons.Filled.Check, contentDescription = null,
                                    tint = Color(0xFF14B8A6),
                                    modifier = Modifier.size(24.dp)
                                        .testTag("scan_result_saved")
                                        .semantics {
                                            contentDescription = "scan result saved"
                                        },
                                )
                            } else {
                                OutlinedButton(
                                    onClick = { onUseEndpoint(result) },
                                    modifier = Modifier
                                        .testTag("use_endpoint_${result.endpoint}")
                                        .semantics {
                                            contentDescription =
                                                "use endpoint ${result.endpoint}"
                                        },
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text(strings.scanUseEndpoint, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
            if (state.scanLog.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Text(
                    strings.scanLogTitle,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.ExtraBold,
                )
                Spacer(Modifier.height(8.dp))
                val logScroll = rememberScrollState()
                LaunchedEffect(state.scanLog.size) {
                    logScroll.animateScrollTo(logScroll.maxValue)
                }
                Box(
                    modifier = Modifier.fillMaxWidth()
                        .heightIn(min = 90.dp, max = 190.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF0B1220))
                        .padding(12.dp)
                        .testTag("scan_log")
                        .semantics { contentDescription = "scan log" },
                ) {
                    Column(modifier = Modifier.verticalScroll(logScroll)) {
                        state.scanLog.takeLast(80).forEach { line ->
                            Text(
                                line,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                fontFamily = FontFamily.Monospace,
                                color = when {
                                    line.contains("candidate ok") ||
                                        line.contains("best gateway") ||
                                        line.contains("wg endpoint") ->
                                        Color(0xFF5EEAD4)
                                    line.contains("WARN") || line.contains("ERROR") ||
                                        line.contains("[-]") -> Color(0xFFFCA5A5)
                                    else -> Color(0xFFCBD5E1)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
