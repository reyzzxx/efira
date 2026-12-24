package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message

/** The algorithms a Security Mode Command chose, by number: 0 none, 1 SNOW 3G, 2 AES, 3 ZUC (33.401 5.1, 33.501 5.11). */
data class Protection(val ciphering: Int?, val integrity: Int?) {
    companion object {
        fun nameOf(algorithm: Int): String? = listOf("None", "SNOW 3G", "AES", "ZUC").getOrNull(algorithm)
    }
}

/** How the phone's last registration with one core (EPS or 5GS) went. */
enum class RegistrationOutcome { REGISTERED, REJECTED, DEREGISTERED }

/**
 * What a SIM and its network agreed on one technology, LTE with EPS or NR with 5GS. Each part is the last one
 * signalled: the radio's protection is chosen anew for every connection, the core's lasts until the next command.
 */
data class NetworkTerms(
    val radio: Protection? = null,
    val core: Protection? = null,
    val outcome: RegistrationOutcome? = null,
    /** Why a registration was rejected, "11 (PLMN not allowed)". */
    val cause: String? = null,
    /** How often the phone tells the network it is still there (T3412, T3512), "54 min"; "deactivated": never. */
    val periodic: String? = null,
    /** Networks the phone may use like its own, "262-01". */
    val equivalent: List<String> = emptyList(),
)

/**
 * Collects [NetworkTerms] per SIM from RRC and NAS (root). A modem that encrypts its 5G NAS logs still shows the NAS
 * Security Mode Command inside RRC: it is sent before ciphering starts. What the accept says stays unknown there.
 */
class NetworkTermsTracker(private val decode: (L3Message) -> AsnNode?) {
    private val sims = HashMap<Int, Map<Rat, NetworkTerms>>()

    /**
     * True if [message] told any terms, new or not: a session that starts on a processor in use hears the ones that
     * still hold as soon as the network repeats them.
     */
    @Synchronized
    fun on(message: L3Message): Boolean = when (message.layer) {
        L3Layer.LTE_RRC -> message.uplink != true && radio(message, Rat.LTE)
        L3Layer.NR_RRC -> message.uplink != true && radio(message, Rat.NR)
        L3Layer.LTE_EMM -> message.name in EPS && decode(message)?.let { eps(message.sim, it) } == true
        L3Layer.NR_MM -> decode(message)?.let { fiveG(message.sim, it) } == true
        else -> false
    }

    /** Each SIM's terms by technology; slot from 0. */
    @Synchronized
    fun snapshot(): Map<Int, Map<Rat, NetworkTerms>> = HashMap(sims)

    private fun radio(message: L3Message, rat: Rat): Boolean {
        if (message.name !in RADIO) return false
        val tree = decode(message) ?: return false
        val chosen = when {
            message.name == "Security Mode Command" -> tree
            // A handover from another technology names them, one within LTE only when they change.
            rat == Rat.LTE -> tree.find("securityConfigHO")
            // The master bearers' only: a second leg may have its own.
            else -> tree.find("radioBearerConfig")?.find("securityConfig")
        }?.find("securityAlgorithmConfig")
        val told = chosen?.let { config ->
            val protection = Protection(numberOf(config.child("cipheringAlgorithm")?.value), numberOf(config.child("integrityProtAlgorithm")?.value))
            update(message.sim, rat) { it.copy(radio = protection) }
        } ?: false
        // In a direct transfer or a reconfiguration, as far as the message is readable.
        val nas = if (rat == Rat.NR) tree.find("dedicatedNAS-Message") else null
        return (nas != null && fiveG(message.sim, nas)) || told
    }

    private fun eps(sim: Int, root: AsnNode): Boolean {
        val body = root.child("message") ?: root
        fun value(field: String) = body.child(field)?.value
        return when (value("messageType")) {
            "0x42", "0x49" -> update(sim, Rat.LTE) {
                it.copy(
                    outcome = RegistrationOutcome.REGISTERED, cause = null,
                    // The extended value, where given, is the timer; an update that names none keeps it.
                    periodic = value("t3412ExtendedValue") ?: value("t3412Value") ?: it.periodic, equivalent = networks(body),
                )
            }
            "0x44", "0x4b" -> update(sim, Rat.LTE) { it.copy(outcome = RegistrationOutcome.REJECTED, cause = value("emmCause")) }
            "0x45" -> update(sim, Rat.LTE, ::left)
            "0x5d" -> secured(sim, Rat.LTE, body)
            else -> false
        }
    }

    private fun fiveG(sim: Int, root: AsnNode): Boolean {
        val body = root.child("message") ?: root
        fun value(field: String) = body.child(field)?.value
        if (value("extendedProtocolDiscriminator") == "5GS session management") return false
        return when (value("messageType")) {
            "0x42" -> update(sim, Rat.NR) {
                it.copy(outcome = RegistrationOutcome.REGISTERED, cause = null, periodic = value("t3512Value") ?: it.periodic, equivalent = networks(body))
            }
            "0x44" -> update(sim, Rat.NR) { it.copy(outcome = RegistrationOutcome.REJECTED, cause = value("mmCause")) }
            "0x45", "0x47" -> update(sim, Rat.NR, ::left)
            "0x5d" -> secured(sim, Rat.NR, body)
            else -> false
        }
    }

    /** The core's keys outlive a registration (24.301 4.4.2, 24.501 4.4.2): the next one may go on with them, unsaid. */
    private fun left(before: NetworkTerms) = NetworkTerms(core = before.core, outcome = RegistrationOutcome.DEREGISTERED)

    private fun secured(sim: Int, rat: Rat, body: AsnNode): Boolean {
        fun chosen(field: String) = body.child(field)?.let { Protection(numberOf(it.child("ciphering")?.value), numberOf(it.child("integrity")?.value)) }
        // 5G's command also names what LTE goes on with after a move there, which sends none of its own (24.501 5.4.2.2).
        if (rat == Rat.NR) chosen("selectedEpsNasSecurityAlgorithms")?.let { later -> update(sim, Rat.LTE) { it.copy(core = later) } }
        val protection = chosen("selectedNasSecurityAlgorithms") ?: return false
        return update(sim, rat) { it.copy(core = protection) }
    }

    /** An accept without the list takes the stored one away (24.301 5.5.1.2.4, 24.501 5.5.1.2.4). */
    private fun networks(body: AsnNode): List<String> = body.child("equivalentPlmns")?.children.orEmpty().mapNotNull { it.value }

    private fun update(sim: Int, rat: Rat, change: (NetworkTerms) -> NetworkTerms): Boolean {
        val known = sims[sim - 1].orEmpty()
        sims[sim - 1] = known + (rat to change(known[rat] ?: NetworkTerms()))
        return true
    }

    /** "eea2", "nia2", "128-EEA2", "5G-EA2", "nia3-v1530": the algorithm's number. */
    private fun numberOf(name: String?): Int? = name?.let { NUMBER.find(it) }?.groupValues?.get(1)?.toInt()

    private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }

    private companion object {
        val NUMBER = Regex("[EI]A(\\d)", RegexOption.IGNORE_CASE)
        val RADIO = setOf("Security Mode Command", "RRC Connection Reconfiguration", "RRC Reconfiguration", "DL Information Transfer")
        val EPS = setOf(
            "Attach Accept", "Attach Reject", "Tracking Area Update Accept", "Tracking Area Update Reject", "Detach Request", "Security Mode Command",
        )
    }
}
