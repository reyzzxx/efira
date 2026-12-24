package com.efira.app.modem

/** Ways to have a SIM find its network anew, short of the phone's airplane mode. Wi-Fi stays up with both. */
enum class Reattach {
    /** The radio off and on: the phone looks for a cell and reads its broadcast again. */
    RADIO,

    /** Detach and attach of mobile data alone, on the cell the phone is on. */
    DATA;

    companion object {
        /** What the modem of [family] can do with root; empty: none. */
        fun on(family: SourceKind?): List<Reattach> = when (family) {
            SourceKind.QUALCOMM -> listOf(RADIO, DATA)
            SourceKind.SHANNON -> listOf(RADIO)
            else -> emptyList()
        }
    }
}

/** A reattach under way, or the last one ([error]: why it failed; null: the SIM is back). */
data class ReattachStatus(val running: Boolean, val startedAt: Long, val error: String? = null)

/** Whether the SIM in [slot] is served again in a reading taken after [since]: on a cell, and not for emergency calls only. */
internal fun ModemState.served(slot: Int, since: Long): Boolean =
    takenAt > since && sims.firstOrNull { it.sim.slot == slot }?.let { it.primary != null && !it.sim.limited } == true
