package com.efira.app.modem

import com.efira.app.modem.Handover.End.DONE
import com.efira.app.modem.Handover.End.FAILED
import com.efira.app.modem.Handover.End.UNKNOWN
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.Timed
import com.efira.app.modem.qc.L3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HandoversTest {
    private fun event(at: Long, title: String, detail: String? = null) = ModemEvent(at, 0, title, detail)
    private fun lte(at: Long, pci: Int, channel: Int = 1300) = event(at, "LTE_Handover_Attempt", "EARFCN:$channel, PCI: $pci")
    private fun done(at: Long) = event(at, "LTE_Handover_Complete")
    private fun failed(at: Long) = event(at, "LTE_Handover_Failure", "EARFCN:1300, PCI: 1")
    private fun lost(at: Long) = event(at, "LTE_Radio_Link_Failure", "handover failure, EARFCN:1300, PCI: 1")
    private fun on(at: Long, pci: Int, channel: Int = 1300, rat: Rat = Rat.LTE) = Timed(at, RadioCell(rat, CellRole.PRIMARY, "262", "01", pci = pci, arfcn = channel))
    private fun of(vararg events: ModemEvent, served: List<Timed<RadioCell>> = listOf(on(0, 1))) = Handovers.of(events.toList(), served)

    private fun Handover.line() = "${from?.pci} → ${to?.pci} $end"

    @Test
    fun whatBecameOfEach() {
        // Confirmed; given up; confirmed and then given up, told in either order; the log ends before it; another in its place.
        val seen = of(
            lte(1_000, 2), done(1_050),
            lte(60_000, 3), failed(61_000), lost(61_000),
            lte(120_000, 4), done(120_050), failed(120_900), lost(120_900),
            lte(180_000, 5), done(180_050), lost(180_890), failed(180_900),
            lte(240_000, 6), lte(241_000, 7), done(241_050),
            lte(300_000, 8),
            served = listOf(on(0, 1), on(2_000, 2)),
        )
        assertEquals(listOf(DONE, FAILED, FAILED, FAILED, UNKNOWN, DONE, UNKNOWN), seen.all.map { it.end })
        assertEquals("1 → 2 DONE", seen.all.first().line())
        assertEquals(120_900L, seen.all[2].endAt)
        assertEquals(2.0 / 5, seen.success!!, 1e-9)
        assertEquals(0, seen.untoldDone + seen.untoldFailed)
        // The phone let go, or picked a cell itself: no end of the handover's.
        assertEquals(UNKNOWN, of(lte(1_000, 2), event(1_500, "ERRC_Connection_Complete"), done(1_600)).all.single().end)
        // Reestablishing begins with picking a cell: the failure is told after it, up to a T304 after the confirmation.
        assertEquals(FAILED, of(lte(1_000, 2), done(1_050), event(1_400, "LTE_Cell_Selection"), failed(1_500)).all.single().end)
        assertEquals(FAILED, of(lte(1_000, 2), done(1_050), failed(11_020)).all.single().end)
        assertEquals(UNKNOWN, of(lte(1_000, 2), event(1_100, "LTE_Cell_Selection"), done(1_200)).all.single().end)
        // A link lost for another reason after one that was done.
        assertEquals(DONE, of(lte(1_000, 2), done(1_050), lost(3_000)).all.single().end)
        assertNull(of(lte(1_000, 2)).success)
        assertNull(of().success)
    }

    /** The Pixel's modem tells how a handover ended where the log has no command: it says nothing of the share. */
    @Test
    fun endsWithoutACommand() {
        val seen = of(done(1_000), failed(2_000), lte(3_000, 2), done(3_050), done(30_000))
        assertEquals(listOf(2, 1), listOf(seen.untoldDone, seen.untoldFailed))
        assertEquals(1.0, seen.success!!, 0.0)
        assertEquals(1, of(lte(1_000, 2), event(1_000, "NR_Handover_Success"), done(1_000)).untoldDone)
    }

    @Test
    fun aHandoverWithinTheCellIsNoChange() {
        val seen = of(lte(1_000, 1), done(1_050), event(5_000, "LTE_Handover_Attempt", "PCI: 1"), done(5_050), lte(9_000, 1, channel = 6400), done(9_050))
        // The same PCI on another frequency is another cell.
        assertEquals(listOf(true, true, false), seen.all.map { it.within })
        assertEquals(1, seen.changes.size)
        assertEquals(listOf("B3", "B3", "B20"), seen.all.map { it.to?.band })
        assertEquals(1300, seen.all[1].to?.channel)
    }

    @Test
    fun backToTheCellItLeft() {
        val read = listOf(on(0, 1), on(2_000, 2), on(6_000, 1))
        val seen = of(lte(1_000, 2), done(1_100), lte(5_300, 1), done(5_350), lte(15_350, 2), done(15_400), served = read)
        assertEquals(listOf(null, 4_200L, 10_000L), seen.all.map { it.awayMs })
        assertEquals(listOf(0, 1, 2), listOf(3_000L, 5_000L, 10_000L).map { seen.returns(it).size })
        // New keys in between change nothing; a third cell, a failure and a connection that ended do.
        assertEquals(4_200L, of(lte(1_000, 2), done(1_100), lte(3_000, 2), done(3_050), lte(5_300, 1), done(5_350), served = read).all.last().awayMs)
        assertNull(of(lte(1_000, 2), done(1_100), lte(2_000, 3), done(2_050), lte(3_000, 1), done(3_050)).all.last().awayMs)
        assertNull(of(lte(1_000, 2), failed(1_100), lte(2_000, 1), done(2_050)).all.last().awayMs)
        assertNull(of(lte(1_000, 2), done(1_100), event(1_500, "ERRC_Connection_Complete"), lte(2_000, 1), done(2_050)).all.last().awayMs)
        assertNull(of(lte(1_000, 2), done(1_100), lost(1_500), lte(2_000, 1), done(2_050)).all.last().awayMs)
        // It did not get back, or not from there: the handover to the third cell is missing in the log.
        assertNull(of(lte(1_000, 2), done(1_100), lte(2_000, 1), failed(2_400)).all.last().awayMs)
        assertNull(of(lte(1_000, 2), done(1_100), lte(2_000, 1)).all.last().awayMs)
        assertNull(of(lte(1_000, 2), done(1_100), lte(9_000, 1), done(9_050), served = listOf(on(0, 1), on(2_000, 2), on(5_000, 3))).all.last().awayMs)
        // The NR leg alone was lost: the phone stayed on its LTE cell.
        assertEquals(4_200L, of(lte(1_000, 2), done(1_100), event(3_000, "NR_Radio_Link_Failure", "t310-Expiry"), lte(5_300, 1), done(5_350), served = read).all.last().awayMs)
    }

    /** The last report before the command, of the same technology and connection. */
    @Test
    fun whatThePhoneReported() {
        fun report(at: Long, title: String) = event(at, title, "PCell −101 dBm, PCI 2 −96 dBm")
        fun reported(vararg before: ModemEvent) = of(*before, lte(2_000, 2), done(2_050)).all.single().report?.at
        assertEquals(1_800L, reported(report(1_500, "ERRC_Meas_Event_A3"), report(1_800, "ERRC_Meas_Event_A5")))
        assertEquals(1_500L, reported(report(1_500, "ERRC_Meas_Event_A3"), report(1_800, "NRRC_Meas_Event_A3"), event(1_900, "NR_Radio_Link_Failure")))
        assertNull(reported(report(1_500, "ERRC_Meas_Event_A3"), event(1_700, "ERRC_Connection_Complete")))
    }

    /** Readings come once a second: right after a handover they still have the cell before it. */
    @Test
    fun whereItCameFrom() {
        val quick = of(lte(1_000, 2), done(1_050), lte(1_900, 3), done(1_950))
        assertEquals(listOf("1 → 2 DONE", "2 → 3 DONE"), quick.all.map { it.line() })
        val late = of(lte(1_000, 2), done(1_050), lte(1_600, 1), done(1_700), served = listOf(on(0, 1), on(1_150, 1)))
        assertEquals(listOf("1 → 2 DONE", "2 → 1 DONE"), late.all.map { it.line() })
        assertEquals(550L, late.all.last().awayMs)
        // One the readings had since: a third cell, or the first again after the second.
        val third = of(lte(1_000, 2), done(1_050), lte(1_900, 3), done(1_950), served = listOf(on(0, 1), on(1_500, 7)))
        assertEquals("7 → 3 DONE", third.all.last().line())
        val again = of(lte(1_000, 2), done(1_050), lte(1_900, 3), done(1_950), served = listOf(on(0, 1), on(1_200, 2), on(1_500, 1)))
        assertEquals("1 → 3 DONE", again.all.last().line())
        // Later on it is what they say: a handover may be missing in the log.
        val missed = of(lte(1_000, 2), done(1_050), lte(9_000, 3), done(9_050), served = listOf(on(0, 1), on(2_000, 2), on(5_000, 7)))
        assertEquals("7 → 3 DONE", missed.all.last().line())
        assertNull(of(lte(1_000, 2), served = emptyList()).all.single().from)
    }

    /** NR names a cell by its SSB's channel or by its middle's; more than half a carrier off or in another band, it is another. */
    @Test
    fun anNrCellByEitherChannel() {
        fun nr(channel: Int) = HandoverCell(Rat.NR, channel, 300)
        assertTrue(nr(643296).isSame(nr(641760)))
        assertEquals(false, nr(643296).isSame(nr(628800)))
        assertEquals(false, nr(431070).isSame(nr(154570)))
        // n28 and n20.
        assertEquals(false, nr(154570).isSame(nr(161290)))
        assertEquals(false, HandoverCell(Rat.LTE, 1300, 77).isSame(HandoverCell(Rat.LTE, 1301, 77)))
        assertEquals(false, HandoverCell(Rat.LTE, 1300, null).isSame(HandoverCell(Rat.LTE, 1300, null)))
    }

    /** From the messages themselves: the words [EventTracker] gives its events are read back. */
    @Test
    fun fromTheMessages() {
        val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
        val tracker = EventTracker { decoder.decode(it) }
        var number = 0L
        fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        fun lte(at: Long, channel: String, hex: String) = L3.lteRrcMessage(++number, at, 1, channel, bytes(hex), 51, 1500)
        fun nr(at: Long, channel: String, hex: String) = L3.nrRrcMessage(++number, at, 1, channel, bytes(hex), 299, 643296)
        val events = listOf(
            lte(1_000, "DL-DCCH", "22100540400a40a162024b4e100001006180"), lte(1_900, "UL-DCCH", "0810285001352d"),
            lte(2_000, "DL-DCCH", "2208209a0514a246800005000000"), lte(2_040, "UL-DCCH", "1200"),
            nr(20_000, "DL-DCCH", "020c00a02042600258927438009a4ce7800001881e026950"), nr(20_050, "UL-DCCH", "0a00"), nr(20_700, "UL-CCCH", "4246895d5e6a"),
        ).flatMap(tracker::on)
        val (first, second) = Handovers.of(events, listOf(on(500, 51, 1500), on(10_000, 299, 643296, Rat.NR))).all
        assertEquals("51 → 77 DONE", first.line())
        assertEquals(1300, first.to?.channel)
        assertEquals("A3 -101 -96", first.report?.let { "${it.event} ${it.sourceDbm} ${it.targetDbm}" })
        assertEquals("299 → 300 FAILED", second.line())
        assertNull(second.report)
    }
}
