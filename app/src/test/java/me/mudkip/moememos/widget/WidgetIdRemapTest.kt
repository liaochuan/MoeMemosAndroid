package me.mudkip.moememos.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WidgetIdRemapTest {
    @Test
    fun pairsSkipsUnchangedIdsAndKeepsOrder() {
        val remap = WidgetIdRemap.of(intArrayOf(11, 12, 13), intArrayOf(21, 12, 23))!!
        assertEquals(listOf(11 to 21, 13 to 23), remap.pairs)
    }

    @Test
    fun ofRejectsEmptyOrMismatchedArrays() {
        assertNull(WidgetIdRemap.of(null, intArrayOf(1)))
        assertNull(WidgetIdRemap.of(intArrayOf(), intArrayOf()))
        assertNull(WidgetIdRemap.of(intArrayOf(1, 2), intArrayOf(3)))
        assertNull(WidgetIdRemap.of(intArrayOf(1), null))
    }

    @Test
    fun ofAcceptsEqualLengthArrays() {
        val remap = WidgetIdRemap.of(intArrayOf(1), intArrayOf(2))!!
        assertEquals(listOf(1 to 2), remap.pairs)
    }
}
