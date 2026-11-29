package cc.ptoe.easytier.compose

import cc.ptoe.easytier.compose.ui.components.DetailRowWidths
import cc.ptoe.easytier.compose.ui.components.splitDetailRowWidths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailRowWidthsTest {

    @Test
    fun `label and value that fit keep their natural widths`() {
        assertEquals(DetailRowWidths(label = 100, value = 288), splitDetailRowWidths(400, 100, 150, 12))
    }

    @Test
    fun `a long value can no longer squeeze a short label`() {
        // "Server" next to "Disconnected (retrying)" on a phone-width row.
        val widths = splitDetailRowWidths(available = 300, labelWidth = 70, valueWidth = 320, spacing = 12)
        assertEquals(70, widths.label)
        assertEquals(218, widths.value) // the value wraps
    }

    @Test
    fun `a long label keeps at least its share and the value the rest`() {
        val widths = splitDetailRowWidths(available = 300, labelWidth = 400, valueWidth = 400, spacing = 12)
        assertTrue(widths.label >= (288 * 0.4).toInt())
        assertEquals(288, widths.label + widths.value)
        assertTrue(widths.value >= 288 / 2)
    }

    @Test
    fun `a long label wraps less when the value is short`() {
        val widths = splitDetailRowWidths(available = 300, labelWidth = 260, valueWidth = 80, spacing = 12)
        assertEquals(DetailRowWidths(label = 208, value = 80), widths)
    }

    @Test
    fun `no negative widths on a tiny row`() {
        val widths = splitDetailRowWidths(available = 5, labelWidth = 50, valueWidth = 50, spacing = 12)
        assertEquals(DetailRowWidths(0, 0), widths)
    }
}
