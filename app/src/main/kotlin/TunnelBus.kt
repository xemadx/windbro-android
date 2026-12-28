package app.windbro

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Single source of truth for connection state, shared by the service,
 *  the UI and the fake tunnel used in tests. Transitions are guarded by
 *  [ConnectionTransitions]; illegal jumps (e.g. straight to Connected)
 *  are refused. */
object TunnelBus {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    @Synchronized
    fun transition(to: ConnectionState): Boolean {
        val from = _state.value
        if (from == to) return true
        if (!ConnectionTransitions.canTransition(from, to)) return false
        _state.value = to
        return true
    }

    @Synchronized
    fun force(to: ConnectionState) {
        _state.value = to
    }
}

interface TunnelController {
    fun connect(center: DataCenter, creds: ProxyCreds, allowLan: Boolean)
    fun disconnect()
}

/** Deterministic fake used by instrumented tests and previews. It walks
 *  the same state machine, including the probe step. */
class FakeTunnelController(
    private val probeIp: String = "203.0.113.7",
    private val delayMs: Long = 350,
) : TunnelController {
    override fun connect(center: DataCenter, creds: ProxyCreds, allowLan: Boolean) {
        if (!TunnelBus.transition(ConnectionState.Connecting(center.key))) return
        Thread {
            Thread.sleep(delayMs)
            if (!TunnelBus.transition(ConnectionState.Probing(center.key))) return@Thread
            Thread.sleep(delayMs)
            TunnelBus.transition(
                ConnectionState.Connected(center.key, probeIp, System.currentTimeMillis())
            )
        }.apply { isDaemon = true }.start()
    }

    override fun disconnect() {
        val current = TunnelBus.state.value
        val key = when (current) {
            is ConnectionState.Connected -> current.centerKey
            is ConnectionState.Connecting -> current.centerKey
            is ConnectionState.Probing -> current.centerKey
            is ConnectionState.Reconnecting -> current.centerKey
            else -> null
        }
        if (TunnelBus.transition(ConnectionState.Disconnecting(key))) {
            Thread {
                Thread.sleep(150)
                TunnelBus.transition(ConnectionState.Disconnected)
            }.apply { isDaemon = true }.start()
        } else {
            TunnelBus.force(ConnectionState.Disconnected)
        }
    }
}
