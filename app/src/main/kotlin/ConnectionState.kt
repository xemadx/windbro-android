package app.windbro

/** Connection state machine. "Connected" is only reachable through
 *  Probing with a verified public IP — never straight from engine start. */
sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data class Connecting(val centerKey: String) : ConnectionState
    data class Probing(val centerKey: String) : ConnectionState
    /** [publicIp] is the real exit IP: the WARP exit in Aether mode
     *  ([viaAether] true, UDP active), otherwise the Windscribe exit.
     *  [fallback] true means Aether was enabled but failed and the
     *  tunnel fell back to TCP-only automatically. */
    data class Connected(
        val centerKey: String,
        val publicIp: String,
        val sinceMs: Long,
        val viaAether: Boolean = false,
        val fallback: Boolean = false,
    ) : ConnectionState
    /** Watchdog confirmed the tunnel died; reconnecting to the SAME pinned host. */
    data class Reconnecting(val centerKey: String, val attempt: Int) : ConnectionState
    data class Disconnecting(val centerKey: String?) : ConnectionState
    data class Failed(val centerKey: String?, val message: String) : ConnectionState
}

object ConnectionTransitions {
    fun canTransition(from: ConnectionState, to: ConnectionState): Boolean = when (from) {
        is ConnectionState.Disconnected ->
            to is ConnectionState.Connecting || to is ConnectionState.Disconnected
        is ConnectionState.Connecting ->
            to is ConnectionState.Probing || to is ConnectionState.Failed ||
                to is ConnectionState.Disconnecting || to is ConnectionState.Disconnected
        is ConnectionState.Probing ->
            to is ConnectionState.Connected || to is ConnectionState.Failed ||
                to is ConnectionState.Disconnecting || to is ConnectionState.Disconnected
        is ConnectionState.Connected ->
            to is ConnectionState.Disconnecting || to is ConnectionState.Disconnected ||
                to is ConnectionState.Failed || to is ConnectionState.Connecting ||
                // IP update from the watchdog, or watchdog reconnect.
                to is ConnectionState.Connected || to is ConnectionState.Reconnecting
        is ConnectionState.Reconnecting ->
            to is ConnectionState.Connected || to is ConnectionState.Reconnecting ||
                to is ConnectionState.Failed || to is ConnectionState.Disconnecting ||
                to is ConnectionState.Disconnected
        is ConnectionState.Disconnecting ->
            to is ConnectionState.Disconnected || to is ConnectionState.Failed
        is ConnectionState.Failed ->
            to is ConnectionState.Connecting || to is ConnectionState.Disconnected
    }

    val ConnectionState.isBusy: Boolean
        get() = this is ConnectionState.Connecting || this is ConnectionState.Probing ||
            this is ConnectionState.Disconnecting || this is ConnectionState.Reconnecting
}
