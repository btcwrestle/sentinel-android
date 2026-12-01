package com.samourai.sentinel.ui.views

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.view.Window

/**
 * #565: untrusted overlays cannot draw over this window on API 31+.
 * Requires [Manifest.permission.HIDE_OVERLAY_WINDOWS], a normal
 * permission declared in the manifest and granted at install.
 *
 * [Window.setHideOverlayWindows] throws [SecurityException] when
 * [android.content.Context.checkSelfPermission] has not granted that
 * permission to this process. Robolectric keeps that grant map empty
 * even when the manifest declares the permission, so this checks the
 * grant first. A confirm sheet still opens; the buttons still use
 * filterTouchesWhenObscured.
 */
internal fun Window.hideUntrustedOverlays() {
    if (Build.VERSION.SDK_INT < 31) return
    if (context.checkSelfPermission(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        != PackageManager.PERMISSION_GRANTED
    ) {
        return
    }
    setHideOverlayWindows(true)
}
