package app.windbro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostSelectionTest {
    private fun probe(name: String, ip: String?, ms: Long) = TunnelService.HostProbe(
        host = SingBoxConfig.ResolvedHost(name, "203.0.113.10"),
        publicIp = ip,
        elapsedMs = ms,
        error = if (ip == null) "failed" else null,
    )

    @Test fun fastestSuccessfulHostWins() {
        val best = TunnelService.chooseFastest(
            listOf(
                probe("ams-001.windscribe.com", "198.51.100.1", 900),
                probe("ams-002.windscribe.com", "198.51.100.2", 350),
                probe("ams-003.windscribe.com", null, 100),
            )
        )
        assertEquals("ams-002.windscribe.com", best?.host?.hostname)
        assertEquals("198.51.100.2", best?.publicIp)
    }

    @Test fun noSuccessfulProbeGivesNull() {
        assertNull(
            TunnelService.chooseFastest(
                listOf(probe("ams-001.windscribe.com", null, 100))
            )
        )
        assertNull(TunnelService.chooseFastest(emptyList()))
    }
}
