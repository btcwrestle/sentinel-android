package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.DojoContact

internal enum class DojoRowTone {
    GREEN,
    QUIET,
    AMBER,
    RED,
}

internal data class DojoRowPresentation(
    val text: String,
    val tone: DojoRowTone,
    val showRetry: Boolean = false,
)

/**
 * Network screen Dojo row, from [DojoContact] rather than from pairing.
 *
 * A last successful contact stays "Connected" (green) for
 * [NetworkRowLiveliness.GRACE_MS] while a re-check runs, with no
 * checking cue. The window is measured from when the check started.
 * With no prior contact, the row stays on a quiet "Not checked yet"
 * until a result arrives or the window lapses. Hard failures (a Dojo
 * error or an unreachable host) change at once and offer "Tap to
 * retry". A retry in flight uses the shared "Checking…" line. Tor
 * down, STARTING, or a 1–99 bootstrap never paints green: the check
 * is Tor-only and fail-closed. An ON-but-not-ready gap can keep the
 * last green only while its gap clock is inside 60s.
 */
internal object DojoStatusRow {
    const val CONNECTED = "Connected"
    const val CHECKING = NetworkRowLiveliness.CHECKING
    const val NOT_CHECKED = NetworkRowLiveliness.NOT_CHECKED
    const val COULD_NOT_CONFIRM = NetworkRowLiveliness.COULD_NOT_CONFIRM
    const val DOJO_ERROR = "Dojo returned an error"
    const val UNREACHABLE = "Could not reach Dojo"

    /** @see NetworkRowLiveliness.GRACE_MS */
    const val RECENT_MS = NetworkRowLiveliness.GRACE_MS

    /**
     * Next value of the check/gap clock. An ON-but-not-ready gap
     * starts the clock once and leaves it running so the 60s bound
     * actually ends. A probe or retry does the same. The clock is
     * cleared only when idle outside that gap (ready, Tor down, or
     * bootstrapping), so an idle success can keep last-known green
     * without an open window.
     */
    fun nextCheckingSince(
        current: Long?,
        now: Long,
        checking: Boolean,
        retrying: Boolean,
        torReady: Boolean,
        torDown: Boolean,
        torBootstrapping: Boolean,
    ): Long? {
        val inNotReadyGap = !torReady && !torDown && !torBootstrapping
        if (inNotReadyGap) return current ?: now
        if (checking || retrying) return current ?: now
        return null
    }

    fun present(
        contact: DojoContact,
        now: Long,
        torReady: Boolean,
        checking: Boolean,
        torDown: Boolean = false,
        checkingSinceMillis: Long? = null,
        retrying: Boolean = false,
        torBootstrapping: Boolean = false,
    ): DojoRowPresentation {
        if ((torDown || torBootstrapping) && !retrying) {
            return DojoRowPresentation(NOT_CHECKED, DojoRowTone.QUIET)
        }
        if (!torReady && !retrying) {
            val reachable = contact as? DojoContact.Reachable
            // A not-ready gap must have a started clock. A null clock
            // is not the idle-after-success case and must not hold
            // last-known green with no 60s bound.
            val decision = NetworkRowLiveliness.decide(
                hardFailure = false,
                confirmedAtMillis = if (checkingSinceMillis != null) reachable?.atMillis else null,
                checkingSinceMillis = checkingSinceMillis,
                now = now,
                retrying = false,
            )
            return when (decision.phase) {
                NetworkRowLiveliness.Phase.LAST_GOOD ->
                    DojoRowPresentation(CONNECTED, DojoRowTone.GREEN)
                NetworkRowLiveliness.Phase.GRACE_EXCEEDED ->
                    DojoRowPresentation(COULD_NOT_CONFIRM, DojoRowTone.AMBER, showRetry = true)
                else ->
                    DojoRowPresentation(NOT_CHECKED, DojoRowTone.QUIET)
            }
        }
        val hardFailure = contact is DojoContact.DojoError || contact is DojoContact.Unreachable
        val decision = NetworkRowLiveliness.decide(
            hardFailure = hardFailure,
            confirmedAtMillis = (contact as? DojoContact.Reachable)?.atMillis,
            checkingSinceMillis = if (checking || retrying) checkingSinceMillis else null,
            now = now,
            retrying = retrying,
        )
        return when (decision.phase) {
            NetworkRowLiveliness.Phase.LAST_GOOD ->
                DojoRowPresentation(CONNECTED, DojoRowTone.GREEN)
            NetworkRowLiveliness.Phase.UNCHECKED ->
                DojoRowPresentation(NOT_CHECKED, DojoRowTone.QUIET)
            NetworkRowLiveliness.Phase.RETRYING ->
                DojoRowPresentation(CHECKING, DojoRowTone.QUIET)
            NetworkRowLiveliness.Phase.GRACE_EXCEEDED ->
                DojoRowPresentation(COULD_NOT_CONFIRM, DojoRowTone.AMBER, showRetry = true)
            NetworkRowLiveliness.Phase.HARD_FAILURE -> when (contact) {
                is DojoContact.Unreachable ->
                    DojoRowPresentation(UNREACHABLE, DojoRowTone.RED, showRetry = true)
                else ->
                    DojoRowPresentation(DOJO_ERROR, DojoRowTone.AMBER, showRetry = true)
            }
        }
    }

    /**
     * A lightweight check while the row is open. Not when Tor is down.
     * Hard failures wait for a "Tap to retry". A still-green contact
     * is re-checked in the background.
     */
    fun shouldProbe(
        contact: DojoContact,
        now: Long,
        torReady: Boolean,
        force: Boolean = false,
    ): Boolean {
        if (!torReady) return false
        if (force) return true
        return when (contact) {
            is DojoContact.Unknown -> true
            is DojoContact.Reachable -> true
            is DojoContact.DojoError, is DojoContact.Unreachable -> false
        }
    }
}
