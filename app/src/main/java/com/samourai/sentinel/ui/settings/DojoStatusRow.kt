package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.DojoContact

internal enum class DojoRowTone {
    GREEN,
    AMBER,
    RED,
}

internal data class DojoRowPresentation(
    val text: String,
    val tone: DojoRowTone,
    val checkingCue: Boolean = false,
    val showRetry: Boolean = false,
)

/**
 * Network screen Dojo row, from [DojoContact] rather than from pairing.
 *
 * A recent successful contact stays green for [NetworkRowLiveliness.GRACE_MS]
 * while a re-check runs, with only a checking cue. Past that window, or
 * when nothing has been confirmed, the row is amber. Hard failures
 * (a Dojo error or an unreachable host) change at once and offer
 * "Tap to retry". Tor down never paints green: the check is Tor-only
 * and fail-closed. A brief not-ready gap can keep the last green.
 */
internal object DojoStatusRow {
    const val CONNECTED = "Connected"
    const val CHECKING = "Paired, checking\u2026"
    const val NOT_CHECKED = "Paired, not checked yet"
    const val DOJO_ERROR = "Dojo returned an error"
    const val UNREACHABLE = "Could not reach Dojo"

    /** @see NetworkRowLiveliness.GRACE_MS */
    const val RECENT_MS = NetworkRowLiveliness.GRACE_MS

    fun present(
        contact: DojoContact,
        now: Long,
        torReady: Boolean,
        checking: Boolean,
        torDown: Boolean = false,
        checkingSinceMillis: Long? = null,
    ): DojoRowPresentation {
        if (torDown) {
            return DojoRowPresentation(NOT_CHECKED, DojoRowTone.AMBER)
        }
        if (!torReady) {
            val reachable = contact as? DojoContact.Reachable
            if (reachable != null && NetworkRowLiveliness.withinGrace(reachable.atMillis, now)) {
                return DojoRowPresentation(
                    CONNECTED,
                    DojoRowTone.GREEN,
                    checkingCue = true,
                )
            }
            return DojoRowPresentation(NOT_CHECKED, DojoRowTone.AMBER)
        }
        val retry = NetworkRowLiveliness.retryReason(
            hardFailure = contact is DojoContact.DojoError || contact is DojoContact.Unreachable,
            confirmedAtMillis = (contact as? DojoContact.Reachable)?.atMillis,
            now = now,
            checkingSinceMillis = if (checking) checkingSinceMillis else null,
        )
        val showRetry = NetworkRowLiveliness.showRetry(retry)
        return when (contact) {
            is DojoContact.Unknown -> DojoRowPresentation(
                if (checking) CHECKING else NOT_CHECKED,
                DojoRowTone.AMBER,
                showRetry = showRetry,
            )
            is DojoContact.Reachable -> {
                if (NetworkRowLiveliness.withinGrace(contact.atMillis, now)) {
                    DojoRowPresentation(
                        CONNECTED,
                        DojoRowTone.GREEN,
                        checkingCue = checking,
                    )
                } else {
                    DojoRowPresentation(
                        if (checking) CHECKING else NOT_CHECKED,
                        DojoRowTone.AMBER,
                        showRetry = true,
                    )
                }
            }
            is DojoContact.DojoError -> DojoRowPresentation(
                DOJO_ERROR,
                DojoRowTone.AMBER,
                showRetry = true,
            )
            is DojoContact.Unreachable -> DojoRowPresentation(
                UNREACHABLE,
                DojoRowTone.RED,
                showRetry = true,
            )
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
