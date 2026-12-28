package app.windbro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeedMeterTest {
    @Test fun ratesFromCounters() {
        val rates = SpeedMeter.rates(
            SpeedMeter.Sample(rxBytes = 1_000_000, txBytes = 500_000, atMs = 10_000),
            SpeedMeter.Sample(rxBytes = 3_000_000, txBytes = 750_000, atMs = 11_000),
        )
        assertEquals(2_000_000L, rates.downBytesPerSec)
        assertEquals(250_000L, rates.upBytesPerSec)
    }

    @Test fun unsupportedOrResetCountersGiveNull() {
        val unsupported = SpeedMeter.rates(
            SpeedMeter.Sample(-1, -1, 0),
            SpeedMeter.Sample(-1, -1, 1000),
        )
        assertNull(unsupported.downBytesPerSec)
        assertNull(unsupported.upBytesPerSec)
        val reset = SpeedMeter.rates(
            SpeedMeter.Sample(5_000, 5_000, 0),
            SpeedMeter.Sample(100, 100, 1000),
        )
        assertNull(reset.downBytesPerSec)
        assertNull(reset.upBytesPerSec)
        val noTime = SpeedMeter.rates(
            SpeedMeter.Sample(0, 0, 1000),
            SpeedMeter.Sample(1000, 1000, 1000),
        )
        assertNull(noTime.downBytesPerSec)
    }

    @Test fun formatRates() {
        assertEquals("—", SpeedMeter.format(null))
        assertEquals("0 B/s", SpeedMeter.format(0))
        assertEquals("512 KB/s", SpeedMeter.format(512_000))
        assertEquals("3.4 MB/s", SpeedMeter.format(3_400_000))
    }
}
