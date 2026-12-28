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

    @Test fun changedIpUpdatesDisplayWithoutReconnect() {
        assertEquals(
            WatchdogPolicy.Action.UPDATE_IP,
            WatchdogPolicy.decide("198.51.100.2", "198.51.100.1", 0),
        )
    }

    @Test fun oneFailureConfirmsSecondReconnects() {
        assertEquals(
            WatchdogPolicy.Action.CONFIRM_FAILURE,
            WatchdogPolicy.decide(null, "198.51.100.1", 1),
        )
        assertEquals(
            WatchdogPolicy.Action.RECONNECT,
            WatchdogPolicy.decide(null, "198.51.100.1", 2),
        )
    }

    @Test fun backoffIsBoundedAndGrowing() {
        assertTrue(WatchdogPolicy.backoffMs(1) < WatchdogPolicy.backoffMs(2))
        assertTrue(WatchdogPolicy.backoffMs(2) < WatchdogPolicy.backoffMs(3))
        assertEquals(WatchdogPolicy.backoffMs(4), WatchdogPolicy.backoffMs(9))
    }

    @Test fun reconnectingTransitions() {
        val connected = ConnectionState.Connected("k", "198.51.100.1", 1L)
        val reconnecting = ConnectionState.Reconnecting("k", 1)
        assertTrue(ConnectionTransitions.canTransition(connected, reconnecting))
        // IP update while staying connected.
        assertTrue(
            ConnectionTransitions.canTransition(
                connected, ConnectionState.Connected("k", "198.51.100.2", 1L)
            )
        )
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
