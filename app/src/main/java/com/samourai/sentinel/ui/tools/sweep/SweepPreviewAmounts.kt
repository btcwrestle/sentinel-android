package com.samourai.sentinel.ui.tools.sweep

import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.sentinel.util.BalanceDisplayMode
import com.samourai.sentinel.util.MonetaryUtil

/**
 * #643: the two amounts the sweep preview shows, the balance of the
 * unspent outputs and the cost of the sweep transaction. Street mode
 * masks both through [BalanceDisplayFormatter], the same mask the
 * send surfaces use, so the preview never paints the figures it hides
 * everywhere else. The sat/vB rate is not an amount and stays visible.
 * With street mode off the readouts are unchanged.
 */
internal object SweepPreviewAmounts {

    fun balanceText(sats: Long, streetMode: Boolean): String =
        if (streetMode) {
            BalanceDisplayFormatter.format(sats, BalanceDisplayMode.MASKED)
        } else {
            "${MonetaryUtil.getInstance().getBTCDecimalFormat(sats)} BTC"
        }

    fun costText(feeSats: Long, streetMode: Boolean): String =
        if (streetMode) {
            BalanceDisplayFormatter.format(feeSats, BalanceDisplayMode.MASKED)
        } else {
            "$feeSats sats"
        }
}
