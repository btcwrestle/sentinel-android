package com.samourai.sentinel.ui.collectionDetails.send

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #644 slice 1: the pagination split - Sparrow's own caps (8 inputs /
 * 6 outputs) with one aggregate row per side when a side overflows.
 * Pure JVM: rows in, sides out, no Android, no network parameters.
 */
class TxDiagramPaginationTest {

    private fun inputRow(ordinal: Int, sats: Long) =
        TxDiagramRow(
            kind = TxDiagramRow.Kind.INPUT,
            label = null,
            ordinal = ordinal,
            sats = sats,
        )

    private fun changeRow(sats: Long) =
        TxDiagramRow(
            kind = TxDiagramRow.Kind.CHANGE,
            label = null,
            ordinal = 0,
            sats = sats,
        )

    private fun diagramOf(inputs: List<TxDiagramRow>, outputs: List<TxDiagramRow>) =
        TxDiagram(
            rows = inputs + outputs,
            feeSats = 42L,
            paymentSats = 0L,
            spendsEntirely = false,
        )

    @Test
    fun under_the_caps_no_aggregate_row() {
        val page = paginateTxDiagram(
            diagramOf(
                (0 until 3).map { inputRow(it + 1, 1000L + it) },
                listOf(changeRow(500L)),
            )
        )
        assertEquals(3, page.inputs.rows.size)
        assertEquals(0, page.inputs.moreCount)
        assertEquals(0L, page.inputs.moreSats)
        assertEquals(1, page.outputs.rows.size)
        assertEquals(0, page.outputs.moreCount)
        assertEquals(0L, page.outputs.moreSats)
    }

    @Test
    fun at_the_caps_no_aggregate_row() {
        val page = paginateTxDiagram(
            diagramOf(
                (0 until 8).map { inputRow(it + 1, 1000L) },
                (0 until 6).map { changeRow(500L) },
            )
        )
        assertEquals(8, page.inputs.rows.size)
        assertEquals(0, page.inputs.moreCount)
        assertEquals(6, page.outputs.rows.size)
        assertEquals(0, page.outputs.moreCount)
    }

    @Test
    fun inputs_over_the_cap_fold_into_one_aggregate() {
        // 10 inputs: 7 shown, 3 folded. Hidden sats 1007 + 1008 + 1009.
        val page = paginateTxDiagram(
            diagramOf(
                (0 until 10).map { inputRow(it + 1, 1000L + it) },
                listOf(changeRow(500L)),
            )
        )
        assertEquals(7, page.inputs.rows.size)
        assertEquals(1000L, page.inputs.rows.first().sats)
        assertEquals(1006L, page.inputs.rows.last().sats)
        assertEquals(3, page.inputs.moreCount)
        assertEquals(3024L, page.inputs.moreSats)
    }

    @Test
    fun outputs_over_the_cap_fold_into_one_aggregate() {
        // 8 outputs: 5 shown, 3 folded. Hidden sats 505 + 506 + 507.
        val page = paginateTxDiagram(
            diagramOf(
                listOf(inputRow(1, 1000L)),
                (0 until 8).map { changeRow(500L + it) },
            )
        )
        assertEquals(5, page.outputs.rows.size)
        assertEquals(3, page.outputs.moreCount)
        assertEquals(1518L, page.outputs.moreSats)
    }

    @Test
    fun one_over_the_cap_is_two_hidden_rows() {
        val page = paginateTxDiagram(
            diagramOf(
                (0 until 9).map { inputRow(it + 1, 1000L) },
                listOf(changeRow(500L)),
            )
        )
        assertEquals(7, page.inputs.rows.size)
        assertEquals(2, page.inputs.moreCount)
        assertEquals(2000L, page.inputs.moreSats)
    }

    @Test
    fun fee_and_spends_entirely_pass_through() {
        val page = paginateTxDiagram(
            TxDiagram(
                rows = listOf(inputRow(1, 1000L), changeRow(500L)),
                feeSats = 42L,
                paymentSats = 500L,
                spendsEntirely = true,
            )
        )
        assertEquals(42L, page.feeSats)
        assertFalse(page.feeIsHigh)
        assertTrue(page.spendsEntirely)
    }

    @Test
    fun fee_is_high_strictly_above_10_percent_of_the_payment() {
        fun pageOf(feeSats: Long, paymentSats: Long) = paginateTxDiagram(
            TxDiagram(
                rows = listOf(inputRow(1, 1000L), changeRow(500L)),
                feeSats = feeSats,
                paymentSats = paymentSats,
                spendsEntirely = false,
            )
        )
        // 1500 sat fee on a 10000 sat payment: 15% - warns.
        assertTrue(pageOf(1_500L, 10_000L).feeIsHigh)
        // Exactly 10% stays quiet: Sparrow's edge is strictly above.
        assertFalse(pageOf(1_000L, 10_000L).feeIsHigh)
        // No matched payment (0 sats): never warns, whatever the fee.
        assertFalse(pageOf(1_500L, 0L).feeIsHigh)
    }

