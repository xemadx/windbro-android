package app.windbro

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Badban Quick Settings tile (beta.8).
 *
 * One tap connects with the last selected server or disconnects —
 * disconnect always wins, even mid-connect (epoch guard). The tile
 * mirrors the real [TunnelBus] state: ACTIVE while connected or
 * connecting (busy stays tappable so disconnect can win), INACTIVE
 * while off/disconnecting/failed, with the server name as subtitle.
 * If there is no session, no selected server, or VPN consent has not
 * been granted yet, the tap opens the app instead of guessing.
 */
class BadbanTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        updateTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val store = Store(this)
        val action = TileLogic.actionFor(
            connection = TunnelBus.state.value,
            hasSession = store.loadSession() != null,
            hasSelectedServer = store.loadSelected() != null,
            vpnConsentGranted = VpnService.prepare(this) == null,
            tab = store.activeTab,
        )
        when (action) {
            TileLogic.Action.DISCONNECT -> {
                TileConnector.disconnect(this)
                updateTile()
            }
            TileLogic.Action.CONNECT -> {
                // Show "connecting" on the tile in the tap's own frame;
                // credentials load in the background, cancellable by a
                // second tap (disconnect) via the epoch guard.
                if (store.activeTab == ClientTab.AETHER) {
                    // Reverse combination on: the tile connects the
                    // same chain as the app (Aether first, then
                    // Windscribe) when account + server exist.
                    val reverse = store.aetherCombinedWindscribe &&
                        store.loadSession() != null &&
                        store.loadSelected() != null
                    val key = if (reverse) {
                        store.loadSelected()!!.key
                    } else {
                        AETHER_CENTER_KEY
                    }
                    val mode = if (reverse) {
                        TunnelMode.AETHER_WINDSCRIBE
                    } else {
                        TunnelMode.AETHER_ONLY
                    }
                    TunnelBus.beginAttempt()
                    if (!TunnelBus.transition(
                            ConnectionState.Connecting(key, mode)
                        )
                    ) {
                        TunnelBus.force(ConnectionState.Connecting(key, mode))
                    }
                } else {
                    val selected = store.loadSelected()
                    if (selected != null) {
                        val mode = if (store.windscribeCombined) {
                            TunnelMode.WINDSCRIBE_AETHER
                        } else {
                            TunnelMode.WINDSCRIBE_TCP
                        }
                        TunnelBus.beginAttempt()
                        if (!TunnelBus.transition(ConnectionState.Connecting(selected.key, mode))) {
                            TunnelBus.force(ConnectionState.Connecting(selected.key, mode))
                        }
                    }
                }
                updateTile()
                // TileService has no goAsync (that is BroadcastReceiver);
                // the work runs in the app process, which SystemUI keeps
                // bound while the tile is listening, and the epoch guard
                // makes a second tap (disconnect) win regardless.
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        TileConnector.connect(this@BadbanTileService)
                    } finally {
                        updateTile()
                    }
                }
            }
            TileLogic.Action.OPEN_APP -> openApp()
            TileLogic.Action.IGNORE -> updateTile()
        }
    }

    // PendingIntent overload is API 34+; older Android needs the
    // Intent overload, hence the lint suppression on this branch.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (Build.VERSION.SDK_INT >= 34) {
            val pending = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val store = Store(this)
        val presentation = TileLogic.presentation(
            connection = TunnelBus.state.value,
            selectedTitle = store.loadSelected()?.let {
                "${it.countryName} · ${it.title}"
            },
            lang = store.language,
            tab = store.activeTab,
        )
        tile.state = when (presentation.visual) {
            TileLogic.Visual.ACTIVE -> Tile.STATE_ACTIVE
            TileLogic.Visual.INACTIVE -> Tile.STATE_INACTIVE
        }
        tile.label = "Badban"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_badban)
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = presentation.subtitle
        }
        tile.contentDescription = "Badban ${presentation.subtitle}"
        tile.updateTile()
    }

    companion object {
        /** Ask SystemUI to re-read the tile after a state change. */
        fun requestUpdate(context: Context) {
            runCatching {
                requestListeningState(
                    context,
                    ComponentName(context, BadbanTileService::class.java),
                )
            }
        }
    }
}

/** Background connect/disconnect for the tile, using the stored
 *  session and the last selected server. No password is involved:
 *  proxy credentials come from the session hash, exactly like the
 *  in-app connect path, and "Connected" still requires the real
 *  probe inside [TunnelService]. */
object TileConnector {
    suspend fun connect(context: Context) {
        val store = Store(context)
        // The tile connects whichever tab is active: Aether needs no
        // account; Windscribe uses the stored session + last server.
        if (store.activeTab == ClientTab.AETHER) {
            val session = store.loadSession()
            val selected = store.loadSelected()
            if (store.aetherCombinedWindscribe &&
                session != null && selected != null
            ) {
                val epoch = TunnelBus.currentEpoch()
                try {
                    val creds = RealRepository().getCredentials(session.authHash)
                    if (!TunnelBus.isCurrent(epoch)) return
                    RealTunnelController(context).connectAetherWindscribe(
                        selected, creds, store.allowLan,
                    )
                } catch (e: Exception) {
                    if (TunnelBus.isCurrent(epoch)) {
                        TunnelBus.force(
                            ConnectionState.Failed(
                                selected.key,
                                ErrorClassifier.friendly(e, store.language),
                                TunnelMode.AETHER_WINDSCRIBE,
                            )
                        )
                    }
                }
                return
            }
            RealTunnelController(context).connectAether(store.allowLan)
            return
        }
        val session = store.loadSession() ?: return
        val selected = store.loadSelected() ?: return
        val epoch = TunnelBus.currentEpoch()
        try {
            val creds = RealRepository().getCredentials(session.authHash)
            if (!TunnelBus.isCurrent(epoch)) return
            RealTunnelController(context).connectWindscribe(
                selected, creds, store.allowLan, store.windscribeCombined,
            )
        } catch (e: Exception) {
            if (TunnelBus.isCurrent(epoch)) {
                TunnelBus.force(
                    ConnectionState.Failed(
                        selected.key,
                        ErrorClassifier.friendly(e, store.language),
                        if (store.windscribeCombined) TunnelMode.WINDSCRIBE_AETHER
                        else TunnelMode.WINDSCRIBE_TCP,
                    )
                )
            }
        }
    }

    fun disconnect(context: Context) {
        TunnelBus.invalidate()
        val conn = TunnelBus.state.value
        val key = when (conn) {
            is ConnectionState.Connected -> conn.centerKey
            is ConnectionState.Connecting -> conn.centerKey
            is ConnectionState.Probing -> conn.centerKey
            is ConnectionState.Reconnecting -> conn.centerKey
            is ConnectionState.Failed -> conn.centerKey
            else -> null
        }
        if (!TunnelBus.transition(ConnectionState.Disconnecting(key))) {
            TunnelBus.force(ConnectionState.Disconnecting(key))
        }
        RealTunnelController(context).disconnect()
    }
}
