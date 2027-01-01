package app.windbro

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/** Single source of truth for connection state, shared by the service,
 *  the UI, the Quick Settings tile and the fake tunnel used in tests.
 *  Transitions are guarded by [ConnectionTransitions]; illegal jumps
 *  (e.g. straight to Connected) are refused.
 *
 *  Epoch guard (beta.8): every connect attempt begins a new epoch and
 *  every disconnect invalidates the current one. Async work captures
 *  its epoch and must check [isCurrent] after every suspension/blocking
 *  step before touching state or starting the engine, so a disconnect
 *  issued mid-connect always wins and a stale attempt can never
 *  resurrect a tunnel the user already cancelled. Rapid taps simply
 *  mint newer epochs; only the newest can ever take effect. */
object TunnelBus {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val epochCounter = AtomicLong(0)

    /** Notified after every state change (QS tile sync). Set once by
     *  the Application; null in unit tests. */
    @Volatile var onStateChanged: ((ConnectionState) -> Unit)? = null

    /** Starts a new connect attempt; returns its epoch. */
    fun beginAttempt(): Long = epochCounter.incrementAndGet()

    /** Kills whatever attempt is in flight; returns the new epoch. */
    fun invalidate(): Long = epochCounter.incrementAndGet()

    fun currentEpoch(): Long = epochCounter.get()

    fun isCurrent(epoch: Long): Boolean = epoch == epochCounter.get()

    @Synchronized
    fun transition(to: ConnectionState): Boolean {
        val from = _state.value
        if (from == to) return true
        if (!ConnectionTransitions.canTransition(from, to)) return false
        _state.value = to
        onStateChanged?.invoke(to)
        return true
    }

    @Synchronized
    fun force(to: ConnectionState) {
        if (_state.value == to) return
        _state.value = to
        onStateChanged?.invoke(to)
    }
}

interface TunnelController {
    /** Aether tab: direct MASQUE/WARP, no account. */
    fun connectAether(allowLan: Boolean)
    /** Windscribe tab: [combined] = Windscribe+Aether (UDP), else TCP-only. */
    fun connectWindscribe(
        center: DataCenter, creds: ProxyCreds, allowLan: Boolean, combined: Boolean,
    )
    /** Aether tab reverse combination (beta.17): Aether first with
     *  the selected protocol, then Windscribe on top; final exit
     *  is Windscribe. Only reachable with a signed-in account.
     *  beta.18: only the session hash is handed over (in memory);
     *  the service fetches proxy credentials AFTER Aether is up,
     *  through the Aether SOCKS5 -- never on the raw network
     *  before the first leg. */
    fun connectAetherWindscribe(
        center: DataCenter, authHash: String, allowLan: Boolean,
    )
    fun disconnect()
}

const val AETHER_CENTER_KEY = "aether"

/** Deterministic fake used by instrumented tests and previews. It walks
 *  the same state machine, including the probe step, and honours the
 *  epoch guard exactly like the real service: a disconnect issued
 *  mid-connect wins and the stale attempt never reaches Connected. */
class FakeTunnelController(
    private val probeIp: String = "203.0.113.7",
    private val delayMs: Long = 350,
) : TunnelController {
    override fun connectAether(allowLan: Boolean) =
        startFake(AETHER_CENTER_KEY, TunnelMode.AETHER_ONLY)

    override fun connectWindscribe(
        center: DataCenter, creds: ProxyCreds, allowLan: Boolean, combined: Boolean,
    ) = startFake(
        center.key,
        if (combined) TunnelMode.WINDSCRIBE_AETHER else TunnelMode.WINDSCRIBE_TCP,
    )

    override fun connectAetherWindscribe(
        center: DataCenter, authHash: String, allowLan: Boolean,
    ) = startFake(center.key, TunnelMode.AETHER_WINDSCRIBE)

    private fun startFake(centerKey: String, mode: TunnelMode) {
        val epoch = TunnelBus.beginAttempt()
        if (!TunnelBus.transition(ConnectionState.Connecting(centerKey, mode))) {
            TunnelBus.force(ConnectionState.Connecting(centerKey, mode))
        }
        Thread {
            Thread.sleep(delayMs)
            if (!TunnelBus.isCurrent(epoch)) return@Thread
            if (!TunnelBus.transition(ConnectionState.Probing(centerKey, mode))) return@Thread
            Thread.sleep(delayMs)
            if (!TunnelBus.isCurrent(epoch)) return@Thread
            TunnelBus.transition(
                ConnectionState.Connected(
                    centerKey, probeIp, System.currentTimeMillis(),
                    // viaAether = an Aether leg is in the chain;
                    // the exit label comes from the mode itself.
                    viaAether = mode != TunnelMode.WINDSCRIBE_TCP,
                    mode = mode,
                )
            )
        }.apply { isDaemon = true }.start()
    }

    override fun disconnect() {
        val epoch = TunnelBus.invalidate()
        val current = TunnelBus.state.value
        val key = when (current) {
            is ConnectionState.Connected -> current.centerKey
            is ConnectionState.Connecting -> current.centerKey
            is ConnectionState.Probing -> current.centerKey
            is ConnectionState.Reconnecting -> current.centerKey
            is ConnectionState.Failed -> current.centerKey
            else -> null
        }
        if (TunnelBus.transition(ConnectionState.Disconnecting(key))) {
            Thread {
                Thread.sleep(150)
                // A newer connect attempt owns the state now; this
                // stale disconnect must not switch it off.
                if (!TunnelBus.isCurrent(epoch)) return@Thread
                TunnelBus.transition(ConnectionState.Disconnected)
            }.apply { isDaemon = true }.start()
        } else {
            TunnelBus.force(ConnectionState.Disconnected)
        }
    }
}
