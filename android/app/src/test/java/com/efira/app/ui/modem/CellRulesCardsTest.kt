package com.efira.app.ui.modem

import com.efira.app.modem.NetworkMode
import com.efira.app.modem.NetworkTerms
import com.efira.app.modem.Rat
import com.efira.app.modem.RegistrationOutcome
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SimRadio
import com.efira.app.modem.qc.DiagNasState
import com.efira.app.modem.qc.DiagStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** How the registration card words what the modem and the signalling say. */
class CellRulesCardsTest {
    private fun sim(emm: Int? = null, limited: Boolean = false) = ResolvedSim(
        SimRadio(1, 0, "", NetworkMode.NONE, emptyList(), diag = DiagStats(windowMs = 1_000, carriers = emptyList(), nr = emptyList(), nas = emm?.let { DiagNasState(emm = it) }), limited = limited),
        null, null, emptyList(), emptyList(),
    )

    @Test
    fun theEmmStateIsLtesAlone() {
        val rejected = NetworkTerms(outcome = RegistrationOutcome.REJECTED)
        assertEquals("Registered", registrationText(sim(emm = 3), Rat.LTE, rejected))
        // On 5G SA the modem leaves it at the last LTE value.
        assertEquals("Rejected", registrationText(sim(emm = 3), Rat.NR, rejected))
        assertNull(registrationText(sim(emm = 3), Rat.NR, null))
        assertEquals("Deregistered", registrationText(sim(), Rat.LTE, NetworkTerms(outcome = RegistrationOutcome.DEREGISTERED)))
    }

    @Test
    fun limitedServiceOverridesAnEarlierAccept() {
        val accepted = NetworkTerms(outcome = RegistrationOutcome.REGISTERED)
        assertEquals("Registered", registrationText(sim(), Rat.NR, accepted))
        assertEquals("Limited service", registrationText(sim(emm = 3, limited = true), Rat.NR, accepted))
    }

    @Test
    fun aTimerOfZeroOrTurnedOffIsNever() {
        assertEquals("54 min", periodText("54 min"))
        assertEquals("Never", periodText("0 s"))
        assertEquals("Never", periodText("deactivated"))
    }
}
