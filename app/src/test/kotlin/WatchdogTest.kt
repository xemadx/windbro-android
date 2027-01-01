package app.windbro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchdogTest {
    @Test fun sameIpIsHealthy() {
        assertEquals(
            WatchdogPolicy.Action.HEALTHY,
            WatchdogPolicy.decide("198.51.100.1", "198.51.100.1", 0),
        )
    }

    @Test fun providerRotationNeverReconnectsOrChangesSessionIp() {
        // beta.19: a different probe IP is provider-side rotation
        // for new connections; the session IP stays pinned and
        // the tunnel is never torn down for it.
        assertEquals(
            WatchdogPolicy.Action.PROVIDER_ROTATED_IP,
            WatchdogPolicy.decide("198.51.100.2", "198.51.100.1", 0),
        )
    }

    @Test fun transientFailuresRideOutPersistentFailureReconnects() {
        // beta.18 reconnected after 2 failures (~35s) and changed
        // the exit IP on a transient blip. Now ~3 minutes of
        // consecutive failures are required.
        for (failures in 1 until WatchdogPolicy.FAILURES_BEFORE_RECONNECT) {
            assertEquals(
                WatchdogPolicy.Action.CONFIRM_FAILURE,
                WatchdogPolicy.decide(null, "198.51.100.1", failures),
            )
        }
        assertEquals(
            WatchdogPolicy.Action.RECONNECT,
            WatchdogPolicy.decide(
                null, "198.51.100.1",
                WatchdogPolicy.FAILURES_BEFORE_RECONNECT,
            ),
        )
        assertTrue(WatchdogPolicy.FAILURES_BEFORE_RECONNECT >= 6)
    }

    @Test fun backoffIsBoundedAndGrowing() {
        assertTrue(WatchdogPolicy.backoffMs(1) < WatchdogPolicy.backoffMs(2))
        assertTrue(WatchdogPolicy.backoffMs(2) < WatchdogPolicy.backoffMs(3))
        assertEquals(WatchdogPolicy.backoffMs(5), WatchdogPolicy.backoffMs(9))
    }

    @Test fun reconnectingTransitions() {
        val connected = ConnectionState.Connected("k", "198.51.100.1", 1L)
        val reconnecting = ConnectionState.Reconnecting("k", 1)
        assertTrue(ConnectionTransitions.canTransition(connected, reconnecting))
        assertTrue(ConnectionTransitions.canTransition(reconnecting, connected))
        assertTrue(
            ConnectionTransitions.canTransition(
                reconnecting, ConnectionState.Disconnecting("k")
            )
        )
        assertFalse(
            ConnectionTransitions.canTransition(
                ConnectionState.Disconnected, reconnecting
            )
        )
    }
}
