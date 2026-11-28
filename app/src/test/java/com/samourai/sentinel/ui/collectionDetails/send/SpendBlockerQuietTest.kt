package com.samourai.sentinel.ui.collectionDetails.send

import com.samourai.sentinel.core.SyncRoundSignal
import com.samourai.sentinel.ui.collectionDetails.send.SendViewModel.SpendBlocker
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #702: the quiet rule. A compose refusal posted while a sync round is
 * still running was judged against a UTXO pool that round is rewriting,
 * so it stays unnamed; the round's own table writes re-run prepareSpend
 * and land the honest verdict. Nothing else is ever quieted: the Dojo
 * refusal speaks, every form error speaks, and the compose refusal
 * speaks once no round is in flight.
 */
class SpendBlockerQuietTest {

    @Test
    fun composeRefusalIsQuietWhileARoundRuns() {
        assertTrue(shouldBeQuiet(SpendBlocker.CANNOT_COMPOSE, roundInFlight = true))
    }

    @Test
    fun composeRefusalSpeaksOnceNoRoundIsInFlight() {
        assertFalse(shouldBeQuiet(SpendBlocker.CANNOT_COMPOSE, roundInFlight = false))
    }

    @Test
    fun dojoRefusalIsNeverQuiet() {
        assertFalse(shouldBeQuiet(SpendBlocker.NO_DOJO, roundInFlight = true))
        assertFalse(shouldBeQuiet(SpendBlocker.NO_DOJO, roundInFlight = false))
    }

    @Test
    fun formAndFundErrorsAreNeverQuiet() {
        listOf(
            SpendBlocker.NONE,
            SpendBlocker.NO_ADDRESS,
            SpendBlocker.INVALID_ADDRESS,
            SpendBlocker.WRONG_NETWORK,
            SpendBlocker.NO_AMOUNT,
            SpendBlocker.NO_FUNDS,
            SpendBlocker.INSUFFICIENT_FUNDS,
        ).forEach { blocker ->
            assertFalse(shouldBeQuiet(blocker, roundInFlight = true))
        }
    }

    @Test
    fun roundSignalTracksItsOwnFlight() {
        SyncRoundSignal.end()
        assertFalse(SyncRoundSignal.isRoundInFlight)
        SyncRoundSignal.begin()
        assertTrue(SyncRoundSignal.isRoundInFlight)
        SyncRoundSignal.end()
        assertFalse(SyncRoundSignal.isRoundInFlight)
    }
}
