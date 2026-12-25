package com.efira.app.modem.log

import com.efira.app.modem.ModemProcessor
import com.efira.app.modem.Reading
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.hexToBytes
import com.efira.app.modem.sec.NtnMetricsLog
import com.efira.app.modem.sec.SdmDecode
import com.efira.app.modem.sec.SdmItem
import com.efira.app.modem.sec.SdmRaw
import com.efira.app.modem.sec.SdmSimRaw
import com.efira.app.modem.sec.SdmState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/**
 * A Shannon log of a minute on a satellite's NB-IoT cell, which the modem names in no reading: live and read back, the
 * cell and its satellite come from the broadcast, for the time on it; an anonymous copy tells no real identity.
 */
class NbiotSatelliteLogTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private val meta = LogMeta(START, "test", "Maker Model", 37, "Europe/Berlin", chip = "Google Tensor G4")
    private val dir = Files.createTempDirectory("nbiot-satellite").toFile().apply { deleteOnExit() }

    private fun rrc(number: Long, at: Long, item: String) = QcLogRaw(number, at, 2, SdmRaw.signalCode(0x02, 0x81), hexToBytes(item))

    /** The satellite's SIM beside a searching one, for the first [ON] seconds. */
    private fun round(at: Long) = SdmRaw(
        at, 900,
        listOfNotNull(
            SdmSimRaw(0, 1, "SIM", true, mapOf(SdmRaw.key(1, 0) to SdmItem(50, byteArrayOf(0x17)))),
            SdmSimRaw(1, 7, "Satellite", true, mapOf(SdmRaw.key(1, 0) to SdmItem(50, byteArrayOf(0x17)), SdmDecode.androidLevelKey to SdmDecode.androidLevel(200, if (at < START + 25_000) -128 else -137, -14, 0)!!) + metrics(at)).takeIf { at < START + ON * 1_000 },
        ),
    )

    /** From second 35 on, the phone's satellite service has told of the cell, its channel first of all. */
    private fun metrics(at: Long): Map<Int, SdmItem> = if (at < START + 35_000) emptyMap() else
        mapOf(SdmDecode.ntnMetricsKey to NtnMetricsLog.item(NtnMetricsLog.Metrics(START + 34_900, 229_362, -139, -23, -116, -15), at))

    private fun demo(file: File) {
        val state = SdmState()
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), state)
        for (second in 0 until 60) {
            val at = START + second * 1_000L
            if (second == 10) live.addSignals(listOf(rrc(1, at - 500, MIB), rrc(2, at - 400, SIB1)))
            if (second == 12) live.addSignals(listOf(rrc(3, at - 500, SIB2), rrc(4, at - 400, SIB31)))
            live.addReading(SdmDecode.reading(round(at), state) as Reading.Cells)
        }
        live.close()
    }

    private fun ModemSession.satellite(second: Int) =
        (view(firstReadingAt!! + second * 1_000L).reading as Reading.Cells).snapshot.sims.firstOrNull { it.slot == 1 }

    @Test
    fun theLogReadBackHasTheCellForItsTime() {
        val file = File(dir, "demo.mlog")
        demo(file)
        val back = ModemSession.load(file, decoder)
        assertNull(back.satellite(5)!!.primary)
        for (second in listOf(10, 20, ON - 1)) {
            assertEquals(304003L, back.satellite(second)!!.primary!!.cellId)
            assertEquals("Standalone", back.satellite(second)!!.diag!!.nbiot!!.operationMode)
        }
        assertEquals(-128.0, back.satellite(20)!!.primary!!.rsrp!!, 0.0)
        assertEquals(-137.0, back.satellite(30)!!.primary!!.rsrp!!, 0.0)
        assertEquals(0.0, back.satellite(30)!!.primary!!.sinr!!, 0.0)
        assertNull(back.satellite(30)!!.primary!!.arfcn)
        val told = back.satellite(35)!!.primary!!
        assertEquals(229_362, told.arfcn)
        assertEquals(listOf(-139.0, -23.0, -116.0, -15.0), told.run { listOf(rsrp, rsrq, rssi, sinr) })
        // Android's level is the newer one later on; it has no SINR worth it.
        assertEquals(-137.0, back.satellite(38)!!.primary!!.rsrp!!, 0.0)
        assertEquals(-15.0, back.satellite(38)!!.primary!!.sinr!!, 0.0)
        // One cell all the time: its channel becoming known is no change of cell.
        assertEquals(1, back.allEvents().count { it.slot == 1 && "Cell" in it.title })
        assertNull(back.satellite(ON + 1))
        assertNull(back.view(START + 10_000L).nbiot[1]!!.satellite)
        val block = back.view(START + 20_000L).nbiot.getValue(1)
        assertEquals(16, block.nprachRepetitions)
        assertEquals(10.22, block.satellite!!.orbit!!.longitude, 0.01)
    }

    @Test
    fun theAnonymousCopyNamesAnotherCell() {
        val file = File(dir, "own.mlog")
        demo(file)
        val copy = File(dir, "anonymous.mlog")
        AnonymousLog.make(file, copy, decoder, Random(7))
        val session = ModemSession.load(copy, decoder)
        val cell = session.satellite(20)?.primary
        assertNotNull(cell)
        assertNotEquals(304003L, cell!!.cellId)
        assertNotEquals(4003, cell.tac)
        assertEquals("901-98", session.satellite(20)!!.carrier)
        assertEquals(-128.0, cell.rsrp!!, 0.0)
        // The same made-up cell in the reading and in the broadcast.
        assertEquals(cell.cellId, session.view(session.firstReadingAt!! + 20_000L).nbiot.getValue(1).cellId)
        // The satellite's place is out with every other.
        assertNull(session.view(session.firstReadingAt!! + 20_000L).nbiot.getValue(1).satellite?.orbit)
    }

    private companion object {
        const val START = 1_700_000_000_000L
        const val ON = 40
        const val MIB = "01010102000500e000c0001a"
        const val SIB1 = "01010203001a00405550c80a621f460094706000ff2e02701b02aca13200000000"
        const val SIB2 = "01010303001a000002403e7fca6950f10cbb82005d8850406196eec01c1a00e000"
        const val SIB31 = "01010403002000002146c0f9b369657c2577d28829ffd88004dfb77fe1316600238000e8980000"
    }
}
