package app.windbro

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** beta.8 logic: epoch guard (disconnect always wins), captcha/2FA
 *  recovery, free-first ordering, Persian errors, QS tile decisions,
 *  bounded timed ping. */
class Beta8LogicTest {

    private fun center(code: String, city: String, pro: Boolean) = DataCenter(
        id = city.hashCode().toLong(), countryCode = code, countryName = code,
        city = city, nick = "", proOnly = pro,
        hosts = listOf(ProxyHost("${city.lowercase()}-001.windscribe.com", 10)),
    )

    @Test fun epochGuardDisconnectAlwaysWins() {
        val attempt = TunnelBus.beginAttempt()
        assertTrue(TunnelBus.isCurrent(attempt))
        TunnelBus.invalidate() // disconnect mid-connect
        assertFalse(TunnelBus.isCurrent(attempt))
        val newer = TunnelBus.beginAttempt() // rapid re-tap
        assertTrue(TunnelBus.isCurrent(newer))
        assertFalse(TunnelBus.isCurrent(attempt))
    }

    @Test fun fakeTunnelDisconnectMidConnectNeverConnects() {
        TunnelBus.force(ConnectionState.Disconnected)
        val fake = FakeTunnelController(delayMs = 200)
        val target = FakeRepository.SAMPLE.first()
        fake.connectWindscribe(target, ProxyCreds("u", "p"), false, true)
        fake.disconnect() // immediately, mid-connect
        Thread.sleep(900)
        assertEquals(ConnectionState.Disconnected, TunnelBus.state.value)
    }

    @Test fun fakeTunnelRapidTapsSettleDeterministically() {
        TunnelBus.force(ConnectionState.Disconnected)
        val fake = FakeTunnelController(delayMs = 120)
        val target = FakeRepository.SAMPLE.first()
        repeat(10) {
            fake.connectWindscribe(target, ProxyCreds("u", "p"), false, true)
            fake.disconnect()
        }
        Thread.sleep(900)
        assertEquals(ConnectionState.Disconnected, TunnelBus.state.value)
        // And a clean connect still reaches Connected via Probing.
        fake.connectWindscribe(target, ProxyCreds("u", "p"), false, true)
        Thread.sleep(700)
        assertTrue(TunnelBus.state.value is ConnectionState.Connected)
        fake.disconnect()
        Thread.sleep(400)
        assertEquals(ConnectionState.Disconnected, TunnelBus.state.value)
    }

    @Test fun fakeAetherConnectsWithoutAccount() {
        TunnelBus.force(ConnectionState.Disconnected)
        val fake = FakeTunnelController(delayMs = 60)
        fake.connectAether(false)
        Thread.sleep(500)
        val connected = TunnelBus.state.value as ConnectionState.Connected
        assertEquals(TunnelMode.AETHER_ONLY, connected.mode)
        assertTrue(connected.viaAether)
        fake.disconnect()
        Thread.sleep(400)
        assertEquals(ConnectionState.Disconnected, TunnelBus.state.value)
    }

    @Test fun captchaAndTwoFactorRecovery() {
        assertEquals(
            ErrorClassifier.LoginRecovery.FRESH_CAPTCHA,
            ErrorClassifier.loginRecovery(
                ErrorClassifier.classify(ApiException.Api("captcha", "captcha solution incorrect"))
            ),
        )
        assertEquals(
            ErrorClassifier.LoginRecovery.SHOW_TWO_FACTOR_FIELD,
            ErrorClassifier.loginRecovery(
                ErrorClassifier.classify(ApiException.Api("2fa", "2fa code invalid"))
            ),
        )
        assertEquals(
            ErrorClassifier.LoginRecovery.BACK_TO_FORM,
            ErrorClassifier.loginRecovery(
                ErrorClassifier.classify(ApiException.Api("401", "invalid credentials"))
            ),
        )
    }

    @Test fun freshCaptchaIsANewChallenge() {
        val a = CaptchaChallenge(70, byteArrayOf(1), byteArrayOf(2))
        Thread.sleep(2)
        val b = CaptchaChallenge(70, byteArrayOf(1), byteArrayOf(2))
        assertFalse(a == b) // slider must reset for the fresh challenge
    }

    @Test fun freeServersFirstForFreeAccountOnly() {
        val centers = listOf(
            center("US", "LosAngeles", pro = true),
            center("NL", "Amsterdam", pro = false),
            center("CH", "Zurich", pro = true),
            center("DE", "Frankfurt", pro = false),
        )
        val freeOrder = ServerOrdering.orderForAccount(centers, isPremium = false)
        assertEquals(
            listOf("Amsterdam", "Frankfurt", "LosAngeles", "Zurich"),
            freeOrder.map { it.city },
        )
        assertEquals(
            "Amsterdam",
            ServerOrdering.defaultSelection(centers, isPremium = false)?.city,
        )
        // Premium keeps incoming order.
        assertEquals(centers, ServerOrdering.orderForAccount(centers, isPremium = true))
    }

