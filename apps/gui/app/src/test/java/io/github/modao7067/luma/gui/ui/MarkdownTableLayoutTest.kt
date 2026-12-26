package io.github.modao7067.luma.gui.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTableLayoutTest {
    private fun column(content: Int, floor: Int = 80) = TableColumnDemand(content, content.coerceIn(44, 248), floor)

    @Test fun columnsThatFitKeepTheirNaturalWidth() {
        assertArrayEquals(intArrayOf(60, 100, 90), fitTableColumns(listOf(column(60), column(100), column(90)), 320))
    }

    @Test fun oversizedTableShrinksWideColumnsToTheViewport() {
        val widths = fitTableColumns(listOf(column(60), column(500), column(248)), 330)
        assertEquals(330, widths.sum())
        assertEquals(60, widths[0])
        assertTrue(widths[1] > widths[2])
        assertTrue(widths.drop(1).all { it >= 80 })
    }

    @Test fun columnsNeverShrinkBelowTheirFloor() {
        val widths = fitTableColumns(listOf(column(200, floor = 150), column(248), column(248)), 330)
        assertEquals(330, widths.sum())
        assertTrue(widths[0] >= 150)
    }

    @Test fun tableScrollsWhenFloorsExceedTheViewport() {
        val columns = List(6) { column(200) }
        assertArrayEquals(IntArray(6) { 200 }, fitTableColumns(columns, 330))
    }
}
