package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which modems can reattach a SIM, and when it counts as back. */
class ReattachTest {
    private fun state(takenAt: Long, slot: Int = 1, cell: Boolean = true, limited: Boolean = false): ModemState {
        val radio = RadioCell(Rat.NR, CellRole.PRIMARY, pci = 586, arfcn = 372750)
        val sim = SimRadio(1, slot, "", if (cell) NetworkMode.NR_SA else NetworkMode.NONE, if (cell) listOf(radio) else emptyList(), limited = limited)
        return ModemState(waiting = false, takenAt = takenAt, sims = listOf(ResolvedSim(sim, null, if (cell) ResolvedCell(radio, null) else null, emptyList(), emptyList())))
    }

    @Test
    fun onlyModemsWithTheirOwnToolsCan() {
        assertEquals(listOf(Reattach.RADIO, Reattach.DATA), Reattach.on(SourceKind.QUALCOMM))
        assertEquals(listOf(Reattach.RADIO), Reattach.on(SourceKind.SHANNON))
        for (other in listOf(SourceKind.MEDIATEK, SourceKind.UNISOC, SourceKind.SHIZUKU, null)) assertTrue(Reattach.on(other).isEmpty())
    }

    @Test
    fun backMeansServedInALaterReading() {
        assertTrue(state(takenAt = 2_000).served(1, since = 1_000))
        // The reading from before, the other SIM, no cell, emergency calls only.
        assertFalse(state(takenAt = 1_000).served(1, since = 1_000))
        assertFalse(state(takenAt = 2_000).served(0, since = 1_000))
        assertFalse(state(takenAt = 2_000, cell = false).served(1, since = 1_000))
        assertFalse(state(takenAt = 2_000, limited = true).served(1, since = 1_000))
    }
}
