package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.core.DojoContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DojoStatusRowTest {

    private val now = 1_000_000L

    @Test
    fun rowFollowsTheLastContact() {
        assertEquals(
            DojoRowPresentation(DojoStatusRow.CONNECTED, DojoRowTone.GREEN),
            DojoStatusRow.present(DojoContact.Reachable(now - 1_000), now, torReady = true, checking = false),
        )
        assertEquals(
            DojoRowPresentation(DojoStatusRow.NOT_CHECKED, DojoRowTone.AMBER),
            DojoStatusRow.present(DojoContact.Unknown, now, torReady = true, checking = false),
        )
        assertEquals(
            DojoRowPresentation(DojoStatusRow.CHECKING, DojoRowTone.AMBER),
            DojoStatusRow.present(DojoContact.Unknown, now, torReady = true, checking = true),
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
    fun aFreshContactStaysGreenWhileItRechecks() {
        val fresh = DojoContact.Reachable(now - 1_000)
        val row = DojoStatusRow.present(fresh, now, torReady = true, checking = true)
        assertEquals(DojoStatusRow.CONNECTED, row.text)
        assertEquals(DojoRowTone.GREEN, row.tone)
        assertTrue(row.checkingCue)
        assertFalse(row.showRetry)
        assertTrue(DojoStatusRow.shouldProbe(fresh, now, torReady = true))
    }

    @Test
    fun aStaleContactIsAmberWithRetryAndAHardFailureIsImmediate() {
        val stale = DojoContact.Reachable(now - DojoStatusRow.RECENT_MS - 1)
        val row = DojoStatusRow.present(stale, now, torReady = true, checking = false)
        assertEquals(DojoStatusRow.NOT_CHECKED, row.text)
        assertEquals(DojoRowTone.AMBER, row.tone)
        assertTrue(row.showRetry)
        assertTrue(DojoStatusRow.shouldProbe(stale, now, torReady = true))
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
    }

    @Test
    fun torDownNeverPaintsGreenButANotReadyGapCanKeepIt() {
        val reachable = DojoContact.Reachable(now - 1_000)
        val down = DojoStatusRow.present(
            reachable, now, torReady = false, checking = true, torDown = true,
        )
        assertEquals(DojoStatusRow.NOT_CHECKED, down.text)
        assertEquals(DojoRowTone.AMBER, down.tone)
        assertFalse(down.checkingCue)
        val gap = DojoStatusRow.present(
            reachable, now, torReady = false, checking = true, torDown = false,
        )
        assertEquals(DojoStatusRow.CONNECTED, gap.text)
        assertEquals(DojoRowTone.GREEN, gap.tone)
        assertTrue(gap.checkingCue)
        assertFalse(DojoStatusRow.shouldProbe(reachable, now, torReady = false))
    }
}
