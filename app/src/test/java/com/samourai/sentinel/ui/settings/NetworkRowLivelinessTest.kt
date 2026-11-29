package com.samourai.sentinel.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRowLivelinessTest {

    private val now = 2_000_000L
    private val grace = NetworkRowLiveliness.GRACE_MS

    @Test
    fun graceWindowIsInTheAgreedRangeAndInclusive() {
        assertTrue(grace in 45_000L..60_000L)
        assertTrue(NetworkRowLiveliness.withinGrace(now, now))
        assertTrue(NetworkRowLiveliness.withinGrace(now - grace, now))
        assertFalse(NetworkRowLiveliness.withinGrace(now - grace - 1, now))
        assertFalse(NetworkRowLiveliness.withinGrace(now + 1, now))
        assertFalse(NetworkRowLiveliness.withinGrace(null, now))
    }

    @Test
    fun retryIsOnlyForAHardFailureOrALapsedGraceWindow() {
        assertEquals(
            NetworkRowLiveliness.RetryReason.HARD_FAILURE,
            NetworkRowLiveliness.retryReason(
                hardFailure = true,
                confirmedAtMillis = now,
                now = now,
            ),
        )
        assertEquals(
            NetworkRowLiveliness.RetryReason.NONE,
            NetworkRowLiveliness.retryReason(
                hardFailure = false,
                confirmedAtMillis = now - 1_000,
                now = now,
            ),
        )
        assertEquals(
            NetworkRowLiveliness.RetryReason.GRACE_EXCEEDED,
            NetworkRowLiveliness.retryReason(
                hardFailure = false,
                confirmedAtMillis = now - grace - 1,
                now = now,
            ),
        )
        assertEquals(
            NetworkRowLiveliness.RetryReason.NONE,
            NetworkRowLiveliness.retryReason(
                hardFailure = false,
                confirmedAtMillis = null,
                now = now,
                checkingSinceMillis = now - 1_000,
            ),
        )
        assertEquals(
            NetworkRowLiveliness.RetryReason.GRACE_EXCEEDED,
            NetworkRowLiveliness.retryReason(
                hardFailure = false,
                confirmedAtMillis = null,
                now = now,
                checkingSinceMillis = now - grace - 1,
            ),
        )
        assertFalse(
            NetworkRowLiveliness.showRetry(NetworkRowLiveliness.RetryReason.NONE),
        )
        assertTrue(
            NetworkRowLiveliness.showRetry(NetworkRowLiveliness.RetryReason.GRACE_EXCEEDED),
        )
        assertTrue(
            NetworkRowLiveliness.showRetry(NetworkRowLiveliness.RetryReason.HARD_FAILURE),
        )
    }
}
