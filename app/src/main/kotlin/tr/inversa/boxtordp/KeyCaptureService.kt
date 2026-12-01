// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.pm.PackageManager
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Sees hardware keys before Android's own shortcut handling (Win key, Alt+Tab, F keys on TV builds).
 *
 * The service is enabled, and key filtering requested, only while an RDP session is in front. A service that filters keys
 * all the time changes how the rest of the system sees them (on Google TV: OK on the remote turned
 * into a long press, held volume keys stopped repeating), so outside a session the flag is dropped
 * and Android handles keys exactly as if this service did not exist. Never inspects window content.
 *
 * Enable without the settings UI:
 *   adb shell settings put secure enabled_accessibility_services \
 *       tr.inversa.boxtordp/tr.inversa.boxtordp.KeyCaptureService
 *   adb shell settings put secure accessibility_enabled 1
 */
class KeyCaptureService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        if (!KeyForwarder.sessionInFront && canBeReEnabled()) {
            // bound with no session on screen (boot, process restart, crash): get out of Android's way
            disableSelf()
            return
        }
        applyFiltering(KeyForwarder.sessionInFront)
    }

    /** With this grant the app switches the service back on by itself when a session comes to the front. */
    private fun canBeReEnabled(): Boolean =
        checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = KeyForwarder.forward(event, "a11y")

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    private fun applyFiltering(on: Boolean) {
        val info = serviceInfo ?: return
        val flag = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        val wanted = if (on) info.flags or flag else info.flags and flag.inv()
        if (wanted != info.flags) {
            info.flags = wanted
            serviceInfo = info
        }
    }

    companion object {
        @Volatile
        private var instance: KeyCaptureService? = null

        /** Main thread. Called whenever the session gains or loses the screen. */
        fun setFiltering(on: Boolean) {
            val service = instance ?: return
            if (!on && service.canBeReEnabled()) {
                // Merely having an accessibility service enabled changes the Google TV launcher
                // (OK on the remote opens the app's context menu instead of starting it), so the
                // service exists only for the lifetime of a visible session.
                instance = null
                service.disableSelf()
                return
            }
            service.applyFiltering(on)
        }
    }
}
