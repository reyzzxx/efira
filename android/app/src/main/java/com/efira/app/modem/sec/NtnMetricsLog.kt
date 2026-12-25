package com.efira.app.modem.sec

import com.efira.app.modem.qc.NbiotReads
import com.efira.app.modem.qc.RootShell

/**
 * What the modem tells a Pixel's satellite service about the NB-IoT cell it is on, read (root) from the system log on a
 * thread of its own: `Modem-NTN-Metrics`, one JSON line every ten seconds from about half a minute after the satellite
 * mode came on. It has what the modem's diagnostic items lack: the EARFCN, the RSSI, and an SINR that follows the signal
 * (Android's stays at −1 dB while this one falls to −15), and how well it holds the frequency.
 */
class NtnMetricsLog(private val read: () -> String? = { RootShell.run(COMMAND, 5_000)?.out }, private val run: (() -> Unit) -> Unit = { Thread(it, "ntn-metrics").start() }) {
    /** [at]: ms. dBm, dB; null where the line has none. [reads]: of the MIB and of SIB1, good and broken. */
    class Metrics(
        val at: Long, val earfcn: Int, val rsrp: Int?, val rsrq: Int?, val rssi: Int?, val sinr: Int?,
        val frequencyOffset: Int? = null, val reads: NbiotReads? = null,
    )

    @Volatile
    private var found: Metrics? = null

    @Volatile
    private var reading = false

    private var nextAt = 0L

    /** The start of the stay it was last asked for. */
    private var askedFor: Long? = null

    /**
     * The last line as of [now] (System.currentTimeMillis) of the NB-IoT cell a SIM is on [since] then; null while on
     * none. Returns at once.
     */
    fun item(since: Long?, now: Long): SdmItem? {
        // A new stay is asked for at once; and a clock set back must not make it wait.
        if (since != askedFor || nextAt - now > SELDOM_MS) nextAt = now
        askedFor = since
        if (since == null) return null
        if (now >= nextAt && !reading) {
            reading = true
            // A service that has been silent for minutes is asked only now and then.
            nextAt = now + if (now - maxOf(since, found?.at ?: 0) < SILENT_MS) EVERY_MS else SELDOM_MS
            run {
                try {
                    latest(read().orEmpty(), since)?.let { found = it }
                } catch (_: Exception) {
                    // The next one asks again.
                } finally {
                    reading = false
                }
            }
        }
        // Never another cell's, also where an answer came after the SIM had left.
        return found?.takeIf { it.at >= since }?.let { item(it, now) }
    }

    companion object {
        /** The last 30 s alone: searching a whole buffer of 16 MB took a Pixel 9 seven seconds. */
        private const val COMMAND = "logcat -b main -t \"\$((\$(date +%s) - 30)).000\" -v epoch -s SconeSatelliteMetricsConverter:I | grep -F Modem-NTN-Metrics | tail -n 3"
        private const val EVERY_MS = 5_000L
        private const val SELDOM_MS = 60_000L
        private const val SILENT_MS = 180_000L

        /** Absent from a line. */
        internal const val NONE = Short.MAX_VALUE.toInt()

        private val LINE = Regex("""^\s*(\d+)\.(\d{3}).*Modem-NTN-Metrics: (\{.*\})""")

        /** The newest line of [log] (`-v epoch`) not older than [since], ms; null if none names a channel. */
        internal fun latest(log: String, since: Long): Metrics? = log.lineSequence().mapNotNull { line ->
            val (seconds, millis, json) = LINE.find(line)?.destructured ?: return@mapNotNull null
            fun field(name: String): Int? = Regex("\"$name\":\\s*(-?\\d{1,9})[,}]").find(json)?.groupValues?.get(1)?.toInt()
            // 0 is what the modem writes for a level it hasn't measured.
            fun level(name: String): Int? = field(name)?.takeIf { it in -200..-1 }
            Metrics(
                (seconds.toLongOrNull() ?: return@mapNotNull null) * 1000 + millis.toLong(),
                field("earfcn")?.takeIf { it > 0 } ?: return@mapNotNull null,
                level("rsrp"), level("rsrq"), level("rssi"), field("sinr")?.takeIf { it in -50..50 },
                field("frequency_offset")?.takeIf { it in -LARGEST..LARGEST },
                listOf("mib_read_success_cnt", "mib_crc_failure_cnt", "sib1_read_success_cnt", "sib1_crc_failure_cnt").mapNotNull(::field)
                    .takeIf { it.size == 4 }?.let { NbiotReads(it[0], it[1], it[2], it[3]) },
            )
        }.lastOrNull { it.at >= since }

        /** What fits an item's 16 bits beside [NONE]. */
        private const val LARGEST = 32_000

        /**
         * For the round ([SdmDecode.ntnMetricsKey]): the EARFCN in 32 bits, then in 16 each RSRP, RSRQ, RSSI and SINR,
         * the frequency offset and the four counts of [NbiotReads]. A last 1 keeps
         * zeros before it. The first items ended with the SINR.
         */
        internal fun item(metrics: Metrics, now: Long): SdmItem {
            val halves = intArrayOf(metrics.earfcn and 0xFFFF, metrics.earfcn ushr 16) +
                listOf(metrics.rsrp, metrics.rsrq, metrics.rssi, metrics.sinr, metrics.frequencyOffset).map { it ?: NONE } +
                (metrics.reads?.run { listOf(mib, mibFailed, sib1, sib1Failed) } ?: List(4) { null }).map { it?.coerceIn(0, LARGEST) ?: NONE }
            val age = (now - metrics.at).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            return SdmItem(age, ByteArray(2 * halves.size) { (halves[it / 2] ushr (8 * (it % 2))).toByte() } + 1)
        }
    }
}
