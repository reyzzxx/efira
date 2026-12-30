package com.efira.app.modem

import com.efira.app.modem.log.Timed
import com.efira.app.modem.qc.lteBandForEarfcn
import com.efira.app.modem.qc.nrBandForArfcn
import com.efira.app.modem.qc.nrBandsForArfcn
import kotlin.math.abs

/** A cell as a handover names it: by channel (where known) and PCI. [band]: the channel's, "B20" or "n28". */
data class HandoverCell(val rat: Rat, val channel: Int?, val pci: Int?, val band: String? = null) {
    /** The same cell: without a channel, one on the same frequency. NR names one by its SSB or by its middle. */
    fun isSame(other: HandoverCell): Boolean {
        if (rat != other.rat || pci == null || pci != other.pci) return false
        if (channel == null || other.channel == null || channel == other.channel) return true
        return rat == Rat.NR && abs(channel - other.channel) * rasterKhz(channel) <= NR_HALF_CARRIER_KHZ &&
            nrBandsForArfcn(channel.toLong()).any { it in nrBandsForArfcn(other.channel.toLong()) }
    }

    private companion object {
        const val NR_HALF_CARRIER_KHZ = 50_000

        /** The step between NR channels: TS 38.104, table 5.4.2.1-1. */
        fun rasterKhz(channel: Int): Int = if (channel < 600_000) 5 else if (channel < 2_016_667) 15 else 60
    }
}

/** What the phone reported last before a handover: the measurement event ("A3") and both cells' level in dBm. */
class HandoverReport(val at: Long, val event: String, val sourceDbm: Int?, val targetDbm: Int?)

/** A handover the network ordered, and what became of it. */
class Handover(
    val at: Long,
    val kind: Kind,
    val from: HandoverCell?,
    val to: HandoverCell?,
    val report: HandoverReport?,
    val end: End,
    /** When the phone confirmed or gave it up; null with [End.UNKNOWN]. */
    val endAt: Long?,
    /** Back to the cell the one before had left: how long the phone was away from it. */
    val awayMs: Long?,
) {
    enum class Kind(val from: Rat, val to: Rat, val ordered: String, val done: String, val failed: String) {
        LTE(Rat.LTE, Rat.LTE, "LTE_Handover_Attempt", "LTE_Handover_Complete", "LTE_Handover_Failure"),
        NR(Rat.NR, Rat.NR, "NR_Handover_Request", "NR_Handover_Success", "NR_Handover_Failure"),
        NR_TO_LTE(Rat.NR, Rat.LTE, "IRAT_NR_to_LTE_HO_Request", "IRAT_NR_to_LTE_HO_Success", "IRAT_NR_to_LTE_HO_Failure"),
    }

    /** [UNKNOWN]: the log ends before it, or has something else in its place. */
    enum class End { DONE, FAILED, UNKNOWN }

    /** Whether [event] told how it ended; one that failed after the phone confirmed it has two. */
    internal fun endedWith(event: ModemEvent) = (event.title == kind.done || event.title == kind.failed) && endAt != null && event.at <= endAt

    /** To the cell the phone is on already (new keys, another configuration): no change of cell. */
    val within: Boolean get() = from != null && to != null && from.isSame(to)
}

