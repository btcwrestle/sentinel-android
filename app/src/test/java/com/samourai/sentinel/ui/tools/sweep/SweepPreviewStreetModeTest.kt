package com.samourai.sentinel.ui.tools.sweep

import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.sentinel.util.MonetaryUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #643: the sweep preview painted the balance of the unspent outputs and
 * the cost of the sweep transaction in the clear with street mode on.
 * Both now read through [SweepPreviewAmounts], which masks with the
 * shared street-mode mask, and every rewrite of the cost (slider,
 * custom fee, back to slider) goes through the same door.
 */
class SweepPreviewStreetModeTest {

    @Test
    fun `street mode masks the balance of unspent output`() {
        val text = SweepPreviewAmounts.balanceText(123_456L, streetMode = true)
        assertEquals(BalanceDisplayFormatter.MASKED_TEXT, text)
        assertFalse(text.any { it.isDigit() })
    }

    @Test
    fun `street mode masks the cost of the sweep transaction`() {
        val text = SweepPreviewAmounts.costText(2_345L, streetMode = true)
        assertEquals(BalanceDisplayFormatter.MASKED_TEXT, text)
        assertFalse(text.any { it.isDigit() })
    }

    @Test
    fun `street mode off keeps the existing readouts`() {
        assertEquals(
            "${MonetaryUtil.getInstance().getBTCDecimalFormat(123_456L)} BTC",
            SweepPreviewAmounts.balanceText(123_456L, streetMode = false)
        )
        assertEquals("2345 sats", SweepPreviewAmounts.costText(2_345L, streetMode = false))
    }

    @Test
    fun `every preview write of the balance and the cost goes through the masking door`() {
        val preview = previewSource()

        // The balance line is drawn only through the helper, with the street-mode flag.
        assertTrue(preview.contains("binding.amount.text = SweepPreviewAmounts.balanceText("))
        assertEquals(1, Regex("""binding\.amount\.text\s*=""").findAll(preview).count())
        assertFalse(preview.contains("getBTCDecimalFormat"))

        // The cost is written in one place (plus the "-" for an unusable custom rate).
        val costWrites = Regex("""binding\.totalMinerFee\.text\s*=\s*([^\n]+)""")
            .findAll(preview).map { it.groupValues[1].trim() }.toList()
        assertEquals(
            listOf("\"-\"", "SweepPreviewAmounts.costText(feeSats, streetMode())"),
            costWrites.sorted()
        )
        assertFalse(Regex("""\} sats"|\bfee sats"""").containsMatchIn(preview))

        // Initial render, slider change, custom rate and back-to-slider all repaint through showCost.
        assertEquals(4, Regex("""\bshowCost\(""").findAll(preview).count() - 1)

        assertTrue(preview.contains("prefsUtil.streetMode == true"))
    }

    private fun previewSource(): String {
        val relative = "app/src/main/java/com/samourai/sentinel/ui/tools/sweep/SweepPrivKeyFragment.kt"
        val file = sequenceOf(File(relative), File(relative.removePrefix("app/"))).firstOrNull { it.isFile }
            ?: error("missing $relative from ${File(".").absolutePath}")
        return file.readText()
            .substringAfter("class PreviewBottomSheet")
            .substringBefore("class ScanPrivKeyFragment")
    }
}
