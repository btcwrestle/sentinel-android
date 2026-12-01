package com.samourai.sentinel.ui.collectionDetails.send

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout

/**
 * #701 follow-up: give the two side columns a single exact height - the
 * compact natural height of the taller side - then lay each side's real
 * rows out in equal vertical bands.
 *
 * The review sheet's ScrollView uses fillViewport, so a wrap_content
 * body with only a minimumHeight and match_parent columns can be
 * measured against the viewport and grow the card until the PSBT QR
 * is pushed off the first screen. This helper never uses minimumHeight
 * and never reads laid-out [View.getHeight] values. It measures each
 * row with an UNSPECIFIED height spec (and a temporary wrap_content
 * layout param, so a previous 0dp-weight band cannot feed back) and
 * writes [LinearLayout.LayoutParams.height] to that compact target.
 * Calling [apply] twice is therefore idempotent.
 */
internal object TxDiagramColumnLayout {

    /**
     * Sizes [body] to [diagramBodyHeight] of the two columns' natural
     * row heights, stretches both columns to that exact height, and
     * gives every real row an equal band (0dp, weight 1, gravity
     * center_vertical). Returns the target height in pixels.
     */
    fun apply(
        body: LinearLayout,
        inputs: LinearLayout,
        outputs: LinearLayout,
        links: View,
        columnWidth: Int,
    ): Int {
        val target = diagramBodyHeight(
            naturalRowHeights(inputs, columnWidth),
            naturalRowHeights(outputs, columnWidth),
        )
        body.minimumHeight = 0
        (body.layoutParams as LinearLayout.LayoutParams).height = target
        stretchColumn(inputs)
        stretchColumn(outputs)
        (links.layoutParams as LinearLayout.LayoutParams).height =
            LinearLayout.LayoutParams.MATCH_PARENT
        body.requestLayout()
        return target
    }

    /** Restore wrap_content when the diagram card is hidden. */
    fun reset(body: LinearLayout) {
        body.minimumHeight = 0
        (body.layoutParams as LinearLayout.LayoutParams).height =
            LinearLayout.LayoutParams.WRAP_CONTENT
    }

    /**
     * Natural wrap_content height of each child in [column], measured
     * at [columnWidth]. Ignores the child's current layout height and
     * any previous weighted band, so a stretched pass cannot feed back
     * into the next [apply].
     */
    fun naturalRowHeights(column: LinearLayout, columnWidth: Int): List<Int> {
        val widthSpec = View.MeasureSpec.makeMeasureSpec(columnWidth, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        return (0 until column.childCount).map { index ->
            val row = column.getChildAt(index)
            val lp = row.layoutParams as? LinearLayout.LayoutParams
            val oldHeight = lp?.height
            val oldWeight = lp?.weight
            if (lp != null) {
                lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                lp.weight = 0f
            }
            row.forceLayout()
            row.measure(widthSpec, heightSpec)
            val height = row.measuredHeight
            if (lp != null && oldHeight != null && oldWeight != null) {
                lp.height = oldHeight
                lp.weight = oldWeight
            }
            height
        }
    }

    fun stretchColumn(column: LinearLayout) {
        (column.layoutParams as LinearLayout.LayoutParams).height =
            LinearLayout.LayoutParams.MATCH_PARENT
        for (index in 0 until column.childCount) {
            val row = column.getChildAt(index)
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            (row as? LinearLayout)?.gravity = Gravity.CENTER_VERTICAL
        }
    }

    fun wrapColumn(column: LinearLayout) {
        (column.layoutParams as LinearLayout.LayoutParams).height =
            LinearLayout.LayoutParams.WRAP_CONTENT
        for (index in 0 until column.childCount) {
            val row = column.getChildAt(index)
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
    }
}