/** The handovers of one SIM's log, in order. */
class Handovers(
    val all: List<Handover>,
    /** Ends the modem told of without the command before them, done and failed. */
    val untoldDone: Int,
    val untoldFailed: Int,
) {
    /** Those to another cell: what the figures count. */
    val changes: List<Handover> = all.filter { !it.within }

    fun count(end: Handover.End): Int = changes.count { it.end == end }

    /** The share of those with a known end that were done, 0–1; null without any. */
    val success: Double? get() {
        val done = count(Handover.End.DONE)
        val known = done + count(Handover.End.FAILED)
        return if (known == 0) null else done.toDouble() / known
    }

    /** Ping-pong: those back to the cell left at most [windowMs] before. */
    fun returns(windowMs: Long): List<Handover> = changes.filter { it.awayMs != null && it.awayMs <= windowMs }

    companion object {
        /** The events they are made of. */
        val TITLES: Set<String> = Handover.Kind.entries.flatMapTo(HashSet()) { listOf(it.ordered, it.done, it.failed) }

        /** A measurement report this long before a command led to it. */
        private const val REPORT_MOST_MS = 2_000L

        /** Readings come once a second: for this long after a handover they may still have the cell before it. */
        private const val READING_LAG_MS = 2_000L

        /** One connection's end, another's beginning. */
        private val CONNECTION = setOf(
            "ERRC_Connection_Attempt", "ERRC_Connection_Setup_OK", "ERRC_Connection_Complete",
            "NRRC_Connection_Attempt", "NRRC_Connection_Setup_OK", "NRRC_Connection_Complete",
        )

        /** The SIM is on a cell of its own choice after these, or on none. */
        private val APART = CONNECTION + setOf("LTE_Cell_Selection", "NR_Cell_Selection", "LTE_Cell_Reselection", "NR_Cell_Reselection", "No_Service_Mode")

        /** … and after these where it was on that technology: an LTE connection's NR leg is lost alone. */
        private val LOST = mapOf("LTE_Radio_Link_Failure" to Rat.LTE, "NR_Radio_Link_Failure" to Rat.NR)
        private val ORDERED = Handover.Kind.entries.associateBy { it.ordered }
        private val DONE = Handover.Kind.entries.associateBy { it.done }
        private val FAILED = Handover.Kind.entries.associateBy { it.failed }

        // EventTracker's own words: "EARFCN:1300, PCI: 77", "PCell −101 dBm, PCI 77 −96 dBm".
        private val CHANNEL = Regex("ARFCN:(\\d+)")
        private val PCI = Regex("PCI: (\\d+)")
        private val SERVING = Regex("(?:PCell|SpCell) (−?\\d+) dBm")

        /** [events]: one SIM's, in order ([EventTracker]). [served]: its serving cells as they changed, by the readings. */
        fun of(events: List<ModemEvent>, served: List<Timed<RadioCell>>): Handovers {
            val all = ArrayList<Handover>()
            var untoldDone = 0
            var untoldFailed = 0
            /** The last measurement report on each technology, in this connection. */
            val reports = HashMap<Rat, ModemEvent>()
            /** The last handover, while nothing but handovers has come after it. */
            var before: Handover? = null
            val country = served.firstNotNullOfOrNull { it.value.mcc?.toIntOrNull() }
            for ((i, event) in events.withIndex()) {
                val kind = ORDERED[event.title]
                if (kind == null) {
                    when {
                        "RRC_Meas_Event_" in event.title -> reports[if (event.title.startsWith("NR")) Rat.NR else Rat.LTE] = event
                        event.title in APART -> {
                            before = null
                            reports.clear()
                        }
                        event.title in LOST -> {
                            val rat = LOST.getValue(event.title)
                            if (before?.kind?.to == rat) before = null
                            reports.remove(rat)
                        }
                        event.title in DONE || event.title in FAILED -> if (all.lastOrNull()?.endedWith(event) != true) {
                            if (event.title in DONE) untoldDone++ else untoldFailed++
                        }
                    }
                    continue
                }
                val last = before?.takeIf { it.end == Handover.End.DONE }
                val from = cellAt(event.at, kind.from, last, served)?.banded(country)
                // Without a channel it is on the one the phone is on.
                val to = event.detail?.let { cell(kind.to, it) }?.let { if (it.channel == null && from?.rat == it.rat) it.copy(channel = from.channel) else it }?.banded(country)
                val (end, endAt) = endOf(kind, events, i)
                val report = reports[kind.from]?.takeIf { event.at - it.at in 0..REPORT_MOST_MS }
                // There and back: both were done, and this one began where the last one led.
                val back = end == Handover.End.DONE && isSame(last?.from, to) && isSame(last?.to, from)
                val handover = Handover(
                    event.at, kind, from, to, report?.let { reported(it, to?.pci) }, end, endAt,
                    awayMs = if (back) last?.endAt?.let { event.at - it } else null,
                )
                all += handover
                reports.clear()
                // One within the cell changes nothing about where the phone came from.
                if (!handover.within || handover.end != Handover.End.DONE) before = handover
            }
            return Handovers(all, untoldDone, untoldFailed)
        }

        /** What became of the handover ordered by event [index]: the phone confirms it before it is in the new cell, so a failure may follow. */
        private fun endOf(kind: Handover.Kind, events: List<ModemEvent>, index: Int): Pair<Handover.End, Long?> {
            var done: Long? = null
            var picked = false
            for (i in index + 1 until events.size) {
                val event = events[i]
                // As EventTracker counts it.
                if (event.at - (done ?: events[index].at) > T304_MOST_MS || event.title in ORDERED || event.title in CONNECTION) break
                // The phone picks a cell before it tells of the failure; it does not confirm the handover after that.
                if (event.title in APART) picked = true
                if (event.title == kind.failed) return Handover.End.FAILED to event.at
                if (event.title == kind.done && done == null && !picked) done = event.at
            }
            return if (done != null) Handover.End.DONE to done else Handover.End.UNKNOWN to null
        }

        /** The cell the phone was on at [at]: the last handover's target until the readings have one that came after. */
        private fun cellAt(at: Long, rat: Rat, last: Handover?, served: List<Timed<RadioCell>>): HandoverCell? {
            fun RadioCell.named() = HandoverCell(this.rat, arfcn, pci)
            val read = served.lastOrNull { it.at < at }
            val ended = last?.endAt
            if (ended != null && last.to?.rat == rat) {
                // The cell before may be told once more, with its identity; after another one it is a cell the phone came back to.
                val lag = at - ended <= READING_LAG_MS && served.none { it.at > ended && it.at < at && !isSame(it.value.named(), last.from) }
                if (read == null || lag) return last.to
            }
            return read?.value?.takeIf { it.rat == rat }?.named()
        }

        private fun isSame(one: HandoverCell?, other: HandoverCell?) = one != null && other != null && one.isSame(other)

        private fun HandoverCell.banded(country: Int?) = copy(
            band = channel?.let { if (rat == Rat.NR) nrBandForArfcn(it.toLong(), mcc = country)?.let { band -> "n$band" } else lteBandForEarfcn(it)?.let { band -> "B$band" } },
        )

        private fun cell(rat: Rat, detail: String): HandoverCell? {
            val pci = PCI.find(detail)?.groupValues?.get(1)?.toIntOrNull()
            val channel = CHANNEL.find(detail)?.groupValues?.get(1)?.toIntOrNull()
            return if (pci == null && channel == null) null else HandoverCell(rat, channel, pci)
        }

        private fun reported(event: ModemEvent, target: Int?): HandoverReport {
            fun dbm(regex: Regex) = event.detail?.let(regex::find)?.groupValues?.get(1)?.replace('−', '-')?.toIntOrNull()
            return HandoverReport(event.at, event.title.substringAfter("_Meas_Event_"), dbm(SERVING), target?.let { dbm(Regex("PCI $it (−?\\d+) dBm")) })
        }
    }
}
