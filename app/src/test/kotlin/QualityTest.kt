package app.windbro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityTest {
    @Test fun sampleMedianJitterLoss() {
        val s = QualitySample("tcp", listOf(50, 60, 55, 65), 5)
        assertEquals(60L, s.medianMs)
        assertEquals(20, s.lossPercent)
        assertEquals(8L, s.jitterMs) // |10|+|5|+|10| / 3
        val empty = QualitySample("udp", emptyList(), 4)
        assertEquals(100, empty.lossPercent)
        assertEquals(null, empty.medianMs)
    }

    @Test fun transportScoreNeedsRealAnswerAndPrefersFastTcp() {
        assertEquals(
            0,
            QualityScoring.transportScore(
                AetherProtocol.MASQUE_H2, null, 0, emptyList(),
            ),
        )
        val h2 = QualityScoring.transportScore(
            AetherProtocol.MASQUE_H2, 57.0, 3, listOf(443, 8443),
        )
        val wgSlow = QualityScoring.transportScore(
            AetherProtocol.WIREGUARD, 400.0, 1, listOf(2408),
        )
        assertTrue(h2 > wgSlow)
    }

    @Test fun overallScoreAndGrade() {
        val dns = QualitySample("dns", listOf(40, 45), 2)
        val tcp = QualitySample("tcp", listOf(50, 55, 52), 3)
        val udp = QualitySample("udp", listOf(48, 52), 2)
        val transports = AetherProtocol.entries.map {
            TransportQuality(it, "162.159.198.2:443", 55.0, 2, listOf(443), 1000, null, 80)
        }
        val score = QualityScoring.overallScore(dns, tcp, udp, transports)
        assertTrue("score=$score", score >= 85)
        assertEquals("عالی", QualityScoring.grade(score).first)
        val dead = QualityScoring.overallScore(
            QualitySample("dns", emptyList(), 5),
            QualitySample("tcp", emptyList(), 12),
            QualitySample("udp", emptyList(), 8),
            transports.map { it.copy(bestEndpoint = null, bestRttMs = null) },
        )
        assertTrue(dead < 30)
    }

    @Test fun h2LadderStaysOnBestEndpointAndBudgetBounded() {
        val rotation = listOf(
            "162.159.198.2:443", "162.159.192.1:443", "188.114.96.1:443",
        )
        val ladder = AetherPolicy.buildSmartAttempts(
            AetherProtocol.MASQUE_H2, rotation[0], scanEndpoints = rotation,
        )
        // First two attempts: same best endpoint, default then
        // gfw+fragment (beta.19 h2 fix).
        assertEquals(rotation[0], ladder[0].endpoint)
        assertEquals(null, ladder[0].noize)
        assertEquals(rotation[0], ladder[1].endpoint)
        assertEquals("gfw", ladder[1].noize)
        assertTrue(ladder[1].fragment)
        // First attempt deadline covers the core 45s startup.
        assertTrue(
            AetherPolicy.smartAttemptDeadlineMs(
                AetherProtocol.MASQUE_H2, true, firstAttempt = true,
            ) >= 60_000L
        )
        // Overall connect budget is bounded and finite.
        assertEquals(150_000L, AetherPolicy.connectBudgetMs(AetherProtocol.MASQUE_H2))
        assertTrue(
            AetherPolicy.connectBudgetMs(AetherProtocol.GOOL) <= 240_000L
        )
    }
}
