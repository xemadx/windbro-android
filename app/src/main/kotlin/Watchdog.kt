package app.windbro

/** Pure decision logic for the connection watchdog (unit-tested).
 *
 *  beta.19 stability-first redesign. Emad's first priority: the
 *  session IP and the connection must NOT change mid-work, and
 *  there must be no periodic reconnect/reselect. beta.18 tore the
 *  whole tunnel down after only TWO failed probes (~35s) -- a
 *  transient blip, a slow filtered path, or the single probe
 *  target (api.ipify.org) being unreachable was enough to kill a
 *  healthy tunnel, force a reconnect, and change the exit IP;
 *  after a few minutes he had to toggle the connection by hand.
 *
 *  Now:
 *  - the session IP is PINNED at connect time. A probe answering
 *    with a different IP means the provider rotated the exit for
 *    NEW connections (server-side, outside our control): it is
 *    logged with a timestamp, the displayed session IP does not
 *    change, and the tunnel is never reconnected for it;
 *  - probe failures must persist for [FAILURES_BEFORE_RECONNECT]
 *    consecutive checks (about three minutes, each check trying
 *    two independent targets) before anything is torn down, so
 *    transient loss / network switching / Doze wakeups ride out
 *    on the SAME tunnel, gateway, host and IP;
 *  - a genuinely dead Aether process is detected immediately
 *    (process liveness, not a probe guess) and reconnected to
 *    the SAME endpoint/combo/host/chain, showing Reconnecting;
 *  - reconnect attempts are bounded but patient, always to the
 *    same pinned host/endpoint -- never a reselect, never a
 *    mid-session fallback that would change the exit IP. */
object WatchdogPolicy {
    const val PROBE_INTERVAL_MS = 30_000L
    const val CONFIRM_DELAY_MS = 10_000L
    const val FAILURES_BEFORE_RECONNECT = 6
    const val MAX_RECONNECT_ATTEMPTS = 8

    enum class Action { HEALTHY, PROVIDER_ROTATED_IP, CONFIRM_FAILURE, RECONNECT }

    fun decide(probeIp: String?, currentIp: String, consecutiveFailures: Int): Action =
        when {
            probeIp != null && probeIp == currentIp -> Action.HEALTHY
            probeIp != null -> Action.PROVIDER_ROTATED_IP
            consecutiveFailures >= FAILURES_BEFORE_RECONNECT -> Action.RECONNECT
            else -> Action.CONFIRM_FAILURE
        }

    /** Backoff before reconnect attempt [attempt] (1-based), capped. */
    fun backoffMs(attempt: Int): Long =
        when (attempt.coerceAtLeast(1)) {
            1 -> 2_000L
            2 -> 5_000L
            3 -> 10_000L
            4 -> 20_000L
            else -> 30_000L
        }
}