    @Test
    fun shorter_side_spreads_its_rows_across_the_whole_card() {
        // #701: 8 shared slots - a 9-input compose paginates to 7 rows
        // plus the aggregate - and 3 real output slots: payment, change
        // and fee. They land on slots 1, 3, 6: the first half rounds
        // down from Sparrow's 1/4 mark, the odd-real middle sits on
        // the lower center slot, and the last row mirrors the first.
        val distributed = distributeSlots(listOf(700L, 200L, 100L), 8)
        assertEquals(
            listOf<Long?>(null, 700L, null, 200L, null, null, 100L, null),
            distributed,
        )
    }

    @Test
    fun a_lone_row_still_lands_mid_card() {
        // #666 item 2 survives #701: one real slot among 8 shared
        // slots lands on (rowCount - 1) / 2, the lower of the two
        // center slots when the grid is even.
        assertEquals(
            listOf<Long?>(null, null, null, 5_000L, null, null, null, null),
            distributeSlots(listOf(5_000L), 8),
        )
    }

    @Test
    fun a_single_pad_row_sits_between_the_mirrored_outers() {
        // #701: 3 real slots share 4 grid slots. The outers land on
        // 0 and 3, the middle row on the lower center slot, and the
        // one pad sits between them on slot 2. The sats keep their
        // order throughout.
        assertEquals(
            listOf<Long?>(1_000L, 2_000L, null, 3_000L),
            distributeSlots(listOf(1_000L, 2_000L, 3_000L), 4),
        )
    }

    @Test
    fun a_side_that_fits_the_grid_is_untouched() {
        val slots = listOf(1_000L, 2_000L)
        assertEquals(slots, distributeSlots(slots, 2))
        assertEquals(slots, distributeSlots(slots, 1))
    }

    @Test
    fun distributeSlots_lands_on_the_symmetric_layouts() {
        // #701: the floor-division bug put 2-in-3 on [1, 2], 2-in-6
        // on [2, 4], and 3-in-4 on [1, 2, 3] - every shorter side
        // shifted down. The mirror placement centers them instead.
        assertEquals(
            listOf<Long?>(10L, null, 20L),
            distributeSlots(listOf(10L, 20L), 3),
        )
        assertEquals(
            listOf<Long?>(null, 10L, null, null, 20L, null),
            distributeSlots(listOf(10L, 20L), 6),
        )
        assertEquals(
            listOf<Long?>(10L, 20L, null, 30L),
            distributeSlots(listOf(10L, 20L, 30L), 4),
        )
        assertEquals(
            listOf<Long?>(null, 10L, 20L, null, null, 30L, 40L, null),
            distributeSlots(listOf(10L, 20L, 30L, 40L), 8),
        )
        // Odd real in an even grid: the lone row sits on the lower
        // of the two center slots, (rowCount - 1) / 2.
        assertEquals(
            listOf<Long?>(10L, null),
            distributeSlots(listOf(10L), 2),
        )
        assertEquals(
            listOf<Long?>(null, 10L, null),
            distributeSlots(listOf(10L), 3),
        )
        assertEquals(
            listOf<Long?>(null, 10L, null, null),
            distributeSlots(listOf(10L), 4),
        )
    }

    /**
     * #701: every shorter side of at most 12 shared slots keeps its
     * values in order, fills the grid exactly, and is strictly
     * mirror-symmetric whenever symmetry is possible - even [real],
     * or odd [rowCount].
     */
    @Test
    fun distributeSlots_is_ordered_and_mirror_symmetric_when_possible() {
        for (rowCount in 1..12) {
            for (real in 1 until rowCount) {
                val slots = (1L..real.toLong()).toList()
                val distributed = distributeSlots(slots, rowCount)
                assertEquals(rowCount, distributed.size)
                val occupied = distributed.mapIndexedNotNull { index, sats ->
                    sats?.let { index to it }
                }
                assertEquals(slots, occupied.map { it.second })
                if (real % 2 == 0 || rowCount % 2 == 1) {
                    for (index in 0 until rowCount) {
                        assertEquals(
                            "mirror $real in $rowCount at $index",
                            distributed[index] != null,
                            distributed[rowCount - 1 - index] != null,
                        )
                    }
                }
            }
        }
    }
}
