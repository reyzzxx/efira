package com.efira.app.modem.sec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** What a Pixel 9's satellite service logs of the cell it is on (901-98, band 256). */
class NtnMetricsLogTest {
    private fun line(at: String, rsrp: Int, sinr: Int, earfcn: Int = 229_362) =
        "  $at  4122  4122 I SconeSatelliteMetricsConverter: Modem-NTN-Metrics: {\"attach_rej_cnt\":0,\"band\":256,\"current_modem_state\":3,\"dc_i_level\":4294967289," +
            "\"earfcn\":$earfcn,\"frequency_offset\":-2,\"rach_cnt\":0,\"rsrp\":$rsrp,\"rsrq\":-15,\"rssi\":-115,\"rx_antenna_id\":2,\"sinr\":$sinr,\"tx_pwr\":0} [CONTEXT x=\"y\" ]"

    @Test
    fun theNewestLineOfThisStay() {
        val log = line("1798192292.072", -130, -3) + "\n" + line("1798192302.077", -139, -15) + "\n"
        val told = NtnMetricsLog.latest(log, 1_798_192_290_000)!!
        assertEquals(1_798_192_302_077, told.at)
        assertEquals(listOf<Int?>(229_362, -139, -15, -115, -15), told.run { listOf(earfcn, rsrp, rsrq, rssi, sinr) })
        // Only an earlier stay's, no channel, no level, nothing.
        assertNull(NtnMetricsLog.latest(log, 1_798_192_400_000))
        assertNull(NtnMetricsLog.latest(line("1798192302.077", -139, -15, earfcn = 0), 0))
        assertNull(NtnMetricsLog.latest(line("1798192302.077", 0, 0), 0)!!.rsrp)
        assertNull(NtnMetricsLog.latest("", 0))
    }

    @Test
    fun readWhileOnTheCellAndForgottenAfter() {
        var log = line("1798192200.000", -120, 5)
        var reads = 0
        val metrics = NtnMetricsLog({ reads++; log }, { it() })
        val start = 1_798_192_290_000L
        assertNull(metrics.item(false, start - 1_000))
        assertEquals(0, reads)
        // The last stay's line is not this one's.
        assertNull(metrics.item(true, start))
        log = line("1798192292.072", -130, -3)
        assertNull(metrics.item(true, start + 1_000))
        val item = metrics.item(true, start + 5_000)!!
        assertEquals(2_928, item.ageMs)
        assertEquals(229_362, SdmDecode.Bytes(item.bytes).u32(0))
        assertEquals(2, reads)
        assertNotNull(metrics.item(true, start + 6_000))
        assertNull(metrics.item(false, start + 7_000))
        assertNull(metrics.item(true, start + 8_000))
    }
}
