package app.windbro

/** Which client tab is active on the main screen (beta.12). Aether is
 *  the default client; Windscribe is added by signing in on its tab. */
enum class ClientTab { AETHER, WINDSCRIBE }

/** The three real tunnel shapes. AETHER_ONLY needs no account;
 *  WINDSCRIBE_TCP is the classic TCP-only proxy tunnel;
 *  WINDSCRIBE_AETHER carries Aether/WARP through the Windscribe
 *  proxy so UDP works with a Windscribe exit path. */
enum class TunnelMode {
    AETHER_ONLY, WINDSCRIBE_TCP, WINDSCRIBE_AETHER,
    /** beta.17 reverse chain (Aether tab): Aether first with the
     *  selected protocol, then the Windscribe HTTPS proxy on top
     *  of it; the final exit is Windscribe. Mirror image of
     *  WINDSCRIBE_AETHER. Only offered after a Windscribe account
     *  is signed in. */
    AETHER_WINDSCRIBE,
}

/** Connection state machine. "Connected" is only reachable through
 *  Probing with a verified public IP — never straight from engine start. */
sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data class Connecting(val centerKey: String, val mode: TunnelMode = TunnelMode.WINDSCRIBE_TCP) : ConnectionState
    /** [detail] is a live human line for long multi-attempt
     *  connects (beta.15 strong WireGuard: which endpoint/profile
     *  is being tried now), shown instead of the generic probing
     *  text. Null keeps the old behaviour. */
    data class Probing(
        val centerKey: String,
        val mode: TunnelMode = TunnelMode.WINDSCRIBE_TCP,
        val detail: String? = null,
    ) : ConnectionState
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
        val mode: TunnelMode = if (viaAether) TunnelMode.WINDSCRIBE_AETHER
        else TunnelMode.WINDSCRIBE_TCP,
    ) : ConnectionState
    /** Watchdog confirmed the tunnel died; reconnecting to the SAME pinned host. */
    data class Reconnecting(val centerKey: String, val attempt: Int, val mode: TunnelMode = TunnelMode.WINDSCRIBE_TCP) : ConnectionState
    data class Disconnecting(val centerKey: String?) : ConnectionState
    data class Failed(val centerKey: String?, val message: String, val mode: TunnelMode = TunnelMode.WINDSCRIBE_TCP) : ConnectionState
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
                to is ConnectionState.Disconnecting || to is ConnectionState.Disconnected ||
                // beta.15: strong-WG attempt updates stay in Probing.
                to is ConnectionState.Probing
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
