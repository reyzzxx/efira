package com.efira.app.ui.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The modem page's columns by window width: phone, unfolded Fold (medium), tablet (expanded). */
class WideColumnsTest {
    @Test
    fun phoneHasOneColumn() {
        assertEquals(Arrangement(), arrangement(412f, 1f, mapOffered = true))
        // A Flip's cover screen.
        assertEquals(Arrangement(), arrangement(340f, 1f, mapOffered = true))
    }

    /** An unfolded Fold upright: cell table and one page, the map in its own section. */
    @Test
    fun foldUprightHasTwoColumns() {
        val fold = arrangement(673f, 1f, mapOffered = true)
        assertTrue(fold.pinned)
        assertFalse(fold.map)
        assertEquals(1, fold.columns)
    }

    /** A half too narrow at a large page scale stays one column. */
    @Test
    fun largeScaleStaysOneColumn() = assertEquals(Arrangement(), arrangement(673f, 1.2f, mapOffered = true))

    @Test
    fun splitsAtTheFold() {
        assertEquals(400f, mediumSplitDp(750f, 400f))
        assertEquals(375f, mediumSplitDp(750f, null))
        // A fold outside the window (another display area) is ignored.
        assertEquals(375f, mediumSplitDp(750f, 900f))
    }

    /** A fold leaving one side too narrow keeps one column rather than a cramped one. */
    @Test
    fun foldTooOffCentreStaysOneColumn() = assertEquals(Arrangement(), arrangement(673f, 1f, mapOffered = true, fold = 200f))

    @Test
    fun tabletKeepsItsColumns() {
        val wide = arrangement(1280f, 1f, mapOffered = true)
        assertTrue(wide.pinned)
        assertTrue(wide.map)
    }
}
