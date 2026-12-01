package com.samourai.sentinel.ui.collectionDetails.send

/**
 * #644 slice 1: Sparrow-style pagination for the tx diagram sides.
 *
 * Sparrow's TransactionDiagram caps a side at 8 inputs / 6 outputs
 * and folds the overflow into one "N more..." aggregate row - the
 * phone adaptation of its scrollable side windows. Pure data: rows
 * in, sides out. The render walks [TxDiagramPage]; the builder in
 * TxDiagram.kt is untouched.
 *
 * Fee and the spends-entirely line are not side rows (fee is its own
 * branch in Sparrow), so they pass straight through to the page.
 */
internal data class TxDiagramSide(
    /** The rows the side paints, in order. */
    val rows: List<TxDiagramRow>,
    /**
     * Rows hidden behind the aggregate, or 0 when the side fits.
     * Sparrow's shape: cap - 1 real rows plus the aggregate, so a
     * side never paints more than its cap.
     */
    val moreCount: Int,
    /** The summed sats of the hidden rows, for the aggregate's value. */
    val moreSats: Long,
)

internal data class TxDiagramPage(
    val inputs: TxDiagramSide,
    val outputs: TxDiagramSide,
    val feeSats: Long,
    /**
     * #644 slice 3: true when the fee is strictly above 10% of the
     * payment - Sparrow's warning shape. Derived here on pure data so
     * the render never re-derives it; exactly 10% stays quiet, and a
     * page with no matched payment never warns.
     */
    val feeIsHigh: Boolean,
    val spendsEntirely: Boolean,
)

/** Sparrow's own caps: MAX_UTXOS / MAX_PAYMENTS. */
internal const val TX_DIAGRAM_MAX_INPUTS = 8
internal const val TX_DIAGRAM_MAX_OUTPUTS = 6

internal fun paginateTxDiagram(diagram: TxDiagram): TxDiagramPage =
    TxDiagramPage(
        inputs = paginateSide(
            diagram.rows.filter { it.kind == TxDiagramRow.Kind.INPUT },
            TX_DIAGRAM_MAX_INPUTS,
        ),
        outputs = paginateSide(
            diagram.rows.filter { it.kind != TxDiagramRow.Kind.INPUT },
            TX_DIAGRAM_MAX_OUTPUTS,
        ),
        feeSats = diagram.feeSats,
        feeIsHigh = diagram.paymentSats > 0L &&
            diagram.feeSats * 10 > diagram.paymentSats,
        spendsEntirely = diagram.spendsEntirely,
    )

private fun paginateSide(rows: List<TxDiagramRow>, cap: Int): TxDiagramSide =
    if (rows.size <= cap) {
        TxDiagramSide(rows = rows, moreCount = 0, moreSats = 0L)
    } else {
        val shown = rows.take(cap - 1)
        val hidden = rows.drop(cap - 1)
        TxDiagramSide(
            rows = shown,
            moreCount = hidden.size,
            moreSats = hidden.sumOf { it.sats },
        )
    }

/**
 * #672 / #701: interleave a shorter side's invisible padding so its
 * real rows spread evenly down the card instead of bunching mid-card.
 *
 * Both columns share one row grid - [rowCount] slots, the taller
 * side's count - and every real row paints a branch through the
 * card's center hub. Half-before/half-after padding (#666 item 2)
 * parked the short side's rows mid-card, so its branches overlapped
 * in a tight clump next to the hub while the tall side fanned wall
 * to wall. Flooring Sparrow's x = (k + 1) * rowCount / (real + 1)
 * mark then shifted the shorter side downward whenever x landed on
 * an exact integer (2 in 3 sat on [1, 2], 3 in 4 on [1, 2, 3]).
 *
 * The first half of the real rows now rounds down from x - 0.5, and
 * the second half mirrors the first, so occupied slots are strictly
 * mirror-symmetric whenever symmetry is possible (even real, or odd
 * rowCount). A lone middle row - odd real - lands on
 * (rowCount - 1) / 2, so #666 item 2's mid-card ask survives. Pure:
 * the side's real sats in, sats-or-null out, same sats in the same
 * order. The nulls stay invisible - the canvas draws neither curve
 * nor circle for them, and the screen inserts the placeholder rows
 * at the same slots.
 */
internal fun distributeSlots(slots: List<Long?>, rowCount: Int): List<Long?> {
    val real = slots.size
    if (rowCount <= real) return slots
    val distributed = MutableList<Long?>(rowCount) { null }
    slots.forEachIndexed { k, sats ->
        distributed[slotIndex(k, real, rowCount)] = sats
    }
    return distributed
}

/**
 * Grid slot for real row [k] of [real] rows in a [rowCount]-slot grid.
 * First-half indices: floor(x - 0.5) with x the Sparrow mark above.
 * Second-half indices mirror the first; a lone middle row (odd [real])
 * lands on (rowCount - 1) / 2.
 */
private fun slotIndex(k: Int, real: Int, rowCount: Int): Int = when {
    k < real / 2 ->
        (2 * (k + 1) * rowCount - (real + 1)) / (2 * (real + 1))
    k >= (real + 1) / 2 ->
        rowCount - 1 - slotIndex(real - 1 - k, real, rowCount)
    else ->
        (rowCount - 1) / 2
}
