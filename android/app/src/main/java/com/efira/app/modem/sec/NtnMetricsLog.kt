package com.efira.app.modem.sec

import com.efira.app.modem.qc.RootShell

/**
 * What the modem tells a Pixel's satellite service about the NB-IoT cell it is on, read (root) from the system log on a
 * thread of its own: `Modem-NTN-Metrics`, one JSON line every ten seconds from about half a minute after the satellite
 * mode came on. It has what the modem's diagnostic items lack: the EARFCN, the RSSI, and an SINR that follows the signal
 * (Android's stays at −1 dB while this one falls to −15).
 */
class NtnMetricsLog(private val read: () -> String? = { RootShell.run(COMMAND, 5_000)?.out }, private val run: (() -> Unit) -> Unit = { Thread(it, "ntn-metrics").start() }) {
    /** [at]: ms. dBm, dB; null where the line has none. */
    class Metrics(val at: Long, val earfcn: Int, val rsrp: Int?, val rsrq: Int?, val rssi: Int?, val sinr: Int?)

    @Volatile
    private var found: Metrics? = null

    @Volatile
    private var reading = false

    @Volatile
    private var startedAt = 0L
    private var nextAt = 0L

    /** The last line as of [now] (System.currentTimeMillis) while a SIM is [on] NB-IoT. Returns at once. */
    fun item(on: Boolean, now: Long): SdmItem? {
        if (!on) {
            startedAt = 0
            found = null
            return null
        }
        if (startedAt == 0L) {
            startedAt = now
            nextAt = now
        }
        if (now >= nextAt && !reading) {
            reading = true
            nextAt = now + EVERY_MS
            val since = startedAt
            run {
                try {
                    val line = latest(read().orEmpty(), since)
                    // The SIM may have left the cell meanwhile.
                    if (line != null && since == startedAt) found = line
                } catch (_: Exception) {
                    // The next one asks again.
                } finally {
                    reading = false
                }
            }
        }
        return found?.let { item(it, now) }
    }

    companion object {
        /** The last 30 s alone: searching a whole buffer of 16 MB took a Pixel 9 seven seconds. */
        private const val COMMAND = "logcat -b main -t \"\$((\$(date +%s) - 30)).000\" -v epoch -s SconeSatelliteMetricsConverter:I | grep -F Modem-NTN-Metrics | tail -n 3"
        private const val EVERY_MS = 5_000L

        /** Absent from a line. */
        internal const val NONE = Short.MAX_VALUE.toInt()

        private val LINE = Regex("""^\s*(\d+)\.(\d{3}).*Modem-NTN-Metrics: (\{.*\})""")

        /** The newest line of [log] (`-v epoch`) not older than [since], ms; null if none names a channel. */
        internal fun latest(log: String, since: Long): Metrics? = log.lineSequence().mapNotNull { line ->
            val (seconds, millis, json) = LINE.find(line)?.destructured ?: return@mapNotNull null
            fun field(name: String): Int? = Regex("\"$name\":(-?\\d{1,9})[,}]").find(json)?.groupValues?.get(1)?.toInt()
            // 0 is what the modem writes for a level it hasn't measured.
            fun level(name: String): Int? = field(name)?.takeIf { it in -200..-1 }
            Metrics(
                (seconds.toLongOrNull() ?: return@mapNotNull null) * 1000 + millis.toLong(),
                field("earfcn")?.takeIf { it > 0 } ?: return@mapNotNull null,
                level("rsrp"), level("rsrq"), level("rssi"), field("sinr")?.takeIf { it in -50..50 },
            )
        }.lastOrNull { it.at >= since }

        /** For the round ([SdmDecode.ntnMetricsKey]): the EARFCN in 32 bits, then RSRP, RSRQ, RSSI and SINR in 16 each. */
        internal fun item(metrics: Metrics, now: Long): SdmItem {
            val halves = intArrayOf(metrics.earfcn and 0xFFFF, metrics.earfcn ushr 16) +
                listOf(metrics.rsrp, metrics.rsrq, metrics.rssi, metrics.sinr).map { it ?: NONE }
            val age = (now - metrics.at).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            return SdmItem(age, ByteArray(2 * halves.size) { (halves[it / 2] ushr (8 * (it % 2))).toByte() })
        }
    }
}
