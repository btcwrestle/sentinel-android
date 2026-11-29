package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.tor.EnumTorState

internal enum class TorRowTone {
    GREEN,
    QUIET,
    AMBER,
    RED,
}

internal data class TorRowPresentation(
    val tone: TorRowTone,
    /** When true, the status line is the usual "Enabled" copy. */
    val showEnabledText: Boolean,
    val showRetry: Boolean,
    val recordConfirmed: Boolean,
    val clearConfirmed: Boolean,
)

/**
 * Last completed Tor connection (`ON` and bootstrap 100) for the
 * process. Used only to bridge an unknown / not-yet-reported gap.
 * Authoritative `OFF`, `STOPPING`, a start failure, or a fresh
 * bootstrap must clear it.
 */
internal object TorStatusMemory {
    @Volatile
    var lastConfirmedAt: Long? = null
        private set

    @Volatile
    var gapStartedAt: Long? = null
        private set

    fun recordConfirmed(now: Long) {
        lastConfirmedAt = now
        gapStartedAt = null
    }

    fun noteGap(now: Long) {
        if (gapStartedAt == null) gapStartedAt = now
    }

    /**
     * If Tor is already ready and nothing has been recorded this
     * process, seed the last-known-good timestamp so the Network
     * page does not open into a cold unknown gap.
     */
    fun seedFromReady(ready: Boolean, now: Long) {
        if (ready && lastConfirmedAt == null) recordConfirmed(now)
    }

    fun clear() {
        lastConfirmedAt = null
        gapStartedAt = null
    }
}

/**
 * Network-screen Tor row. Grace applies only to a missing or incomplete
 * snapshot after a confirmed connection, and is measured from when the
 * gap started. During that window the row stays on the last "Enabled"
 * (green) state with no checking cue. `OFF`, `STOPPING`, and a fresh
 * bootstrap (`STARTING`, or `ON` with progress 1–99) change at once
 * and never paint a stale green. A cold gap with no prior confirmation
 * stays quiet until a result arrives or the window lapses.
 */
internal object TorStatusRow {

    fun present(
        state: EnumTorState,
        progress: Int,
        torReady: Boolean,
        lastConfirmedAt: Long?,
        now: Long,
        gapStartedAt: Long? = null,
        graceMs: Long = NetworkRowLiveliness.GRACE_MS,
    ): TorRowPresentation {
        when (state) {
            EnumTorState.OFF, EnumTorState.STOPPING ->
                return TorRowPresentation(
                    tone = TorRowTone.RED,
                    showEnabledText = false,
                    showRetry = state == EnumTorState.OFF,
                    recordConfirmed = false,
                    clearConfirmed = true,
                )
            EnumTorState.STARTING ->
                return TorRowPresentation(
                    tone = TorRowTone.AMBER,
                    showEnabledText = false,
                    showRetry = false,
                    recordConfirmed = false,
                    clearConfirmed = true,
                )
            EnumTorState.ON -> {
                if (progress in 1..99) {
                    return TorRowPresentation(
                        tone = TorRowTone.AMBER,
                        showEnabledText = false,
                        showRetry = false,
                        recordConfirmed = false,
                        clearConfirmed = true,
                    )
                }
                if (torReady) {
                    return TorRowPresentation(
                        tone = TorRowTone.GREEN,
                        showEnabledText = true,
                        showRetry = false,
                        recordConfirmed = true,
                        clearConfirmed = false,
                    )
                }
                // ON, bootstrap complete or not yet reported, SOCKS or
                // readiness not published: the only gap that gets grace.
                val decision = NetworkRowLiveliness.decide(
                    hardFailure = false,
                    confirmedAtMillis = lastConfirmedAt,
                    checkingSinceMillis = gapStartedAt,
                    now = now,
                    graceMs = graceMs,
                )
                return when (decision.phase) {
                    NetworkRowLiveliness.Phase.LAST_GOOD -> TorRowPresentation(
                        tone = TorRowTone.GREEN,
                        showEnabledText = true,
                        showRetry = false,
                        recordConfirmed = false,
                        clearConfirmed = false,
                    )
                    NetworkRowLiveliness.Phase.GRACE_EXCEEDED -> TorRowPresentation(
                        tone = TorRowTone.AMBER,
                        showEnabledText = false,
                        showRetry = true,
                        recordConfirmed = false,
                        clearConfirmed = false,
                    )
                    else -> TorRowPresentation(
                        tone = TorRowTone.QUIET,
                        showEnabledText = false,
                        showRetry = false,
                        recordConfirmed = false,
                        clearConfirmed = false,
                    )
                }
            }
        }
    }
}
