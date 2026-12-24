package com.efira.app.ui.modem

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.efira.app.modem.CellRules
import com.efira.app.modem.NetworkTerms
import com.efira.app.modem.Protection
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.RegistrationOutcome
import com.efira.app.modem.ResolvedSim
import com.efira.app.ui.settings.Card

/**
 * Two cards of Cell Configurations: what the primary [cell] broadcasts about using it ([rules]) and what the SIM and
 * its network agreed on ([terms]). Dashes until the signalling that names a value was read.
 */
@Composable
internal fun CellRulesCards(sim: ResolvedSim, cell: RadioCell, rules: CellRules?, terms: NetworkTerms?) {
    Spacer(Modifier.height(10.dp))
    Card {
        TitleChip("Cell Parameters", ModemInk.second)
        Facts(
            "Min RSRP", rules?.minLevel?.let(::dbm), "Margin", rules?.margin(cell.rsrp)?.let(::db),
            "Min RSRQ", rules?.minQuality?.let { db(it.toDouble()) } ?: "None".takeIf { rules?.selection == true },
        )
        Facts(
            "Reference Power", rules?.referencePower?.let(::dbm), "Path Loss", rules?.pathLoss(cell.rsrp)?.let(::db),
            "P-Max", rules?.maxPower?.let(::dbm) ?: "No limit".takeIf { rules?.selection == true },
        )
        Facts("Search Own Ch.", searchText(rules, rules?.searchOwnBelow), "Search Other Ch.", searchText(rules, rules?.searchOthersBelow))
        BarringFacts(rules)
        Spacer(Modifier.height(4.dp))
    }
    Spacer(Modifier.height(10.dp))
    Card {
        TitleChip("Registration & Security", ModemInk.second)
        Facts("Registration", registrationText(sim, cell.rat, terms), "Periodic Update", terms?.periodic?.let(::periodText))
        if (terms?.outcome == RegistrationOutcome.REJECTED) Facts("Reject Cause", terms.cause, null, null)
        ProtectionFacts("RRC", terms?.radio, if (cell.rat == Rat.NR) "N" else "E")
        // Accepted without a Security Mode Command: the network goes on with keys from before and names no algorithm.
        ProtectionFacts("NAS", terms?.core, if (cell.rat == Rat.NR) "N" else "E", unnamed = "Reused".takeIf { terms?.outcome == RegistrationOutcome.REGISTERED })
        if (terms != null && terms.equivalent.isNotEmpty()) Facts("Equivalent PLMNs", terms.equivalent.joinToString(", "), null, null)
        Spacer(Modifier.height(4.dp))
    }
}

/** Each kind of access the cell holds back on a line of its own, in Signalling's words. */
@Composable
private fun BarringFacts(rules: CellRules?) {
    val context = LocalContext.current
    val barring = rules?.barring
    if (barring.isNullOrEmpty()) Facts("Access Barring", "None".takeIf { barring != null }, null, null)
    else barring.forEachIndexed { index, fact -> Facts(if (index == 0) "Access Barring" else "", factText(context, fact), null, null, inks = listOf(LevelSteps.poor)) }
}

/** "AES (NEA2)"; red where nothing protects the messages. [unnamed] stands where no command named the algorithms. */
@Composable
private fun ProtectionFacts(layer: String, protection: Protection?, core: String, unnamed: String? = null) {
    fun name(algorithm: Int?, kind: String) = algorithm?.let { number -> listOfNotNull(Protection.nameOf(number), "($core$kind$number)").joinToString(" ") }
    fun ink(algorithm: Int?) = LevelSteps.bad.takeIf { algorithm == 0 }
    Facts(
        "$layer Ciphering", name(protection?.ciphering, "EA") ?: unnamed, "$layer Integrity", name(protection?.integrity, "IA") ?: unnamed,
        inks = listOf(ink(protection?.ciphering), ink(protection?.integrity)),
    )
}

/** Once the SIB is read, a cell without the threshold has the phone always measure. */
private fun searchText(rules: CellRules?, below: Int?): String? = below?.let { "below ${dbm(it)}" } ?: "Always".takeIf { rules?.idle == true }

/**
 * The SIM's registration: limited service as the modem reports it, on LTE the modem's own EMM state (Qualcomm 0xB0EE,
 * TS 24.301 5.1.3.2), else how the last signalled registration went. The EMM state is LTE's alone: on 5G SA the modem
 * leaves it at its last value.
 */
internal fun registrationText(sim: ResolvedSim, rat: Rat, terms: NetworkTerms?): String? {
    if (sim.sim.limited) return "Limited service"
    val emm = if (rat == Rat.LTE) sim.sim.diag?.nas?.emm else null
    return when (emm) {
        1 -> "Deregistered"
        2 -> "Registering"
        3 -> "Registered"
        4 -> "Updating area"
        5 -> "Requesting service"
        else -> when (terms?.outcome) {
            RegistrationOutcome.REGISTERED -> "Registered"
            RegistrationOutcome.REJECTED -> "Rejected"
            RegistrationOutcome.DEREGISTERED -> "Deregistered"
            null -> null
        }
    }
}

/** T3412 or T3512 as the decoders write it; zero and "deactivated" both mean never. */
internal fun periodText(timer: String): String = if (timer == "deactivated" || timer.startsWith("0 ")) "Never" else timer

private fun dbm(value: Int): String = "$value dBm".replace('-', '−')

private fun db(value: Double): String = "${trim(value)} dB"
