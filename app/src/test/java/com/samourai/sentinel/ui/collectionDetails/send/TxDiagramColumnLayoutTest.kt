package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #701 follow-up: the diagram body is an exact compact height - the
 * taller side's natural wrap_content size - so a fillViewport
 * ScrollView cannot stretch the card and push the PSBT QR off the
 * first screen. [TxDiagramColumnLayout.apply] is idempotent, even
 * after a previous pass has already stretched the rows into equal
 * bands.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TxDiagramColumnLayoutTest {

    private fun inflate(): View {
        val context = ContextThemeWrapper(
            ApplicationProvider.getApplicationContext<Application>(),
            R.style.AppThemeV3,
        )
        return LayoutInflater.from(context).inflate(
            R.layout.fragment_broadcast_tx,
            FrameLayout(context),
            false,
        )
    }

    private fun layout(root: View) {
        root.measure(
            MeasureSpec.makeMeasureSpec(1080, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(2200, MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
    }

    private fun addRows(column: LinearLayout, count: Int, name: String) {
        repeat(count) { index ->
            val row = LayoutInflater.from(column.context).inflate(
                R.layout.item_tx_diagram_row,
                column,
                false,
            )
            row.findViewById<TextView>(R.id.txDiagramRowName).text = "$name $index"
            row.findViewById<TextView>(R.id.txDiagramRowValue).text = "0.12345678"
            column.addView(row)
        }
    }

    private fun columnWidth(body: LinearLayout, links: View): Int {
        val bodyWidth = body.width - body.paddingStart - body.paddingEnd
        val linksWidth = if (links.width > 0) links.width else links.layoutParams.width
        return ((bodyWidth - linksWidth) / 2).coerceAtLeast(0)
    }

    private fun apply(root: View): Int {
        val body = root.findViewById<LinearLayout>(R.id.txDiagramBody)
        val links = root.findViewById<View>(R.id.txDiagramLinks)
        val target = TxDiagramColumnLayout.apply(
            body = body,
            inputs = root.findViewById(R.id.txDiagramInputs),
            outputs = root.findViewById(R.id.txDiagramOutputs),
            links = links,
            columnWidth = columnWidth(body, links),
        )
        layout(root)
        return target
    }

    @Test
    fun eightByThreeBodyStaysCompactAndLeavesTheQrVisible() {
        val root = inflate()
        root.findViewById<View>(R.id.txDiagramCard).visibility = View.VISIBLE
        val body = root.findViewById<LinearLayout>(R.id.txDiagramBody)
        val inputs = root.findViewById<LinearLayout>(R.id.txDiagramInputs)
        val outputs = root.findViewById<LinearLayout>(R.id.txDiagramOutputs)
        addRows(inputs, 8, "Input")
        addRows(outputs, 3, "Out")
        layout(root)

        val width = columnWidth(body, root.findViewById(R.id.txDiagramLinks))
        val expected = diagramBodyHeight(
            TxDiagramColumnLayout.naturalRowHeights(inputs, width),
            TxDiagramColumnLayout.naturalRowHeights(outputs, width),
        )
        assertTrue("expected a compact 8-row body, was $expected", expected > 0)

        val first = apply(root)
        assertEquals(expected, first)
        assertEquals(expected, body.height)

        val second = apply(root)
        assertEquals(first, second)
        assertEquals(expected, body.height)

        val qr = root.findViewById<View>(R.id.psbtQRCodeCard)
        val qrHeight = (300 * root.resources.displayMetrics.density).toInt()
        assertEquals(qrHeight, qr.height)
        assertTrue(qr.height > 0)
        assertTrue(
            "diagram body filled the viewport and hid the QR",
            body.height + qr.height < 2200,
        )
        // The body is the compact 8-row height, not a 2.5x stretch
        // toward the 2200px viewport.
        assertTrue(
            "diagram body stretched toward the viewport: ${body.height} vs compact $expected",
            body.height < expected * 2,
        )
    }

    @Test
    fun applyShrinksAStretchedBodyBackToCompactHeight() {
        val root = inflate()
        root.findViewById<View>(R.id.txDiagramCard).visibility = View.VISIBLE
        val body = root.findViewById<LinearLayout>(R.id.txDiagramBody)
        addRows(root.findViewById(R.id.txDiagramInputs), 8, "Input")
        addRows(root.findViewById(R.id.txDiagramOutputs), 3, "Out")
        layout(root)

        val compact = apply(root)

        // Reproduce the runaway: a huge exact height and weighted
        // bands, as if the viewport had stretched the card.
        (body.layoutParams as LinearLayout.LayoutParams).height = 2000
        body.requestLayout()
        layout(root)
        assertEquals(2000, body.height)

        val restored = apply(root)
        assertEquals(compact, restored)
        assertEquals(compact, body.height)
    }

    @Test
    fun aRevealedAddressGrowsTheBodyByNaturalHeightOnly() {
        val root = inflate()
        root.findViewById<View>(R.id.txDiagramCard).visibility = View.VISIBLE
        val inputs = root.findViewById<LinearLayout>(R.id.txDiagramInputs)
        val outputs = root.findViewById<LinearLayout>(R.id.txDiagramOutputs)
        addRows(inputs, 2, "Input")
        addRows(outputs, 2, "Out")
        val address = outputs.getChildAt(0).findViewById<TextView>(R.id.txDiagramRowAddress)
        address.text = "bc1q" + "0123456789abcdef".repeat(4)
        address.visibility = View.VISIBLE
        layout(root)

        val body = root.findViewById<LinearLayout>(R.id.txDiagramBody)
        val width = columnWidth(body, root.findViewById(R.id.txDiagramLinks))
        val expected = diagramBodyHeight(
            TxDiagramColumnLayout.naturalRowHeights(inputs, width),
            TxDiagramColumnLayout.naturalRowHeights(outputs, width),
        )
        val first = apply(root)
        assertEquals(expected, first)
        assertEquals(expected, body.height)
        assertEquals(first, apply(root))
        assertEquals(expected, body.height)
        // The revealed row is taller than a one-line row, so the
        // 2-row body is taller than two compact one-line rows, but
        // still only 2 * that natural height.
        val compactOneLine = TxDiagramColumnLayout.naturalRowHeights(inputs, width).maxOrNull()!!
        assertTrue(expected >= 2 * compactOneLine)
        assertEquals(expected, 2 * TxDiagramColumnLayout.naturalRowHeights(outputs, width).maxOrNull()!!)
    }
}
