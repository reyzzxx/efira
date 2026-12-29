package com.efira.app.modem.qc

import android.content.Context
import com.efira.app.core.TypedPrefs

/**
 * How a TDD carrier's frame is split between downlink and uplink (the share of time each way carries data), for the
 * peak rates of [ComboRate]. Uplink counts only UL subframes or slots (LTE's UpPTS carries no PUSCH; NR's special slot
 * gives its UL symbols to SRS and PUCCH). Downlink counts an NR special slot by its DL symbols out of 14, and an LTE
 * special subframe by its transport block: 0.75 of a normal one in special subframe config 7, none in 5 (TS 36.213
 * 7.1.7). [MAX] is the whole frame each way; no operator runs that.
 * Which network runs which: android/docs/tdd-frames.md.
 */
enum class TddFrame(val id: String, val rat: ComboRate.Rat?, val title: String, val detail: String, val down: Double, val up: Double) {
    LTE_2("lte-2", ComboRate.Rat.LTE, "Config 2", "DSUDD · special 7 (10:2:2)", (6 + 2 * 0.75) / 10, 2 / 10.0),
    LTE_1("lte-1", ComboRate.Rat.LTE, "Config 1", "DSUUD · special 7 (10:2:2)", (4 + 2 * 0.75) / 10, 4 / 10.0),
    LTE_2_SSF5("lte-2-5", ComboRate.Rat.LTE, "Config 2, special 5", "DSUDD · special 5 (3:9:2), beside TD-SCDMA", 6 / 10.0, 2 / 10.0),
    LTE_5("lte-5", ComboRate.Rat.LTE, "Config 5", "DSUDDDDDDD · special 7 (10:2:2)", (8 + 0.75) / 10, 1 / 10.0),
    NR_DDDSU("nr-dddsu", ComboRate.Rat.FR1, "DDDSU", "2.5 ms · special 10:2:2", (3 + 10 / 14.0) / 5, 1 / 5.0),
    NR_7D2U("nr-7d1s2u", ComboRate.Rat.FR1, "DDDDDDDSUU", "5 ms, as LTE config 2 · special 6:4:4", (7 + 6 / 14.0) / 10, 2 / 10.0),
    NR_DDDSUDDSUU("nr-dddsuddsuu", ComboRate.Rat.FR1, "DDDSUDDSUU", "2.5 ms twice · special 10:2:2", (5 + 2 * 10 / 14.0) / 10, 3 / 10.0),
    NR_DDDSUUUUDD("nr-dddsuuuudd", ComboRate.Rat.FR1, "DDDSUUUUDD", "5 ms, as LTE config 1 · special 6:4:4", (5 + 6 / 14.0) / 10, 4 / 10.0),
    FR2_DDDSU("fr2-dddsu", ComboRate.Rat.FR2, "DDDSU", "120 kHz · special 10:2:2", (3 + 10 / 14.0) / 5, 1 / 5.0),
    FR2_DDSU("fr2-ddsu", ComboRate.Rat.FR2, "DDSU", "120 kHz · special 11:3:0", (2 + 11 / 14.0) / 4, 1 / 4.0),
    MAX("max", null, "No split", "the whole frame each way", 1.0, 1.0);

    companion object {
        fun byId(id: String?): TddFrame? = entries.firstOrNull { it.id == id }
    }
}

/**
 * The frame each TDD band is counted with: the most common operator frame ([DEFAULTS]) unless another was chosen,
 * stored on the phone and shared by every list. [key]: "B41" for LTE, "n41" for NR.
 */
object TddFrames {
    /**
     * Most common frames by band, counted by networks (android/docs/tdd-frames.md); other bands take their RAT's: LTE
     * config 2 (over 90 % of LTE TDD networks), NR DDDSU, FR2 DDDSU. NR bands refarmed from LTE TDD keep config 2 as
     * DDDDDDDSUU; n79 (China Mobile, China Broadnet) runs DDDSUDDSUU.
     */
    val DEFAULTS: Map<String, TddFrame> = mapOf(
        "n34" to TddFrame.NR_7D2U, "n38" to TddFrame.NR_7D2U, "n39" to TddFrame.NR_7D2U, "n40" to TddFrame.NR_7D2U,
        "n41" to TddFrame.NR_7D2U, "n48" to TddFrame.NR_7D2U, "n77" to TddFrame.NR_7D2U, "n90" to TddFrame.NR_7D2U,
        "n78" to TddFrame.NR_DDDSU, "n79" to TddFrame.NR_DDDSUDDSUU,
    )

    /** Frames chosen per band; others use the default. */
    @Volatile
    var chosen: Map<String, TddFrame> = emptyMap()
        internal set

    fun key(band: ComboBand): String = (if (band.nr) "n" else "B") + band.band

    fun default(band: ComboBand): TddFrame = DEFAULTS[key(band)] ?: when (ComboRate.rat(band)) {
        ComboRate.Rat.LTE -> TddFrame.LTE_2
        ComboRate.Rat.FR1 -> TddFrame.NR_DDDSU
        ComboRate.Rat.FR2 -> TddFrame.FR2_DDDSU
    }

    fun of(band: ComboBand): TddFrame = chosen[key(band)] ?: default(band)

    /** Frames a band can use: its RAT's, plus the whole frame. */
    fun choices(band: ComboBand): List<TddFrame> = TddFrame.entries.filter { it.rat == ComboRate.rat(band) || it == TddFrame.MAX }

    fun load(context: Context) {
        chosen = prefs(context).all.mapNotNull { (k, v) -> TddFrame.byId(v as? String)?.let { k to it } }.toMap()
    }

    /** Sets [frame] for band [key]; null or the default resets it. */
    fun choose(context: Context, key: String, frame: TddFrame?, default: TddFrame) {
        chosen = if (frame == null || frame == default) chosen - key else chosen + (key to frame)
        prefs(context).edit().apply { if (frame == null || frame == default) remove(key) else putString(key, frame.id) }.apply()
    }

    fun reset(context: Context) {
        chosen = emptyMap()
        prefs(context).edit().clear().apply()
    }

    private fun prefs(context: Context) = TypedPrefs(context, "tdd_frames")
}