    @Test fun persianErrorsAreClear() {
        fun fa(e: Exception) = ErrorClassifier.friendly(e, "fa")
        assertTrue(fa(ApiException.Api("captcha", "x")).contains("کپچا"))
        assertTrue(fa(ApiException.Api("2fa", "x")).contains("دومرحله‌ای"))
        assertTrue(fa(ApiException.Api("401", "invalid credentials")).contains("رمز عبور"))
        assertTrue(fa(ApiException.Network("request failed")).contains("اینترنت"))
        assertTrue(fa(ApiException.Api("429", "too many")).contains("صبر"))
        assertTrue(fa(Exception("probe failed: no host answered")).contains("بررسی IP"))
        assertTrue(fa(Exception("premium only")).contains("Pro"))
        // Unknown errors keep a redacted detail, never a secret.
        val unknown = fa(Exception("weird password=<redacted>"))
        assertFalse(unknown.contains("hunter2"))
    }

    @Test fun tileActionDecisions() {
        val off = ConnectionState.Disconnected
        // Aether tab (default): no account, no server needed.
        assertEquals(
            TileLogic.Action.CONNECT,
            TileLogic.actionFor(off, hasSession = false, hasSelectedServer = false, vpnConsentGranted = true),
        )
        assertEquals(
            TileLogic.Action.OPEN_APP,
            TileLogic.actionFor(off, hasSession = false, hasSelectedServer = false, vpnConsentGranted = false),
        )
        // Windscribe tab: session + selected server required.
        assertEquals(
            TileLogic.Action.CONNECT,
            TileLogic.actionFor(off, true, true, true, ClientTab.WINDSCRIBE),
        )
        assertEquals(
            TileLogic.Action.OPEN_APP,
            TileLogic.actionFor(off, false, true, true, ClientTab.WINDSCRIBE),
        )
        assertEquals(
            TileLogic.Action.OPEN_APP,
            TileLogic.actionFor(off, true, false, true, ClientTab.WINDSCRIBE),
        )
        assertEquals(
            TileLogic.Action.OPEN_APP,
            TileLogic.actionFor(off, true, true, false, ClientTab.WINDSCRIBE),
        )
        // Disconnect wins from every busy/connected state.
        for (state in listOf(
            ConnectionState.Connected("k", "1.2.3.4", 0),
            ConnectionState.Connecting("k"),
            ConnectionState.Probing("k"),
            ConnectionState.Reconnecting("k", 1),
        )) {
            assertEquals(
                TileLogic.Action.DISCONNECT,
                TileLogic.actionFor(state, true, true, true),
            )
        }
        // Extra tap while disconnecting is ignored, never flips back on.
        assertEquals(
            TileLogic.Action.IGNORE,
            TileLogic.actionFor(ConnectionState.Disconnecting("k"), true, true, true),
        )
        assertEquals(
            TileLogic.Action.CONNECT,
            TileLogic.actionFor(ConnectionState.Failed("k", "x"), true, true, true),
        )
    }

    @Test fun tilePresentationMirrorsState() {
        val connected = TileLogic.presentation(
            ConnectionState.Connected("k", "1.2.3.4", 0), "Netherlands · Canal", "fa",
            ClientTab.WINDSCRIBE,
        )
        assertEquals(TileLogic.Visual.ACTIVE, connected.visual)
        assertEquals("Netherlands · Canal", connected.subtitle)
        val busy = TileLogic.presentation(ConnectionState.Connecting("k"), "NL", "fa", ClientTab.WINDSCRIBE)
        assertEquals(TileLogic.Visual.ACTIVE, busy.visual) // tappable: disconnect wins
        assertTrue(busy.subtitle.contains("اتصال"))
        val off = TileLogic.presentation(
            ConnectionState.Disconnected, "NL · Canal", "fa", ClientTab.WINDSCRIBE,
        )
        // Aether tab subtitle names the active client.
        val aetherOff = TileLogic.presentation(ConnectionState.Disconnected, null, "fa")
        assertEquals("Aether · WARP", aetherOff.subtitle)
        assertEquals(TileLogic.Visual.INACTIVE, off.visual)
        assertEquals("NL · Canal", off.subtitle)
    }

    @Test fun pingIsBoundedParallelAndTimed() = runBlocking {
        val centers = (1..24).map { center("NL", "City$it", pro = false) }
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val seen = AtomicInteger(0)
        val started = System.currentTimeMillis()
        val results = Ping.pingAll(
            centers, parallelism = 4, timeoutMs = 120,
            ping = {
                val now = inFlight.incrementAndGet()
                maxInFlight.updateAndGet { maxOf(it, now) }
                try {
                    delay(5_000) // hung host: timeout must cut it
                    42L
                } finally {
                    inFlight.decrementAndGet()
                }
            },
            onResult = { _, _ -> seen.incrementAndGet() },
        )
        val elapsed = System.currentTimeMillis() - started
        assertEquals(24, results.size)
        assertTrue(results.values.all { it == null }) // all timed out
        assertEquals(24, seen.get()) // progressive results all landed
        assertTrue("max parallelism ${maxInFlight.get()}", maxInFlight.get() <= 4)
        assertTrue("elapsed ${elapsed}ms", elapsed < 4_000)
    }
}
