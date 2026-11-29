package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.DojoContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DojoStatusRowTest {

    private val now = 1_000_000L
    private val grace = NetworkRowLiveliness.GRACE_MS

    @Test
    fun rowFollowsTheLastContact() {
        assertEquals(
            DojoRowPresentation(DojoStatusRow.CONNECTED, DojoRowTone.GREEN),
            DojoStatusRow.present(DojoContact.Reachable(now - 1_000), now, torReady = true, checking = false),
        )
        assertEquals(
            DojoRowPresentation(DojoStatusRow.NOT_CHECKED, DojoRowTone.QUIET),
            DojoStatusRow.present(DojoContact.Unknown, now, torReady = true, checking = false),
        )
        assertEquals(
            DojoRowPresentation(DojoStatusRow.NOT_CHECKED, DojoRowTone.QUIET),
            DojoStatusRow.present(
                DojoContact.Unknown, now, torReady = true, checking = true,
                checkingSinceMillis = now,
            ),
        )
        assertEquals(
            DojoRowPresentation(DojoStatusRow.DOJO_ERROR, DojoRowTone.AMBER, showRetry = true),
            DojoStatusRow.present(DojoContact.DojoError(now, 500, "http"), now, torReady = true, checking = false),
        )
        assertEquals(
            DojoRowPresentation(DojoStatusRow.UNREACHABLE, DojoRowTone.RED, showRetry = true),
            DojoStatusRow.present(
                DojoContact.Unreachable(now, "socks"),
                now,
                torReady = true,
                checking = false,
            ),
        )
    }

    @Test
    fun anOlderContactStaysGreenQuietlyWhileARecheckRuns() {
        val older = DojoContact.Reachable(now - grace * 5)
        val row = DojoStatusRow.present(
            older, now, torReady = true, checking = true,
            checkingSinceMillis = now - 1_000,
        )
        assertEquals(DojoStatusRow.CONNECTED, row.text)
        assertEquals(DojoRowTone.GREEN, row.tone)
        assertFalse(row.showRetry)
        assertTrue(DojoStatusRow.shouldProbe(older, now, torReady = true))
    }

    @Test
    fun graceExceededAndHardFailuresOfferRetryAndARetryShowsChecking() {
        val older = DojoContact.Reachable(now - grace * 5)
        val lapsed = DojoStatusRow.present(
            older, now, torReady = true, checking = true,
            checkingSinceMillis = now - grace - 1,
        )
        assertEquals(DojoStatusRow.COULD_NOT_CONFIRM, lapsed.text)
        assertEquals(DojoRowTone.AMBER, lapsed.tone)
        assertTrue(lapsed.showRetry)
        assertTrue(DojoStatusRow.shouldProbe(older, now, torReady = true))
        assertTrue(DojoStatusRow.shouldProbe(DojoContact.Unknown, now, torReady = true))
        assertFalse(
            DojoStatusRow.shouldProbe(DojoContact.DojoError(now, 500, "http"), now, torReady = true),
        )
        assertFalse(
            DojoStatusRow.shouldProbe(DojoContact.Unreachable(now, "io"), now, torReady = true),
        )
        assertTrue(
            DojoStatusRow.shouldProbe(DojoContact.Unreachable(now, "io"), now, torReady = true, force = true),
        )
        val retrying = DojoStatusRow.present(
            DojoContact.Unreachable(now, "io"),
            now,
            torReady = true,
            checking = true,
            checkingSinceMillis = now,
            retrying = true,
        )
        assertEquals(DojoStatusRow.CHECKING, retrying.text)
        assertEquals(DojoRowTone.QUIET, retrying.tone)
        assertFalse(retrying.showRetry)
    }

    @Test
    fun torDownNeverPaintsGreenButANotReadyGapCanKeepIt() {
        val reachable = DojoContact.Reachable(now - 1_000)
        val down = DojoStatusRow.present(
            reachable, now, torReady = false, checking = true, torDown = true,
        )
        assertEquals(DojoStatusRow.NOT_CHECKED, down.text)
        assertEquals(DojoRowTone.QUIET, down.tone)
        assertFalse(down.showRetry)
        val gap = DojoStatusRow.present(
            reachable, now, torReady = false, checking = true, torDown = false,
            checkingSinceMillis = now,
        )
        assertEquals(DojoStatusRow.CONNECTED, gap.text)
        assertEquals(DojoRowTone.GREEN, gap.tone)
        assertFalse(gap.showRetry)
        assertFalse(DojoStatusRow.shouldProbe(reachable, now, torReady = false))
    }

    @Test
    fun dojoAndExplorerShareTheUncheckedAndCheckingCopy() {
        assertEquals(NetworkRowLiveliness.NOT_CHECKED, DojoStatusRow.NOT_CHECKED)
        assertEquals(NetworkRowLiveliness.CHECKING, DojoStatusRow.CHECKING)
        assertEquals(NetworkRowLiveliness.COULD_NOT_CONFIRM, DojoStatusRow.COULD_NOT_CONFIRM)
    }


    @Test
    fun anOnNotReadyGapHoldsLastGreenOnlyForSixtySeconds() {
        val reachable = DojoContact.Reachable(now - grace * 5)
        val started = DojoStatusRow.nextCheckingSince(
            current = null,
            now = now,
            checking = false,
            retrying = false,
            torReady = false,
            torDown = false,
            torBootstrapping = false,
        )
        assertEquals(now, started)
        val held = DojoStatusRow.present(
            reachable, now, torReady = false, checking = false, torDown = false,
            checkingSinceMillis = started,
        )
        assertEquals(DojoStatusRow.CONNECTED, held.text)
        assertEquals(DojoRowTone.GREEN, held.tone)
        assertFalse(held.showRetry)

        val later = DojoStatusRow.nextCheckingSince(
            current = started,
            now = now + 30_000,
            checking = false,
            retrying = false,
            torReady = false,
            torDown = false,
            torBootstrapping = false,
        )
        assertEquals(started, later)

        val lapsed = DojoStatusRow.present(
            reachable, now + grace + 1, torReady = false, checking = false, torDown = false,
            checkingSinceMillis = started,
        )
        assertEquals(DojoStatusRow.COULD_NOT_CONFIRM, lapsed.text)
        assertEquals(DojoRowTone.AMBER, lapsed.tone)
        assertTrue(lapsed.showRetry)
    }

    @Test
    fun aNullClockInANotReadyGapDoesNotHoldLastGreen() {
        val reachable = DojoContact.Reachable(now - grace * 5)
        val row = DojoStatusRow.present(
            reachable, now, torReady = false, checking = false, torDown = false,
            checkingSinceMillis = null,
        )
        assertEquals(DojoStatusRow.NOT_CHECKED, row.text)
        assertEquals(DojoRowTone.QUIET, row.tone)
        assertFalse(row.showRetry)
    }

    @Test
    fun startingAndBootstrapNeverKeepLastGreenAndClearTheGapClock() {
        val reachable = DojoContact.Reachable(now - 1_000)
        val starting = DojoStatusRow.present(
            reachable, now, torReady = false, checking = false, torDown = false,
            checkingSinceMillis = now, torBootstrapping = true,
        )
        assertEquals(DojoStatusRow.NOT_CHECKED, starting.text)
        assertEquals(DojoRowTone.QUIET, starting.tone)
        assertFalse(starting.showRetry)
        assertNull(
            DojoStatusRow.nextCheckingSince(
                current = now,
                now = now + 1_000,
                checking = false,
                retrying = false,
                torReady = false,
                torDown = false,
                torBootstrapping = true,
            ),
        )
    }

    @Test
    fun idleAndReadyClearsTheClockAndStillKeepsLastGood() {
        assertNull(
            DojoStatusRow.nextCheckingSince(
                current = now,
                now = now + 1_000,
                checking = false,
                retrying = false,
                torReady = true,
                torDown = false,
                torBootstrapping = false,
            ),
        )
        val idle = DojoStatusRow.present(
            DojoContact.Reachable(now - grace * 5),
            now,
            torReady = true,
            checking = false,
            checkingSinceMillis = null,
        )
        assertEquals(DojoStatusRow.CONNECTED, idle.text)
        assertEquals(DojoRowTone.GREEN, idle.tone)
        assertFalse(idle.showRetry)
    }
}
