package app.windbro

/** Pure decision logic for the connection watchdog (unit-tested).
 *
 *  The watchdog probes the pinned host every [PROBE_INTERVAL_MS] with a
 *  fresh CONNECT+TLS request through the proxy. That never touches
 *  existing app connections and never switches host. Outcomes:
 *  - probe answers with the same IP: healthy, nothing changes;
 *  - probe answers with a different IP: Windscribe rotated the exit
 *    IP server-side — update the displayed IP, keep the tunnel up
 *    (existing connections keep their old exit until they close);
 *  - probe fails once: could be a transient blip — confirm quickly;
 *  - probe fails [FAILURES_BEFORE_RECONNECT] times in a row: the
 *    tunnel is dead — reconnect to the SAME pinned host with backoff,
 *    never show a false "Connected". */
object WatchdogPolicy {
    const val PROBE_INTERVAL_MS = 30_000L
    const val CONFIRM_DELAY_MS = 5_000L
    const val FAILURES_BEFORE_RECONNECT = 2
    const val MAX_RECONNECT_ATTEMPTS = 5

    enum class Action { HEALTHY, UPDATE_IP, CONFIRM_FAILURE, RECONNECT }

    fun decide(probeIp: String?, currentIp: String, consecutiveFailures: Int): Action =
        when {
            probeIp != null && probeIp == currentIp -> Action.HEALTHY
            probeIp != null -> Action.UPDATE_IP
            consecutiveFailures >= FAILURES_BEFORE_RECONNECT -> Action.RECONNECT
            else -> Action.CONFIRM_FAILURE
        }

    /** Backoff before reconnect attempt [attempt] (1-based), capped. */
    fun backoffMs(attempt: Int): Long =
        when (attempt.coerceAtLeast(1)) {
            1 -> 2_000L
            2 -> 5_000L
            3 -> 10_000L
            else -> 20_000L
        }
}
