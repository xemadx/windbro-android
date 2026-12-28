package app.windbro

import android.net.TrafficStats
import android.os.Process
import java.util.Locale

/** Live throughput sampling for the connected screen.
 *
 *  libbox runs inside this app's process and the app itself is excluded
 *  from the VPN (addDisallowedApplication), so every tunneled byte
 *  crosses the network on sockets owned by our own UID. That makes
 *  [TrafficStats.getUidRxBytes]/[TrafficStats.getUidTxBytes] for our UID
 *  an accurate, almost free measure of tunnel throughput (plus the
 *  small direct API traffic). Sampling is one pair of counter reads per
 *  second, only while the connected screen is visible — no measurable
 *  cost to the tunnel itself.
 *
 *  Returns null rates on devices where TrafficStats is unsupported. */
object SpeedMeter {
    data class Sample(val rxBytes: Long, val txBytes: Long, val atMs: Long)
    data class Rates(val downBytesPerSec: Long?, val upBytesPerSec: Long?)

    fun sample(nowMs: Long = System.currentTimeMillis()): Sample {
        val uid = Process.myUid()
        return Sample(
            rxBytes = TrafficStats.getUidRxBytes(uid),
            txBytes = TrafficStats.getUidTxBytes(uid),
            atMs = nowMs,
        )
    }

    /** Pure rate calculation (unit-tested). Null when counters are
     *  unsupported (-1), went backwards (reset), or no time elapsed. */
    fun rates(previous: Sample, current: Sample): Rates {
        val elapsedMs = current.atMs - previous.atMs
        if (elapsedMs <= 0) return Rates(null, null)
        fun rate(before: Long, after: Long): Long? {
            if (before < 0 || after < before) return null
            return (after - before) * 1000 / elapsedMs
        }
        return Rates(
            downBytesPerSec = rate(previous.rxBytes, current.rxBytes),
            upBytesPerSec = rate(previous.txBytes, current.txBytes),
        )
    }

    /** Human rate, e.g. "0 B/s", "512 KB/s", "3.4 MB/s". */
    fun format(bytesPerSec: Long?): String {
        if (bytesPerSec == null || bytesPerSec < 0) return "—"
        return when {
            bytesPerSec < 1_000 -> "$bytesPerSec B/s"
            bytesPerSec < 1_000_000 ->
                String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1_000.0)
            bytesPerSec < 1_000_000_000 ->
                String.format(Locale.US, "%.1f MB/s", bytesPerSec / 1_000_000.0)
            else ->
                String.format(Locale.US, "%.2f GB/s", bytesPerSec / 1_000_000_000.0)
        }
    }
}
