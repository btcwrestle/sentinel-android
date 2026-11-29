package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.DojoContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
