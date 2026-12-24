package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.Nas
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Registration and protection per SIM and technology ([NetworkTermsTracker]). */
class NetworkTermsTest {
    private val trees = java.util.IdentityHashMap<L3Message, AsnNode>()
    private val tracker = NetworkTermsTracker { message ->
        trees[message] ?: if (message.layer == L3Layer.NR_MM) Nas.nr(message.pdu) else Nas.lte(message.pdu, message.uplink)
    }

    private fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())
    private fun node(name: String, vararg parts: AsnNode) = AsnNode(name, null, parts.toList())
    private fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun algorithms(cipher: String, integrity: String) = node("securityAlgorithmConfig", leaf("cipheringAlgorithm", cipher), leaf("integrityProtAlgorithm", integrity))

    private fun rrc(layer: L3Layer, name: String, tree: AsnNode, sim: Int = 1): Boolean {
        val message = L3Message(1, 0, sim, layer, false, "DL-DCCH", name, null, 1, 1, ByteArray(0))
        trees[message] = tree
        return tracker.on(message)
    }
    private fun nr(hex: String) = tracker.on(L3.nrNasMessage(1, 0, 1, bytes(hex), false, sm = false)!!)
    private fun lte(hex: String) = tracker.on(L3.lteNasMessage(1, 0, 1, bytes(hex), false, esm = false)!!)
    private fun of(rat: Rat, slot: Int = 0): NetworkTerms? = tracker.snapshot()[slot]?.get(rat)

    @Test
    fun securityModeCommandsNameTheAlgorithms() {
        assertTrue(rrc(L3Layer.NR_RRC, "Security Mode Command", node("DL-DCCH-Message", algorithms("nea2", "nia2"))))
        assertTrue(rrc(L3Layer.LTE_RRC, "Security Mode Command", node("DL-DCCH-Message", algorithms("eea0", "eia1")), sim = 2))
        assertEquals(Protection(2, 2), of(Rat.NR)!!.radio)
        assertEquals(Protection(0, 1), of(Rat.LTE, 1)!!.radio)
        assertNull(of(Rat.LTE))
        // 5G NAS: 5G-EA2 and 5G-IA2; EPS: EEA2 and EIA1.
        assertTrue(nr("7e 00 5d 22 00 02 f0f0"))
        assertTrue(lte("07 5d 21 00 02 f0f0"))
        assertEquals(Protection(2, 2), of(Rat.NR)!!.core)
        assertEquals(Protection(2, 1), of(Rat.LTE)!!.core)
        assertEquals("AES", Protection.nameOf(2))
        assertNull(Protection.nameOf(7))
    }

    /** 5G's command names EPS's algorithms too (IEI 0x57: EEA2, EIA1): a move to LTE sends no command of its own. */
    @Test
    fun a5gCommandNamesThemForLteToo() {
        assertTrue(nr("7e 00 5d 23 00 02 f0f0 57 21"))
        assertEquals(Protection(2, 3), of(Rat.NR)!!.core)
        assertEquals(NetworkTerms(core = Protection(2, 1)), of(Rat.LTE))
        assertTrue(lte("07 49 00 5a 49"))
        assertEquals(Protection(2, 1), of(Rat.LTE)!!.core)
    }

    /** A modem that encrypts its 5G NAS logs still has the command in RRC's direct transfer. */
    @Test
    fun aNasCommandInsideRrcCounts() {
        val command = AsnNode("dedicatedNAS-Message", null, Nas.nr(bytes("7e 00 5d 13 00 02 f0f0"))!!.children)
        assertTrue(rrc(L3Layer.NR_RRC, "DL Information Transfer", node("DL-DCCH-Message", command)))
        assertEquals(Protection(1, 3), of(Rat.NR)!!.core)
        assertFalse(rrc(L3Layer.NR_RRC, "DL Information Transfer", node("DL-DCCH-Message", node("dedicatedNAS-Message", leaf("ciphered", "12 34")))))
    }

    /** The second leg's algorithms are not the master's; a handover from another technology names the new ones. */
    @Test
    fun aHandoverMayNameThem() {
        rrc(L3Layer.LTE_RRC, "Security Mode Command", node("m", algorithms("eea2", "eia2")))
        assertFalse(rrc(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", node("m", node("nr-RadioBearerConfig1-r15", node("securityConfig", algorithms("nea0", "nia2"))))))
        assertTrue(rrc(L3Layer.LTE_RRC, "RRC Connection Reconfiguration", node("m", node("securityConfigHO", node("handoverType", node("interRAT", algorithms("eea1", "eia1")))))))
        assertEquals(Protection(1, 1), of(Rat.LTE)!!.radio)
        assertFalse(rrc(L3Layer.NR_RRC, "RRC Reconfiguration", node("m", node("radioBearerConfig2", node("securityConfig", algorithms("nea1", "nia1"))))))
        assertTrue(rrc(L3Layer.NR_RRC, "RRC Reconfiguration", node("m", node("radioBearerConfig", node("securityConfig", algorithms("nea2", "nia2"))))))
        assertEquals(Protection(2, 2), of(Rat.NR)!!.radio)
    }

    @Test
    fun registrationsAndTheirEnd() {
        rrc(L3Layer.NR_RRC, "Security Mode Command", node("m", algorithms("nea2", "nia2")))
        // Registration Accept: 3GPP access, equivalent PLMN 262-01, T3512 22 min.
        assertTrue(nr("7e 00 42 01 01 4a 03 62f210 5e 01 b6"))
        assertEquals(NetworkTerms(Protection(2, 2), null, RegistrationOutcome.REGISTERED, null, "22 min", listOf("262-01")), of(Rat.NR))
        // The next one names neither: the timer stays, the list goes.
        assertTrue(nr("7e 00 42 01 01"))
        assertEquals(NetworkTerms(Protection(2, 2), null, RegistrationOutcome.REGISTERED, null, "22 min", emptyList()), of(Rat.NR))
        // Registration Reject, cause 11.
        assertTrue(nr("7e 00 44 0b"))
        assertEquals(RegistrationOutcome.REJECTED, of(Rat.NR)!!.outcome)
        assertTrue(of(Rat.NR)!!.cause!!, of(Rat.NR)!!.cause!!.startsWith("11"))
        // Deregistered by the network: only the core's keys stay.
        assertTrue(nr("7e 00 5d 22 00 02 f0f0"))
        assertTrue(nr("7e 00 47 01"))
        assertEquals(NetworkTerms(core = Protection(2, 2), outcome = RegistrationOutcome.DEREGISTERED), of(Rat.NR))
        // The next registration goes on with them and sends no command.
        assertTrue(nr("7e 00 42 01 01"))
        assertEquals(Protection(2, 2), of(Rat.NR)!!.core)
    }

    @Test
    fun anEpsAcceptGivesTheTimer() {
        // Tracking Area Update Accept: T3412 54 min, equivalent PLMN 262-01.
        assertTrue(lte("07 49 00 5a 49 4a 03 62f210"))
        assertEquals(RegistrationOutcome.REGISTERED, of(Rat.LTE)!!.outcome)
        assertEquals(listOf("262-01"), of(Rat.LTE)!!.equivalent)
        assertEquals("54 min", of(Rat.LTE)!!.periodic)
        // Reject, cause 15.
        assertTrue(lte("07 4b 0f"))
        assertTrue(of(Rat.LTE)!!.cause!!.startsWith("15"))
    }
}
