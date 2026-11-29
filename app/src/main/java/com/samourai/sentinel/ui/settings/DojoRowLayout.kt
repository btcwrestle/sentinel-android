package com.samourai.sentinel.ui.settings

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.samourai.sentinel.BuildConfig
import com.samourai.sentinel.R
import timber.log.Timber

/**
 * Where the Dojo row's status line sits. At rest it is right under the
 * "Dojo Full Node" title, beside Details and Disable, the way the Tor row
 * reads. #488: the burst's progress and residue labels are long, so they
 * move below the buttons and get the whole column. Stacking the status
 * under the buttons at all times put a blank line between the title and
 * the status, because the title row is as tall as the two-line
 * "Change / Disable" button.
 */
internal object DojoRowLayout {

    /**
     * Main thread only. Off it, removeView succeeds and addView then
     * throws, which would leave the Dojo status detached and silently gone
     * from the screen. So nothing is touched off the main thread: a debug
     * build fails loudly ([strict]); a release build logs it and makes the
     * move on the main thread instead.
     */
    fun placeStatus(row: View, wide: Boolean, strict: Boolean = BuildConfig.DEBUG) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            check(!strict) { "DojoRowLayout.placeStatus called off the main thread" }
            Timber.e("DojoRowLayout.placeStatus called off the main thread; moved to the main thread")
            Handler(Looper.getMainLooper()).post { placeStatus(row, wide, strict) }
            return
        }
        val target = row.findViewById<ViewGroup>(
            if (wide) R.id.network_dojo_column else R.id.network_dojo_title_block
        ) ?: return
        // Status, checking cue, and "Tap to retry" travel together so the
        // cue and retry line stay under the status in both placements.
        val moving = listOf(
            row.findViewById<View>(R.id.network_dojo_status),
            row.findViewById<View>(R.id.network_dojo_checking),
            row.findViewById<View>(R.id.network_dojo_detail),
        )
        if (moving[0] == null) return
        if (moving.all { it == null || it.parent === target }) return
        moving.forEach { view ->
            if (view == null) return@forEach
            (view.parent as? ViewGroup)?.removeView(view)
            // Both parents are vertical LinearLayouts, so each view keeps
            // its own LayoutParams.
            target.addView(view)
        }
    }
}
