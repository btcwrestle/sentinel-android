package com.samourai.sentinel.ui.settings

/**
 * Shared Network-page liveliness: a last-confirmed connection stays
 * green for [GRACE_MS] while a re-check runs. Tunable in the 45–60s
 * range. Hard failures do not use this window.
 */
internal object NetworkRowLiveliness {
    const val GRACE_MS = 60_000L

    fun withinGrace(
        confirmedAtMillis: Long?,
        now: Long,
        graceMs: Long = GRACE_MS,
    ): Boolean {
        if (confirmedAtMillis == null) return false
        val age = now - confirmedAtMillis
        return age in 0L..graceMs
    }

    enum class RetryReason {
        NONE,
        GRACE_EXCEEDED,
        HARD_FAILURE,
    }

    fun showRetry(reason: RetryReason): Boolean = reason != RetryReason.NONE

    /**
     * "Tap to retry" is shown only after the grace window, or at once
     * on a hard failure. An in-window re-check does not get the control.
     */
    fun retryReason(
        hardFailure: Boolean,
        confirmedAtMillis: Long?,
        now: Long,
        checkingSinceMillis: Long? = null,
        graceMs: Long = GRACE_MS,
    ): RetryReason {
        if (hardFailure) return RetryReason.HARD_FAILURE
        if (withinGrace(confirmedAtMillis, now, graceMs)) return RetryReason.NONE
        if (confirmedAtMillis != null) return RetryReason.GRACE_EXCEEDED
        if (checkingSinceMillis != null) {
            val elapsed = now - checkingSinceMillis
            if (elapsed > graceMs) return RetryReason.GRACE_EXCEEDED
        }
        return RetryReason.NONE
    }
}
