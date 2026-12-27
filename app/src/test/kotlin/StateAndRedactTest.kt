package app.windbro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StateAndRedactTest {
    @Test fun connectedOnlyViaProbing() {
        assertFalse(ConnectionTransitions.canTransition(
            ConnectionState.Disconnected,
            ConnectionState.Connected("k", "1.2.3.4", 0),
        ))
        assertFalse(ConnectionTransitions.canTransition(
            ConnectionState.Connecting("k"),
            ConnectionState.Connected("k", "1.2.3.4", 0),
        ))
        assertTrue(ConnectionTransitions.canTransition(
            ConnectionState.Probing("k"),
            ConnectionState.Connected("k", "1.2.3.4", 0),
        ))
        assertTrue(ConnectionTransitions.canTransition(
            ConnectionState.Connected("k", "1.2.3.4", 0),
            ConnectionState.Disconnecting("k"),
        ))
    }

    @Test fun busRefusesIllegalJump() {
        TunnelBus.force(ConnectionState.Disconnected)
        assertFalse(TunnelBus.transition(ConnectionState.Connected("k", "1.2.3.4", 0)))
        assertEquals(ConnectionState.Disconnected, TunnelBus.state.value)
        assertTrue(TunnelBus.transition(ConnectionState.Connecting("k")))
        assertTrue(TunnelBus.transition(ConnectionState.Probing("k")))
        assertTrue(TunnelBus.transition(ConnectionState.Connected("k", "1.2.3.4", 0)))
        TunnelBus.force(ConnectionState.Disconnected)
    }

    @Test fun redaction() {
        val out = Redact.text("password=hunter2 session_auth_hash=abc123 Bearer xyz789")
        assertFalse(out.contains("hunter2"))
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("xyz789"))
        assertEquals("ProxyCreds(username=***, password=***)",
            ProxyCreds("u", "p").toString())
    }

    @Test fun probeIpParsing() {
        assertEquals("203.0.113.7", TunnelService.parseProbeIp("203.0.113.7\n"))
        assertEquals("203.0.113.7",
            TunnelService.parseProbeIp("fl=1\nip=203.0.113.7\nloc=NL"))
        assertEquals(null, TunnelService.parseProbeIp("<html>error</html>"))
        assertEquals(null, TunnelService.parseProbeIp(""))
    }

    @Test fun pingSortingAndFastest() {
        val centers = FakeRepository.SAMPLE
        val pings = centers.associate { it.key to null as Long? }.toMutableMap()
        pings[centers[2].key] = 30L
        pings[centers[0].key] = 90L
        assertEquals(centers[2].key, Ping.fastest(centers, pings)?.key)
        val sorted = Ping.sortByPing(centers, pings)
        assertEquals(centers[2].key, sorted[0].key)
        assertEquals(centers[0].key, sorted[1].key)
    }
}
